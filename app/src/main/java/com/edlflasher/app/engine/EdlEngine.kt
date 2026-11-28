package com.edlflasher.app.engine

import android.app.Application
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.edlflasher.app.protocol.*
import com.edlflasher.app.usb.UsbBackend
import com.edlflasher.app.usb.UsbConnector
import com.edlflasher.app.usb.UsbTimeoutException
import com.edlflasher.app.usb.UsbTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

enum class DeviceMode(val label: String) {
    Disconnected("Not connected"),
    Unknown("Unknown state"),
    SaharaImage("Sahara · waiting for loader"),
    SaharaCommand("Sahara · command mode"),
    MemoryDebug("Sahara · memory debug"),
    Firehose("Firehose"),
}

data class Settings(
    val memory: String = "ufs",
    val lun: Int = 0,
    val slot: Int = 0,
    val sectorSizeOverride: Int = 0,
    val maxPayload: Long = 1_048_576,
    val backend: UsbBackend = UsbBackend.ANDROID,
    val vid: Int = UsbConnector.QUALCOMM_VID,
    val pids: Set<Int> = UsbConnector.DEFAULT_PIDS,
    val chunk: Int = 16384,
)

class FirmwareFolder(
    val uri: Uri,
    val name: String,
    val rawprogram: List<String>,
    val patches: List<String>,
    val imageCount: Int,
)

class EdlEngine(
    private val app: Application,
    private val log: LogFn,
    private val onProgress: (String, Long, Long) -> Unit,
) {
    val connector = UsbConnector(app)
    var settings = Settings()

    @Volatile
    var cancelRequested = false

    var mode = DeviceMode.Disconnected
        private set
    var backendName: String = ""
        private set
    var device: UsbDevice? = null
        private set

    private var transport: UsbTransport? = null
    private var sahara: Sahara? = null
    private var fh: Firehose? = null
    private var preHello: ByteArray? = null
    private var fhConfigured = false
    private val storage = mutableMapOf<Int, StorageInfo>()
    private val gptCache = mutableMapOf<Int, List<GptPartition>>()

    private val resolver get() = app.contentResolver
    private val io = Dispatchers.IO

    // ---------------------------------------------------------------- helpers

    private fun prog(title: String, base: Long = 0, grand: Long = -1): (Long, Long) -> Unit = { done, total ->
        if (cancelRequested) throw OperationCancelled()
        onProgress(title, base + done, if (grand >= 0) grand else total)
    }

    fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    fun fileSize(uri: Uri): Long {
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) return it.getLong(0)
            }
        }
        return runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }.getOrDefault(-1L)
    }

    private fun requireFirehose(): Firehose {
        if (mode != DeviceMode.Firehose) throw IOException("Device is not in Firehose mode. Connect, then upload a programmer first.")
        return fh ?: throw IOException("Not connected")
    }

    fun sectorSize(lun: Int): Int {
        if (settings.sectorSizeOverride > 0) return settings.sectorSizeOverride
        storage[lun]?.blockSize?.takeIf { it > 0 }?.let { return it }
        return when (settings.memory) {
            "ufs", "spinor", "nand" -> 4096
            else -> 512
        }
    }

    fun storageSnapshot(): Map<Int, StorageInfo> = storage.toMap()

    // ---------------------------------------------------------------- connection

    fun listDevices() = connector.findDevices(settings.vid, settings.pids)

    suspend fun connect(d: UsbDevice): DeviceMode = withContext(io) {
        disconnect()
        if (!connector.requestPermission(d)) throw IOException("USB permission was denied")
        val t = connector.open(d, settings.backend, settings.chunk)
        transport = t
        device = d
        backendName = t.backendName
        sahara = Sahara(t, log)
        fh = Firehose(t, log).also { it.memory = settings.memory; it.maxPayload = settings.maxPayload }
        log(LogLevel.Info, "Opened %04X:%04X via %s".format(d.vendorId, d.productId, t.backendName))
        detectMode(t)
        mode
    }

    private fun detectMode(t: UsbTransport) {
        val old = t.timeoutMs
        t.timeoutMs = 3000
        try {
            val p = sahara!!.readPacket()
            if (isXml(p)) {
                mode = DeviceMode.Firehose
                log(LogLevel.Info, "Device speaks Firehose already.")
                return
            }
            val h = sahara!!.parseHello(p)
            if (h == null) {
                mode = DeviceMode.Unknown
                log(LogLevel.Warn, "Unrecognised first packet (cmd 0x%X)".format(sahara!!.cmdOf(p)))
                return
            }
            preHello = p
            mode = if (h.mode == SaharaMode.MEMORY_DEBUG) DeviceMode.MemoryDebug else DeviceMode.SaharaImage
            log(LogLevel.Info, "Sahara HELLO: protocol v${h.version}, device mode ${h.mode}")
        } catch (_: UsbTimeoutException) {
            log(LogLevel.Warn, "No HELLO (it may already have been consumed). Probing for Firehose…")
            mode = if (fh!!.nop()) DeviceMode.Firehose else DeviceMode.Unknown
            if (mode == DeviceMode.Unknown) {
                log(LogLevel.Warn, "Device did not answer. Re-plug it in EDL mode and connect again.")
            }
        } finally {
            t.timeoutMs = old
        }
    }

    fun disconnect() {
        runCatching { transport?.close() }
        transport = null; sahara = null; fh = null; preHello = null; device = null
        fhConfigured = false
        storage.clear(); gptCache.clear()
        mode = DeviceMode.Disconnected
        backendName = ""
    }

    // ---------------------------------------------------------------- Sahara

    suspend fun readDeviceInfo(): DeviceInfo = withContext(io) {
        val s = sahara ?: throw IOException("Not connected")
        if (mode != DeviceMode.SaharaImage && mode != DeviceMode.SaharaCommand) {
            throw IOException("Device info needs Sahara mode (current: ${mode.label}).")
        }
        when (s.probeCommandMode(preHello)) {
            ProbeResult.Sahara -> {}
            ProbeResult.Firehose -> { mode = DeviceMode.Firehose; throw IOException("Device is already in Firehose mode.") }
            ProbeResult.Failed -> throw IOException("Sahara command-mode handshake failed.")
        }
        preHello = null
        mode = DeviceMode.SaharaCommand
        val info = s.readDeviceInfo()
        log(LogLevel.Info, "Serial ${info.serial} · HWID ${info.hwId}")
        info.rootKeyHashes.forEachIndexed { i, h -> log(LogLevel.Info, "RKH[$i] $h") }
        info
    }

    suspend fun uploadLoader(uri: Uri): Unit = withContext(io) {
        val s = sahara ?: throw IOException("Not connected")
        if (mode == DeviceMode.MemoryDebug) throw IOException("Device is in memory-debug mode; use Ramdump instead.")
        if (mode == DeviceMode.Firehose) throw IOException("Already in Firehose mode.")
        val cached = File(app.cacheDir, "loader.bin")
        resolver.openInputStream(uri)?.use { inp -> cached.outputStream().use { inp.copyTo(it) } }
            ?: throw IOException("Cannot open the programmer file")
        log(LogLevel.Info, "Uploading programmer (${formatBytes(cached.length())})…")
        if (mode == DeviceMode.SaharaCommand) {
            s.switchToImageMode()
            preHello = null
        }
        val ok = s.sendLoader(cached, preHello, prog("Uploading programmer"))
        preHello = null
        if (!ok) throw IOException("Programmer upload failed")
        mode = DeviceMode.Firehose
        fhConfigured = false
        log(LogLevel.Info, "Programmer accepted. Waiting for Firehose…")
        initFirehose()
    }

    private suspend fun initFirehose() {
        val f = fh ?: throw IOException("Not connected")
        f.memory = settings.memory
        f.maxPayload = settings.maxPayload
        delay(1200)
        var lastError: Exception? = null
        repeat(8) { attempt ->
            try {
                if (f.configure()) {
                    fhConfigured = true
                    refreshStorageInfo(0)
                    return
                }
                throw IOException("Configure was rejected (wrong memory type?)")
            } catch (e: UsbTimeoutException) {
                lastError = e
                log(LogLevel.Debug, "Firehose not ready yet (attempt ${attempt + 1})")
                delay(1000)
            }
        }
        throw IOException("Firehose did not become ready: ${lastError?.message}")
    }

    private suspend fun ensureConfigured(): Firehose {
        val f = requireFirehose()
        if (!fhConfigured) initFirehose()
        return f
    }

    /** Re-sends <configure> with a different memory type. */
    suspend fun changeMemory(memory: String) = withContext(io) {
        settings = settings.copy(memory = memory)
        val f = fh ?: return@withContext
        f.memory = memory
        if (mode == DeviceMode.Firehose) {
            fhConfigured = false
            storage.clear(); gptCache.clear()
            initFirehose()
        }
    }

    // ---------------------------------------------------------------- storage

    private fun refreshStorageInfo(lun: Int): StorageInfo? {
        val si = fh?.getStorageInfo(lun, settings.slot)
        if (si != null) {
            storage[lun] = si
            log(LogLevel.Info, "LUN $lun: ${si.memType} ${si.product} · ${si.totalBlocks} × ${si.blockSize} B · ${si.numPhysical} LUN(s)")
        }
        return si
    }

    suspend fun storageInfo(lun: Int): StorageInfo? = withContext(io) {
        ensureConfigured()
        refreshStorageInfo(lun)
    }

    suspend fun readGpt(lun: Int): List<GptPartition> = withContext(io) {
        val f = ensureConfigured()
        val ss = sectorSize(lun)
        val bos = ByteArrayOutputStream()
        f.readToStream(lun, 0, Gpt.sectorsToRead(ss).toLong(), ss, settings.slot, bos) { _, _ -> }
        val res = Gpt.parse(bos.toByteArray(), ss, lun)
        gptCache[lun] = res.partitions
        log(LogLevel.Info, "LUN $lun: ${res.partitions.size} partitions (sector size $ss)")
        res.partitions
    }

    private fun lunCount(): Int {
        val n = storage[0]?.numPhysical ?: 0
        return if (n > 0) n else if (settings.memory == "ufs") 8 else 1
    }

    suspend fun scanAllLuns(): List<GptPartition> = withContext(io) {
        val f = ensureConfigured()
        val all = mutableListOf<GptPartition>()
        for (lun in 0 until lunCount()) {
            try {
                if (lun > 0 && lun !in storage) refreshStorageInfo(lun)
                val ss = sectorSize(lun)
                val bos = ByteArrayOutputStream()
                f.readToStream(lun, 0, Gpt.sectorsToRead(ss).toLong(), ss, settings.slot, bos) { _, _ -> }
                val parts = Gpt.parse(bos.toByteArray(), ss, lun).partitions
                gptCache[lun] = parts
                all += parts
            } catch (e: OperationCancelled) {
                throw e
            } catch (e: IOException) {
                log(LogLevel.Debug, "LUN $lun skipped: ${e.message}")
            }
        }
        all
    }

    private suspend fun totalSectors(lun: Int): Long? {
        storage[lun]?.totalBlocks?.takeIf { it > 0 }?.let { return it }
        return refreshStorageInfo(lun)?.totalBlocks?.takeIf { it > 0 }
    }

    // ---------------------------------------------------------------- read / write / erase

    private fun readRange(
        f: Firehose, lun: Int, start: Long, count: Long, out: OutputStream, title: String,
    ) {
        val ss = sectorSize(lun)
        val chunkSectors = maxOf(1L, (256L * 1024 * 1024) / ss)
        val grand = count * ss
        var done = 0L
        while (done < count) {
            val n = minOf(chunkSectors, count - done)
            f.readToStream(lun, start + done, n, ss, settings.slot, out, prog(title, done * ss, grand))
            done += n
        }
        out.flush()
    }

    private fun writeRange(
        f: Firehose, lun: Int, start: Long, input: java.io.InputStream, bytes: Long, name: String, title: String,
        base: Long = 0, grand: Long = -1,
    ) {
        val ss = sectorSize(lun)
        val chunkBytes = maxOf(ss.toLong(), (256L * 1024 * 1024) / ss * ss)
        var off = 0L
        while (off < bytes) {
            val n = minOf(chunkBytes, bytes - off)
            f.programFromStream(
                lun, start + off / ss, ss, settings.slot, LimitedStream(input, n), n, name,
                prog(title, base + off, if (grand >= 0) grand else bytes),
            )
            off += n
        }
    }

    suspend fun readPartition(p: GptPartition, out: Uri) = withContext(io) {
        val f = ensureConfigured()
        val os = resolver.openOutputStream(out, "w") ?: throw IOException("Cannot open output file")
        os.buffered(1 shl 20).use { readRange(f, p.lun, p.firstLba, p.sectors, it, "Reading ${p.name}") }
    }

    suspend fun writePartition(p: GptPartition, input: Uri) = withContext(io) {
        val f = ensureConfigured()
        val size = fileSize(input)
        if (size <= 0) throw IOException("Cannot determine the file size")
        if (size > p.bytes) throw IOException("File (${formatBytes(size)}) is larger than partition ${p.name} (${formatBytes(p.bytes)})")
        val name = displayName(input) ?: "image.bin"
        (resolver.openInputStream(input) ?: throw IOException("Cannot open input")).buffered(1 shl 20).use {
            writeRange(f, p.lun, p.firstLba, it, size, name, "Writing ${p.name}")
        }
    }

    suspend fun erasePartition(p: GptPartition) = withContext(io) {
        val f = ensureConfigured()
        f.erase(p.lun, p.firstLba, p.sectors, p.sectorSize, settings.slot)
    }

    suspend fun readSectors(lun: Int, start: Long, count: Long, out: Uri) = withContext(io) {
        val f = ensureConfigured()
        val os = resolver.openOutputStream(out, "w") ?: throw IOException("Cannot open output file")
        os.buffered(1 shl 20).use { readRange(f, lun, start, count, it, "Reading sectors") }
    }

    suspend fun writeSectors(lun: Int, start: Long, input: Uri) = withContext(io) {
        val f = ensureConfigured()
        val size = fileSize(input)
        if (size <= 0) throw IOException("Cannot determine the file size")
        (resolver.openInputStream(input) ?: throw IOException("Cannot open input")).buffered(1 shl 20).use {
            writeRange(f, lun, start, it, size, displayName(input) ?: "image.bin", "Writing sectors")
        }
    }

    suspend fun eraseSectors(lun: Int, start: Long, count: Long) = withContext(io) {
        ensureConfigured().erase(lun, start, count, sectorSize(lun), settings.slot)
    }

    suspend fun readLun(lun: Int, out: Uri) = withContext(io) {
        val f = ensureConfigured()
        val total = totalSectors(lun) ?: throw IOException("Device did not report the size of LUN $lun")
        val os = resolver.openOutputStream(out, "w") ?: throw IOException("Cannot open output file")
        os.buffered(1 shl 20).use { readRange(f, lun, 0, total, it, "Reading LUN $lun") }
    }

    suspend fun eraseAll() = withContext(io) {
        val f = ensureConfigured()
        for (lun in 0 until lunCount()) {
            if (cancelRequested) throw OperationCancelled()
            onProgress("Erasing LUN $lun", lun.toLong(), lunCount().toLong())
            try {
                f.erasePhysical(lun, sectorSize(lun), settings.slot)
            } catch (e: FirehoseException) {
                if (lun == 0) throw e
                log(LogLevel.Warn, "LUN $lun skipped: ${e.message}")
            }
        }
        gptCache.clear()
    }

    suspend fun provision(xml: Uri) = withContext(io) {
        val f = ensureConfigured()
        val text = resolver.openInputStream(xml)?.bufferedReader()?.readText() ?: throw IOException("Cannot read XML")
        val cmds = Regex("<ufs\\b[^>]*?/>").findAll(text).map { it.value }.toList()
        if (cmds.isEmpty()) throw IOException("No <ufs …/> commands found in the provisioning XML")
        cmds.forEachIndexed { i, c ->
            if (cancelRequested) throw OperationCancelled()
            onProgress("Provisioning", i.toLong(), cmds.size.toLong())
            log(LogLevel.Info, "Provision: $c")
            val lines = f.sendRaw(FhXml.wrap(c))
            if (lines.none { it.startsWith("RESPONSE: ACK") }) throw IOException("Provisioning command ${i + 1} was rejected: ${lines.lastOrNull()}")
        }
    }

    suspend fun dumpRawprogram(lun: Int, tree: Uri) = withContext(io) {
        val f = ensureConfigured()
        val dir = DocumentFile.fromTreeUri(app, tree) ?: throw IOException("Cannot open folder")
        val ss = sectorSize(lun)
        val bos = ByteArrayOutputStream()
        f.readToStream(lun, 0, Gpt.sectorsToRead(ss).toLong(), ss, settings.slot, bos) { _, _ -> }
        val gpt = Gpt.parse(bos.toByteArray(), ss, lun)
        val total = totalSectors(lun)
        val xml = StringBuilder("<?xml version=\"1.0\" ?>\n<data>\n")

        fun entry(file: String, label: String, start: String, num: Long, startNum: Long?) {
            val hex = startNum?.let { "0x%X".format(it * ss) } ?: "0x0"
            xml.append("  <program SECTOR_SIZE_IN_BYTES=\"$ss\" file_sector_offset=\"0\" filename=\"$file\" label=\"$label\" ")
                .append("num_partition_sectors=\"$num\" physical_partition_number=\"$lun\" size_in_KB=\"${num * ss / 1024}\" ")
                .append("sparse=\"false\" start_byte_hex=\"$hex\" start_sector=\"$start\" />\n")
        }

        fun create(name: String): OutputStream {
            dir.findFile(name)?.delete()
            val df = dir.createFile("application/octet-stream", name) ?: throw IOException("Cannot create $name")
            return resolver.openOutputStream(df.uri, "w")?.buffered(1 shl 20) ?: throw IOException("Cannot write $name")
        }

        val mainName = "gpt_main$lun.bin"
        create(mainName).use { it.write(bos.toByteArray(), 0, gpt.headerSectors * ss) }
        entry(mainName, "PrimaryGPT", "0", gpt.headerSectors.toLong(), 0)

        val used = mutableSetOf<String>()
        val parts = gpt.partitions
        val grand = parts.sumOf { it.bytes }
        var base = 0L
        for (p in parts) {
            if (cancelRequested) throw OperationCancelled()
            var fn = "${p.name}.bin"
            var k = 1
            while (!used.add(fn)) fn = "${p.name}_${k++}.bin"
            create(fn).use { out ->
                val n = p.sectors
                val chunk = maxOf(1L, (256L * 1024 * 1024) / ss)
                var done = 0L
                while (done < n) {
                    val c = minOf(chunk, n - done)
                    f.readToStream(lun, p.firstLba + done, c, ss, settings.slot, out, prog("Dumping ${p.name}", base + done * ss, grand))
                    done += c
                }
            }
            base += p.bytes
            entry(fn, p.name, p.firstLba.toString(), p.sectors, p.firstLba)
        }

        if (total != null) {
            val backSectors = gpt.headerSectors - 1
            val backName = "gpt_backup$lun.bin"
            val start = total - backSectors
            create(backName).use { out ->
                f.readToStream(lun, start, backSectors.toLong(), ss, settings.slot, out) { _, _ -> }
            }
            entry(backName, "BackupGPT", "NUM_DISK_SECTORS-$backSectors.", backSectors.toLong(), start)
        } else {
            log(LogLevel.Warn, "LUN size unknown; backup GPT not dumped.")
        }
        xml.append("</data>\n")
        create("rawprogram$lun.xml").use { it.write(xml.toString().toByteArray()) }
        log(LogLevel.Info, "Wrote rawprogram$lun.xml and ${parts.size} partition images")
    }

    // ---------------------------------------------------------------- firmware (rawprogram / patch)

    suspend fun inspectFirmware(tree: Uri): FirmwareFolder = withContext(io) {
        val dir = DocumentFile.fromTreeUri(app, tree) ?: throw IOException("Cannot open folder")
        val names = dir.listFiles().mapNotNull { it.name }
        val rp = names.filter { Regex("^rawprogram.*\\.xml$", RegexOption.IGNORE_CASE).matches(it) }.sorted()
        val pa = names.filter { Regex("^patch.*\\.xml$", RegexOption.IGNORE_CASE).matches(it) }.sorted()
        FirmwareFolder(tree, dir.name ?: "firmware", rp, pa, names.size - rp.size - pa.size)
    }

    suspend fun flashFirmware(fw: FirmwareFolder, rebootAfter: Boolean) = withContext(io) {
        val f = ensureConfigured()
        val dir = DocumentFile.fromTreeUri(app, fw.uri) ?: throw IOException("Cannot open folder")
        val files = dir.listFiles().filter { it.name != null }.associateBy { it.name!!.lowercase() }
        if (fw.rawprogram.isEmpty()) throw IOException("No rawprogram*.xml in the selected folder")

        data class Job(val p: RpProgram, val file: DocumentFile, val size: Long)

        val jobs = mutableListOf<Job>()
        for (rpName in fw.rawprogram) {
            val doc = files[rpName.lowercase()] ?: continue
            val progs = resolver.openInputStream(doc.uri)!!.use { RawProgram.parsePrograms(it) }
            for (p in progs) {
                if (p.filename.isBlank()) continue
                val img = files[p.filename.lowercase()]
                if (img == null) {
                    log(LogLevel.Warn, "Image '${p.filename}' (${p.label}) not found – skipped")
                    continue
                }
                jobs += Job(p, img, img.length())
            }
        }
        if (jobs.isEmpty()) throw IOException("No images from rawprogram were found in the folder")
        val grand = jobs.sumOf { it.size }
        log(LogLevel.Info, "Flashing ${jobs.size} images (${formatBytes(grand)})")
        var base = 0L

        for (j in jobs) {
            if (cancelRequested) throw OperationCancelled()
            val p = j.p
            val total = totalSectors(p.lun)
            val start = RawProgram.resolveSector(p.startSector, total)
                ?: throw IOException("Cannot resolve start_sector '${p.startSector}' for ${p.label}")
            val ss = if (settings.sectorSizeOverride > 0) settings.sectorSizeOverride else p.sectorSize
            val title = "Flashing ${p.label.ifBlank { p.filename }}"
            log(LogLevel.Info, "→ ${p.filename} → LUN${p.lun} @ sector $start")

            val raw = resolver.openInputStream(j.file.uri) ?: throw IOException("Cannot open ${p.filename}")
            BufferedInputStream(raw, 1 shl 20).use { inp ->
                inp.mark(8)
                val magic = ByteArray(4)
                val got = inp.read(magic)
                inp.reset()
                val isSparse = got == 4 && Le.u32(magic, 0) == 0xED26FF3AL
                if (isSparse) {
                    SparseImage(inp).let { sp ->
                        var written = 0L
                        sp.forEachChunk { c ->
                            when (c) {
                                is SparseImage.Chunk.Raw -> {
                                    f.programFromStream(
                                        p.lun, start + c.blockOffset * sp.blockSize / ss, ss, settings.slot,
                                        c.data, c.bytes, p.filename, prog(title, base + written, grand),
                                    )
                                    written += c.bytes
                                }
                                is SparseImage.Chunk.Fill -> {
                                    f.programFromStream(
                                        p.lun, start + c.blockOffset * sp.blockSize / ss, ss, settings.slot,
                                        FillStream(c.pattern, c.bytes), c.bytes, p.filename, prog(title, base + written, grand),
                                    )
                                    written += c.bytes
                                }
                            }
                        }
                    }
                } else {
                    var size = j.size
                    if (p.fileSectorOffset > 0) {
                        val skip = p.fileSectorOffset * ss
                        var left = skip
                        while (left > 0) { val s = inp.skip(left); if (s <= 0) break; left -= s }
                        size -= skip
                    }
                    if (size > 0) writeRange(f, p.lun, start, inp, size, p.filename, title, base, grand)
                }
            }
            base += j.size
        }

        // patches (only those targeting the raw disk)
        for (pn in fw.patches) {
            val doc = files[pn.lowercase()] ?: continue
            val patches = resolver.openInputStream(doc.uri)!!.use { RawProgram.parsePatches(it) }
            for (pt in patches) {
                if (pt.get("filename")?.equals("DISK", true) != true) continue
                val lun = pt.get("physical_partition_number")?.toIntOrNull() ?: 0
                val total = totalSectors(lun)
                val attrs = pt.attrs.mapValues { (_, v) -> RawProgram.resolveAttr(v, total) }
                log(LogLevel.Debug, "patch: ${pt.get("what") ?: ""}")
                f.patch(attrs)
            }
        }
        log(LogLevel.Info, "Flash complete.")
        if (rebootAfter) {
            f.power("reset", 1)
            disconnect()
        }
    }

    // ---------------------------------------------------------------- misc

    suspend fun power(modeName: String, delaySeconds: Int) = withContext(io) {
        val f = ensureConfigured()
        log(LogLevel.Info, "Power: $modeName (delay ${delaySeconds}s)")
        f.power(modeName, delaySeconds)
        disconnect()
    }

    suspend fun sendRaw(xml: String): List<String> = withContext(io) {
        val f = ensureConfigured()
        f.sendRaw(xml).also { it.forEach { l -> log(LogLevel.Info, l) } }
    }

    suspend fun ramdump(tree: Uri, filter: String?): List<RamdumpRegion> = withContext(io) {
        val t = transport ?: throw IOException("Not connected")
        if (mode != DeviceMode.MemoryDebug) throw IOException("Device is not in Sahara memory-debug mode (PID 0x900E).")
        val dir = DocumentFile.fromTreeUri(app, tree) ?: throw IOException("Cannot open folder")
        val open = mutableMapOf<String, DocumentFile>()
        val sink = object : RamdumpSink {
            override fun create(fileName: String): OutputStream {
                dir.findFile("$fileName.partial")?.delete()
                val df = dir.createFile("application/octet-stream", "$fileName.partial")
                    ?: throw IOException("Cannot create $fileName.partial")
                open[fileName] = df
                return resolver.openOutputStream(df.uri, "w")?.buffered(1 shl 20) ?: throw IOException("Cannot write $fileName")
            }

            override fun commit(fileName: String) {
                dir.findFile(fileName)?.delete()
                open[fileName]?.renameTo(fileName)
            }
        }
        val regions = SaharaRamDump(t, log).collect(sink, filter, preHello) { r, done ->
            if (cancelRequested) throw OperationCancelled()
            onProgress("Ramdump ${r.fileName}", done, r.length)
        }
        preHello = null
        disconnect()
        regions
    }
}
