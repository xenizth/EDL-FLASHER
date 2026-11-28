package com.edlflasher.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Power
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edlflasher.app.engine.DeviceMode
import com.edlflasher.app.engine.FirmwareFolder
import com.edlflasher.app.protocol.FhXml
import com.edlflasher.app.protocol.GptPartition
import com.edlflasher.app.protocol.LogLevel
import com.edlflasher.app.protocol.formatBytes
import com.edlflasher.app.usb.LibusbNative
import com.edlflasher.app.usb.UsbBackend
import kotlinx.coroutines.launch

private enum class Tab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Device("Device", Icons.Filled.Usb),
    Partitions("Partitions", Icons.Filled.Storage),
    Flash("Flash", Icons.Filled.Bolt),
    Tools("Tools", Icons.Filled.Build),
    Console("Console", Icons.Filled.Article),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EdlApp(vm: AppViewModel) {
    val s by vm.ui.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(s.message) {
        s.message?.let {
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("EDL Flasher", fontWeight = FontWeight.SemiBold)
                        Text(
                            s.mode.label + if (s.backendLabel.isNotEmpty()) " · ${s.backendLabel}" else "",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(t.icon, contentDescription = t.label) },
                        label = { Text(t.label) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (s.busy) ProgressBanner(s.progressTitle, s.progress, onCancel = vm::cancel)
            when (Tab.entries[tab]) {
                Tab.Device -> DeviceScreen(s, vm)
                Tab.Partitions -> PartitionsScreen(s, vm)
                Tab.Flash -> FlashScreen(s, vm)
                Tab.Tools -> ToolsScreen(s, vm)
                Tab.Console -> ConsoleScreen(s, vm)
            }
        }
    }
}

// ------------------------------------------------------------------ shared pieces

@Composable
private fun ProgressBanner(title: String, progress: Float?, onCancel: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    progress?.let { "%.0f%%".format(it * 100) } ?: "",
                    style = MaterialTheme.typography.labelLarge,
                )
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
            Spacer(Modifier.height(8.dp))
            if (progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp, start = 4.dp),
    )
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun Empty(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Column(
        Modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.outline)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Confirm(
    title: String,
    text: String,
    confirmLabel: String,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(if (destructive) Icons.Filled.Warning else Icons.Filled.Bolt, null) },
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            Button(
                onClick = { onConfirm(); onDismiss() },
                colors = if (destructive) {
                    androidx.compose.material3.ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    )
                } else androidx.compose.material3.ButtonDefaults.buttonColors(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun LabeledValue(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace)
    }
}

// ------------------------------------------------------------------ device tab

@Composable
private fun DeviceScreen(s: UiState, vm: AppViewModel) {
    val connected = s.mode != DeviceMode.Disconnected
    val programmerPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.uploadLoader(it) }
    }
    var reboot by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.Usb, null,
                        tint = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (connected) s.mode.label else "Not connected",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            if (connected) "${s.deviceLabel} · ${s.backendLabel}" else "Plug in a device in EDL mode",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (connected) {
                        OutlinedButton(onClick = vm::disconnect) { Text("Disconnect") }
                    }
                    OutlinedButton(onClick = vm::refreshDevices) {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Rescan")
                    }
                }
            }
        }

        if (!connected) {
            item { SectionTitle("Detected devices") }
            if (s.devices.isEmpty()) {
                item {
                    Panel {
                        Text(
                            "No Qualcomm device (VID 05C6) found. Use an OTG cable, make sure the phone is in " +
                                "9008 (EDL) mode, then rescan.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            items(s.devices, key = { it.deviceName }) { d ->
                Panel {
                    Text(
                        "%04X:%04X".format(d.vendorId, d.productId),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        d.deviceName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Button(onClick = { vm.connect(d) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.Usb, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Connect")
                    }
                }
            }
        } else {
            item { SectionTitle("Sahara") }
            item {
                Panel {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = vm::readDeviceInfo,
                            enabled = s.mode == DeviceMode.SaharaImage || s.mode == DeviceMode.SaharaCommand,
                            modifier = Modifier.weight(1f),
                        ) { Text("Device info") }
                        FilledTonalButton(
                            onClick = { programmerPicker.launch(arrayOf("*/*")) },
                            enabled = s.mode == DeviceMode.SaharaImage || s.mode == DeviceMode.SaharaCommand,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.Upload, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Programmer")
                        }
                    }
                    s.deviceInfo?.let { info ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            LabeledValue("Sahara protocol", "v${info.saharaVersion}")
                            LabeledValue("Serial", info.serial)
                            LabeledValue("HWID", info.hwId)
                            info.chipIdV3?.let { LabeledValue("Chip ID (v3)", it) }
                            info.rootKeyHashes.forEachIndexed { i, h -> LabeledValue("RKH[$i]", h) }
                        }
                    }
                }
            }

            item { SectionTitle("Power") }
            item {
                Panel {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { reboot = "reset" }, modifier = Modifier.weight(1f)) { Text("Reboot") }
                        OutlinedButton(onClick = { reboot = "off" }, modifier = Modifier.weight(1f)) { Text("Power off") }
                        OutlinedButton(onClick = { reboot = "edl" }, modifier = Modifier.weight(1f)) { Text("EDL") }
                    }
                }
            }
        }

        item { SectionTitle("Settings") }
        item { SettingsPanel(s, vm) }
    }

    reboot?.let { mode ->
        Confirm(
            title = "Send power command?",
            text = "The device will be sent \"$mode\" and the session will end.",
            confirmLabel = "Send",
            destructive = mode == "off",
            onConfirm = { vm.power(mode, 1) },
            onDismiss = { reboot = null },
        )
    }
}

@Composable
private fun SettingsPanel(s: UiState, vm: AppViewModel) {
    val st = s.settings
    Panel {
        Text("Storage type", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("ufs", "emmc", "spinor", "nand").forEach { m ->
                FilterChip(
                    selected = st.memory == m,
                    onClick = { vm.setMemory(m) },
                    label = { Text(m.uppercase()) },
                    enabled = s.mode != DeviceMode.Disconnected,
                )
            }
        }
        Text("USB backend", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UsbBackend.entries.forEach { b ->
                FilterChip(
                    selected = st.backend == b,
                    onClick = { vm.setBackend(b) },
                    label = { Text(b.label) },
                    enabled = b != UsbBackend.LIBUSB || LibusbNative.available,
                )
            }
        }
        Text(
            if (LibusbNative.available) "libusb is loaded natively; it is used through the device file descriptor."
            else "libusb native library is not in this build; the Android USB API is used.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Slot", modifier = Modifier.weight(1f))
            listOf(0, 1).forEach { sl ->
                FilterChip(selected = st.slot == sl, onClick = { vm.setSlot(sl) }, label = { Text("$sl") })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Sector size", modifier = Modifier.weight(1f))
            listOf(0 to "Auto", 512 to "512", 4096 to "4K").forEach { (v, label) ->
                FilterChip(
                    selected = st.sectorSizeOverride == v,
                    onClick = { vm.setSectorOverride(v) },
                    label = { Text(label) },
                )
            }
        }
    }
}

// ------------------------------------------------------------------ partitions tab

@Composable
private fun PartitionsScreen(s: UiState, vm: AppViewModel) {
    var target by remember { mutableStateOf<GptPartition?>(null) }
    var eraseTarget by remember { mutableStateOf<GptPartition?>(null) }
    val connected = s.mode == DeviceMode.Firehose

    val readLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val p = target
        if (uri != null && p != null) vm.readPartition(p, uri)
    }
    val writeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val p = target
        if (uri != null && p != null) vm.writePartition(p, uri)
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Button(
                onClick = vm::scanPartitions,
                enabled = connected,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (s.partitions.isEmpty()) "Scan partition tables" else "Rescan")
            }
        }
        if (!connected) {
            item { Empty(Icons.Filled.Storage, "Connect a device and upload a programmer (Firehose) first.") }
        } else if (s.partitions.isEmpty()) {
            item { Empty(Icons.Filled.Storage, "Tap “Scan partition tables” to read the GPT on every LUN.") }
        }

        items(s.partitions, key = { "${it.lun}:${it.name}:${it.firstLba}" }) { p ->
            var menu by remember { mutableStateOf(false) }
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name.ifBlank { "(unnamed)" }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "LUN ${p.lun} · ${formatBytes(p.bytes)} · LBA ${p.firstLba}–${p.lastLba}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Actions") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Read to file") },
                                leadingIcon = { Icon(Icons.Filled.Download, null) },
                                onClick = {
                                    menu = false
                                    target = p
                                    readLauncher.launch("${p.name.ifBlank { "partition" }}.bin")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Write from file") },
                                leadingIcon = { Icon(Icons.Filled.Upload, null) },
                                onClick = {
                                    menu = false
                                    target = p
                                    writeLauncher.launch(arrayOf("*/*"))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Erase", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error) },
                                onClick = { menu = false; eraseTarget = p },
                            )
                        }
                    }
                }
            }
        }
    }

    eraseTarget?.let { p ->
        Confirm(
            title = "Erase ${p.name}?",
            text = "All ${formatBytes(p.bytes)} on LUN ${p.lun} in this partition will be erased.",
            confirmLabel = "Erase",
            destructive = true,
            onConfirm = { vm.erasePartition(p) },
            onDismiss = { eraseTarget = null },
        )
    }
}

// ------------------------------------------------------------------ flash tab

@Composable
private fun FlashScreen(s: UiState, vm: AppViewModel) {
    val connected = s.mode == DeviceMode.Firehose
    val scope = rememberCoroutineScope()
    var confirmFlash by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }
    var rebootAfter by rememberSaveable { mutableStateOf(true) }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { vm.inspectFirmware(it) }
    }
    val provisionPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.provision(it) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.FolderOpen, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Firmware folder", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Pick the folder with rawprogram*.xml, patch*.xml and the images.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            OutlinedButton(onClick = { folderPicker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                Text(s.firmware?.name ?: "Choose folder")
            }
            s.firmware?.let { fw ->
                Text(
                    "${fw.rawprogram.size} rawprogram · ${fw.patches.size} patch · ${fw.imageCount} other files",
                    style = MaterialTheme.typography.bodyMedium,
                )
                fw.rawprogram.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
            }
        }

        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Reboot when done", style = MaterialTheme.typography.titleSmall)
                    Text("Sends a reset after patching.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                androidx.compose.material3.Switch(checked = rebootAfter, onCheckedChange = { rebootAfter = it })
            }
            Button(
                onClick = { confirmFlash = true },
                enabled = connected && s.firmware != null && !s.busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Icon(Icons.Filled.Bolt, null)
                Spacer(Modifier.width(8.dp))
                Text("Flash firmware")
            }
            if (!connected) {
                Text("Connect and upload a programmer first.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Panel {
            Text("Provisioning (UFS)", style = MaterialTheme.typography.titleSmall)
            OutlinedButton(
                onClick = { provisionPicker.launch(arrayOf("text/xml", "application/xml", "*/*")) },
                enabled = connected && !s.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Edit, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Run provision XML")
            }
        }

        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.width(8.dp))
                Text("Danger zone", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = { confirmWipe = true },
                enabled = connected && !s.busy,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Delete, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Erase all LUNs")
            }
        }
    }

    if (confirmFlash) {
        val fw = s.firmware
        Confirm(
            title = "Flash ${fw?.name ?: "firmware"}?",
            text = "This writes every partition listed in ${fw?.rawprogram?.size ?: 0} rawprogram file(s). " +
                "A wrong image can brick the device. Continue only if you know this firmware matches the device.",
            confirmLabel = "Flash",
            destructive = true,
            onConfirm = { fw?.let { vm.flash(it, rebootAfter) } },
            onDismiss = { confirmFlash = false },
        )
    }
    if (confirmWipe) {
        Confirm(
            title = "Erase all LUNs?",
            text = "Every LUN on the device will be erased. The phone will not boot until it is flashed again.",
            confirmLabel = "Erase everything",
            destructive = true,
            onConfirm = { vm.eraseAll() },
            onDismiss = { confirmWipe = false },
        )
    }
}

// ------------------------------------------------------------------ tools tab

@Composable
private fun ToolsScreen(s: UiState, vm: AppViewModel) {
    val connected = s.mode == DeviceMode.Firehose
    val memMode = s.mode == DeviceMode.MemoryDebug
    var lun by remember { mutableIntStateOf(0) }
    var start by rememberSaveable { mutableStateOf("0") }
    var count by rememberSaveable { mutableStateOf("1") }
    var filter by rememberSaveable { mutableStateOf("") }
    var xml by rememberSaveable { mutableStateOf("<?xml version=\"1.0\" ?><data><nop /></data>") }

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { vm.dumpRawprogram(lun, it) }
    }
    val ramTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { vm.ramdump(it, filter.ifBlank { null }) }
    }
    val lunSave = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { vm.readLun(lun, it) }
    }
    val sectorSave = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { vm.readSectors(lun, start.toLongOrNull() ?: 0, count.toLongOrNull() ?: 1, it) }
    }
    val sectorLoad = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.writeSectors(lun, start.toLongOrNull() ?: 0, it) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Panel {
            Text("LUN", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (0..7).forEach { n ->
                    FilterChip(selected = lun == n, onClick = { lun = n }, label = { Text("$n") })
                }
            }
        }

        Panel {
            Text("Dump", style = MaterialTheme.typography.titleSmall)
            Text(
                "Writes gpt_main, every partition, gpt_backup and a rawprogram XML into a folder.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(onClick = { treePicker.launch(null) }, enabled = connected && !s.busy, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.FolderOpen, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Dump LUN $lun to folder")
            }
            OutlinedButton(onClick = { lunSave.launch("lun$lun.bin") }, enabled = connected && !s.busy, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Download, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Read whole LUN to one file")
            }
        }

        Panel {
            Text("Raw sectors", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = start, onValueChange = { start = it.filter(Char::isDigit) }, label = { Text("Start") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(value = count, onValueChange = { count = it.filter(Char::isDigit) }, label = { Text("Count") }, singleLine = true, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { sectorSave.launch("sectors.bin") }, enabled = connected && !s.busy, modifier = Modifier.weight(1f)) { Text("Read") }
                OutlinedButton(onClick = { sectorLoad.launch(arrayOf("*/*")) }, enabled = connected && !s.busy, modifier = Modifier.weight(1f)) { Text("Write") }
                OutlinedButton(
                    onClick = { vm.eraseSectors(lun, start.toLongOrNull() ?: 0, count.toLongOrNull() ?: 1) },
                    enabled = connected && !s.busy, modifier = Modifier.weight(1f),
                ) { Text("Erase") }
            }
        }

        Panel {
            Text("Sahara ramdump", style = MaterialTheme.typography.titleSmall)
            Text(
                "Needs the device in memory-debug mode (PID 900E). Leave the filter empty for all regions.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = filter, onValueChange = { filter = it }, singleLine = true,
                label = { Text("Region filter (e.g. DDR*,IMEM)") }, modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { ramTree.launch(null) }, enabled = memMode && !s.busy, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Download, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Collect ramdump")
            }
            if (s.ramdumpRegions.isNotEmpty()) {
                s.ramdumpRegions.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
            }
        }

        Panel {
            Text("Raw Firehose XML", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = xml, onValueChange = { xml = it }, modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                minLines = 3,
            )
            FilledTonalButton(onClick = { vm.sendRaw(xml) }, enabled = connected && !s.busy, modifier = Modifier.fillMaxWidth()) {
                Text("Send")
            }
        }
    }
}

// ------------------------------------------------------------------ console tab

@Composable
private fun ConsoleScreen(s: UiState, vm: AppViewModel) {
    val listState = rememberLazyListState()
    LaunchedEffect(s.logs.size) {
        if (s.logs.isNotEmpty()) listState.animateScrollToItem(s.logs.lastIndex)
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("${s.logs.size} entries", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.clearLogs() }) { Text("Clear") }
        }
        if (s.logs.isEmpty()) {
            Empty(Icons.Filled.Article, "Log output appears here.")
        } else {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
                items(s.logs) { line ->
                    val color = when (line.level) {
                        LogLevel.Error -> MaterialTheme.colorScheme.error
                        LogLevel.Warn -> MaterialTheme.colorScheme.tertiary
                        LogLevel.Info -> MaterialTheme.colorScheme.onSurface
                        LogLevel.Debug -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(Modifier.padding(vertical = 2.dp)) {
                        Text(line.time, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                        Spacer(Modifier.width(8.dp))
                        Text(line.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = color)
                    }
                }
            }
        }
    }
}
