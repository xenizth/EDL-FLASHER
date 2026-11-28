package com.edlflasher.app.ui

import android.app.Application
import android.hardware.usb.UsbDevice
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.edlflasher.app.engine.DeviceMode
import com.edlflasher.app.engine.EdlEngine
import com.edlflasher.app.engine.FirmwareFolder
import com.edlflasher.app.engine.Settings
import com.edlflasher.app.protocol.DeviceInfo
import com.edlflasher.app.protocol.GptPartition
import com.edlflasher.app.protocol.LogLevel
import com.edlflasher.app.protocol.OperationCancelled
import com.edlflasher.app.protocol.StorageInfo
import com.edlflasher.app.protocol.formatBytes
import com.edlflasher.app.protocol.LogFn
import com.edlflasher.app.usb.UsbBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogLine(val time: String, val level: LogLevel, val text: String)

data class UiState(
    val devices: List<UsbDevice> = emptyList(),
    val mode: DeviceMode = DeviceMode.Disconnected,
    val deviceLabel: String = "",
    val backendLabel: String = "",
    val busy: Boolean = false,
    val progressTitle: String = "",
    val progress: Float? = null,
    val logs: List<LogLine> = emptyList(),
    val partitions: List<GptPartition> = emptyList(),
    val storage: Map<Int, StorageInfo> = emptyMap(),
    val deviceInfo: DeviceInfo? = null,
    val firmware: FirmwareFolder? = null,
    val settings: Settings = Settings(),
    val message: String? = null,
    val ramdumpRegions: List<String> = emptyList(),
)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val engine = EdlEngine(
        app,
        { level, msg -> log(level, msg) },
        { title, done, total -> progress(title, done, total) },
    )

    init {
        log(LogLevel.Info, "Ready. Connect a Qualcomm device in EDL mode (9008) through an OTG adapter.")
        refreshDevices()
    }

    // ------------------------------------------------------------ plumbing

    private fun log(level: LogLevel, msg: String) {
        val line = LogLine(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()), level, msg)
        _ui.update { it.copy(logs = (it.logs + line).takeLast(800)) }
    }

    private fun progress(title: String, done: Long, total: Long) {
        _ui.update {
            it.copy(
                progressTitle = title,
                progress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null,
            )
        }
    }

    fun message(text: String) = _ui.update { it.copy(message = text) }
    fun clearMessage() = _ui.update { it.copy(message = null) }

    private fun sync() = _ui.update {
        it.copy(
            mode = engine.mode,
            backendLabel = engine.backendName,
            storage = engine.storageSnapshot(),
            settings = engine.settings,
        )
    }

    /** Runs one operation at a time, with error reporting and state sync. */
    private fun run(title: String, block: suspend () -> Unit) {
        if (_ui.value.busy) {
            message("Another operation is still running")
            return
        }
        engine.cancelRequested = false
        _ui.update { it.copy(busy = true, progressTitle = title, progress = null) }
        viewModelScope.launch {
            try {
                block()
            } catch (_: OperationCancelled) {
                log(LogLevel.Warn, "$title cancelled")
                message("$title cancelled")
            } catch (e: Exception) {
                val text = e.message ?: e.javaClass.simpleName
                log(LogLevel.Error, "$title failed: $text")
                message("$title failed: $text")
            } finally {
                sync()
                _ui.update { it.copy(busy = false, progress = null, progressTitle = "") }
            }
        }
    }

    fun clearLogs() = _ui.update { it.copy(logs = emptyList()) }

    fun cancel() {
        engine.cancelRequested = true
        log(LogLevel.Warn, "Cancel requested…")
    }

    // ------------------------------------------------------------ connection

    fun refreshDevices() = _ui.update { it.copy(devices = engine.listDevices()) }

    fun connect(d: UsbDevice) = run("Connect") {
        engine.connect(d)
        _ui.update {
            it.copy(deviceLabel = "%04X:%04X".format(d.vendorId, d.productId), deviceInfo = null, partitions = emptyList())
        }
        message("Connected (${engine.mode.label})")
    }

    fun disconnect() {
        engine.disconnect()
        _ui.update { it.copy(deviceLabel = "", deviceInfo = null, partitions = emptyList(), storage = emptyMap()) }
        sync()
    }

    fun readDeviceInfo() = run("Device info") {
        val info = engine.readDeviceInfo()
        _ui.update { it.copy(deviceInfo = info) }
    }

    fun uploadLoader(uri: Uri) = run("Upload programmer") {
        engine.uploadLoader(uri)
        message("Firehose is ready")
    }

    fun scanPartitions() = run("Scan partitions") {
        val parts = engine.scanAllLuns()
        _ui.update { it.copy(partitions = parts) }
        message("Found ${parts.size} partitions")
    }

    fun storageInfo(lun: Int) = run("Storage info") { engine.storageInfo(lun) }

    // ------------------------------------------------------------ partitions

    fun readPartition(p: GptPartition, uri: Uri) = run("Read ${p.name}") {
        engine.readPartition(p, uri)
        message("Saved ${p.name}")
    }

    fun writePartition(p: GptPartition, uri: Uri) = run("Write ${p.name}") {
        engine.writePartition(p, uri)
        message("Wrote ${p.name}")
    }

    fun erasePartition(p: GptPartition) = run("Erase ${p.name}") {
        engine.erasePartition(p)
        message("Erased ${p.name}")
    }

    // ------------------------------------------------------------ firmware

    fun inspectFirmware(tree: Uri) = run("Read folder") {
        val fw = engine.inspectFirmware(tree)
        _ui.update { it.copy(firmware = fw) }
        log(LogLevel.Info, "Folder ${fw.name}: ${fw.rawprogram.size} rawprogram, ${fw.patches.size} patch files")
    }

    fun flash(fw: FirmwareFolder, reboot: Boolean) = run("Flash firmware") {
        engine.flashFirmware(fw, reboot)
        message("Flash complete")
    }

    fun eraseAll() = run("Erase all") {
        engine.eraseAll()
        message("All LUNs erased")
    }

    fun provision(uri: Uri) = run("Provision") {
        engine.provision(uri)
        message("Provisioning complete")
    }

    // ------------------------------------------------------------ tools

    fun dumpRawprogram(lun: Int, tree: Uri) = run("Dump LUN $lun") {
        engine.dumpRawprogram(lun, tree)
        message("Dump complete")
    }

    fun readLun(lun: Int, uri: Uri) = run("Read LUN $lun") {
        engine.readLun(lun, uri)
        message("LUN $lun saved")
    }

    fun readSectors(lun: Int, start: Long, count: Long, uri: Uri) = run("Read sectors") {
        engine.readSectors(lun, start, count, uri)
        message("Sectors saved")
    }

    fun writeSectors(lun: Int, start: Long, uri: Uri) = run("Write sectors") {
        engine.writeSectors(lun, start, uri)
        message("Sectors written")
    }

    fun eraseSectors(lun: Int, start: Long, count: Long) = run("Erase sectors") {
        engine.eraseSectors(lun, start, count)
        message("Sectors erased")
    }

    fun ramdump(tree: Uri, filter: String?) = run("Ramdump") {
        val regions = engine.ramdump(tree, filter)
        _ui.update { it.copy(ramdumpRegions = regions.map { r -> "${r.fileName} (${formatBytes(r.length)})" }) }
        message("Saved ${regions.size} ramdump regions")
    }

    fun sendRaw(xml: String) = run("Raw command") { engine.sendRaw(xml) }

    fun power(mode: String, delay: Int) = run("Power $mode") {
        engine.power(mode, delay)
        message("Device rebooting ($mode)")
    }

    // ------------------------------------------------------------ settings

    fun setMemory(memory: String) = run("Change memory type") {
        engine.changeMemory(memory)
        _ui.update { it.copy(partitions = emptyList()) }
    }

    fun setBackend(backend: UsbBackend) {
        engine.settings = engine.settings.copy(backend = backend)
        sync()
        message("Backend: ${backend.label} (applies on next connect)")
    }

    fun setSectorOverride(size: Int) {
        engine.settings = engine.settings.copy(sectorSizeOverride = size)
        sync()
    }

    fun setSlot(slot: Int) {
        engine.settings = engine.settings.copy(slot = slot)
        sync()
    }
}
