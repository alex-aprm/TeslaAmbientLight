package io.github.alexaprm.tal.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.alexaprm.tal.AppViewModel
import io.github.alexaprm.tal.FoundModule
import io.github.alexaprm.tal.ModuleTask
import io.github.alexaprm.tal.Role
import io.github.alexaprm.tal.TaskState

@Composable
fun ModulesScreen(vm: AppViewModel, onDiagnostics: (String) -> Unit) {
    val found by vm.modules.collectAsStateWithLifecycle()
    val firmware by vm.firmware.collectAsStateWithLifecycle()
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val scanError by vm.scanError.collectAsStateWithLifecycle()
    val password by vm.password.collectAsStateWithLifecycle()
    val modules = vm.sortedModules(found)
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var networkDialog by rememberSaveable { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.useFirmwareFile(uri)
    }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // ---- Firmware -------------------------------------------------------
        val outdated = modules.filter { vm.needsUpdate(it) }
        Section("Firmware") {
            val set = firmware.set
            if (set == null) {
                Text(
                    if (firmware.checking) "Looking for the latest release…"
                    else "No firmware available yet. Check GitHub for a release or pick a .bin file.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    (set.version?.let { "Version $it" } ?: "Custom image") + " · " + set.source,
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    "Images for " + set.chips.sortedBy { it.id }.joinToString { it.title } + ". Each module gets the one for its board.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                val unsupported = modules.filter { it.chip !in set.chips }
                if (unsupported.isNotEmpty()) {
                    Text(
                        "No image for " + unsupported.joinToString { "${it.role.title.lowercase()} (${it.chip.title})" } + ": it will not be updated.",
                        color = Warn,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    when {
                        modules.isEmpty() -> "No modules in range yet."
                        outdated.isEmpty() -> "All ${modules.size} modules in range are up to date."
                        else -> "${outdated.size} of ${modules.size} modules in range can be updated."
                    },
                    color = if (outdated.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else Warn,
                )
            }
            firmware.note?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
            Button(
                onClick = { vm.update(outdated.map { it.address }) },
                enabled = busy == null && outdated.isNotEmpty() && set != null,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (outdated.size > 1) "Update all ${outdated.size} modules" else "Update") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { vm.checkForRelease() }, enabled = !firmware.checking && busy == null) {
                    Text(if (firmware.checking) "Checking…" else "Check GitHub")
                }
                TextButton(onClick = { picker.launch(arrayOf("application/octet-stream", "*/*")) }, enabled = busy == null) {
                    Text("Use a .bin file")
                }
            }
        }

        // ---- Progress of the running operation ------------------------------
        if (tasks.isNotEmpty()) {
            Section(busy ?: "Result") {
                for ((address, task) in tasks) {
                    val module = found[address]
                    TaskRow(module?.role?.title ?: address, task)
                }
                if (busy != null) {
                    Text(
                        "Keep the phone close to the car and the app open.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    TextButton(onClick = { vm.clearTasks() }, modifier = Modifier.align(Alignment.End)) { Text("Close") }
                }
            }
        }

        // ---- Modules --------------------------------------------------------
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text("Modules in range", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (busy == null) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("searching", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
        scanError?.let { Text(it, color = Bad) }
        if (modules.isEmpty()) {
            Text(
                "Nothing found yet. Modules are discovered automatically over Bluetooth: switch the car on (they are " +
                    "powered with it) and stay within a few metres. Modules still on firmware older than 2.0 have no " +
                    "Bluetooth and need one update over USB or Wi-Fi first.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val duplicates = modules.filter { it.role != Role.UNASSIGNED }.groupBy { it.role }.filter { it.value.size > 1 }.keys
        for (module in modules) {
            ModuleCard(
                module = module,
                expanded = expanded == module.address,
                needsUpdate = vm.needsUpdate(module) && firmware.set != null,
                duplicate = module.role in duplicates,
                busy = busy != null,
                onToggle = { expanded = if (expanded == module.address) null else module.address },
                onIdentify = { vm.identify(module.address) },
                onRole = { vm.setRole(module.address, it) },
                onUpdate = { vm.update(listOf(module.address)) },
                onReboot = { vm.reboot(module.address) },
                onFactoryReset = { vm.factoryReset(module.address) },
                onDiagnostics = { onDiagnostics(module.address) },
            )
        }
        val missing = Role.assignable.filter { role -> modules.none { it.role == role } }
        if (modules.isNotEmpty() && missing.isNotEmpty()) {
            Text(
                "Not in range: " + missing.joinToString { it.title.lowercase() } + ".",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ---- Network --------------------------------------------------------
        Section("Wi-Fi network and password") {
            if (password == io.github.alexaprm.tal.Protocol.DEFAULT_PASSWORD && modules.isNotEmpty()) {
                Text(
                    "This app is using the factory password. If your modules still have it, anyone within Bluetooth " +
                        "range can change their settings or firmware: set your own below.",
                    color = Warn,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                "The master opens a private Wi-Fi network and the doors join it. Give every car its own network " +
                    "name and password, and change the module password that protects setup and updates.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = { networkDialog = true }, enabled = busy == null && modules.isNotEmpty()) {
                Text("Set up for all modules")
            }
        }
        Spacer(Modifier.height(8.dp))
    }

    if (networkDialog) {
        NetworkDialog(
            moduleCount = modules.count { it.role != Role.UNASSIGNED },
            onDismiss = { networkDialog = false },
            onApply = { ssid, wifiPassword, modulePassword ->
                networkDialog = false
                vm.applyNetwork(ssid, wifiPassword, modulePassword)
            },
        )
    }
}

@Composable
private fun TaskRow(title: String, task: ModuleTask) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row {
            Text(title, Modifier.weight(1f), fontWeight = FontWeight.Medium)
            val percent = task.progress?.let { " ${(it * 100).toInt()} %" } ?: ""
            Text(
                when (task.state) {
                    TaskState.DONE -> "done"
                    TaskState.FAILED -> "failed"
                    TaskState.SKIPPED -> "skipped"
                    TaskState.WAITING -> "waiting"
                    TaskState.RUNNING -> task.text + percent
                },
                color = when (task.state) {
                    TaskState.DONE -> Good
                    TaskState.FAILED -> Bad
                    TaskState.SKIPPED -> Warn
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (task.state == TaskState.RUNNING) {
            val p = task.progress
            if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (task.state != TaskState.WAITING) {
            Text(task.text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ModuleCard(
    module: FoundModule,
    expanded: Boolean,
    needsUpdate: Boolean,
    duplicate: Boolean,
    busy: Boolean,
    onToggle: () -> Unit,
    onIdentify: () -> Unit,
    onRole: (Role) -> Unit,
    onUpdate: () -> Unit,
    onReboot: () -> Unit,
    onFactoryReset: () -> Unit,
    onDiagnostics: () -> Unit,
) {
    var roleMenu by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    val unassigned = module.role == Role.UNASSIGNED
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (unassigned || duplicate) Warn else Good)
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(module.role.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        listOfNotNull(
                            module.version?.let { "firmware $it" },
                            module.advertised?.chip?.title,
                            "signal ${signalText(module.rssi)}",
                            module.advertised?.id,
                        ).joinToString(" · "),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (needsUpdate) Text("update", color = Warn, style = MaterialTheme.typography.labelLarge)
            }
            if (unassigned) Text("This module has no role yet. Blink it to see which one it is, then assign its place in the car.", color = Warn, style = MaterialTheme.typography.bodySmall)
            if (duplicate) Text("Two modules have this role. Blink them and give one of them the right place.", color = Warn, style = MaterialTheme.typography.bodySmall)

            AnimatedVisibility(expanded || unassigned) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onIdentify, enabled = !busy) { Text("Blink") }
                        Box {
                            FilledTonalButton(onClick = { roleMenu = true }, enabled = !busy) { Text(if (unassigned) "Assign role" else "Change role") }
                            DropdownMenu(expanded = roleMenu, onDismissRequest = { roleMenu = false }) {
                                for (role in Role.assignable) {
                                    DropdownMenuItem(
                                        text = { Text(role.title) },
                                        onClick = {
                                            roleMenu = false
                                            if (role != module.role) onRole(role)
                                        },
                                    )
                                }
                            }
                        }
                        if (needsUpdate) FilledTonalButton(onClick = onUpdate, enabled = !busy) { Text("Update") }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onDiagnostics, enabled = !busy) { Text("Diagnostics") }
                        TextButton(onClick = onReboot, enabled = !busy) { Text("Restart") }
                        TextButton(onClick = { confirmReset = true }, enabled = !busy) { Text("Erase settings", color = if (busy) Color.Unspecified else Bad) }
                    }
                }
            }
        }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Erase this module's settings?") },
            text = { Text("Role, Wi-Fi network, password and light settings go back to the firmware defaults. The module then has no role and stays dark until it is set up again.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    onFactoryReset()
                }) { Text("Erase", color = Bad) }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun NetworkDialog(moduleCount: Int, onDismiss: () -> Unit, onApply: (String, String, String?) -> Unit) {
    var ssid by rememberSaveable { mutableStateOf("") }
    var wifiPassword by rememberSaveable { mutableStateOf("") }
    var modulePassword by rememberSaveable { mutableStateOf("") }
    val ssidOk = ssid.toByteArray().size in 1..32
    val wifiOk = wifiPassword.toByteArray().size in 8..63
    val moduleOk = modulePassword.isEmpty() || modulePassword.toByteArray().size in 8..63
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wi-Fi network and password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Written to all $moduleCount modules in range, which then restart. If one of them cannot be " +
                        "reached, nothing restarts and you can try again.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(ssid, { ssid = it }, label = { Text("Network name") }, singleLine = true, isError = ssid.isNotEmpty() && !ssidOk)
                OutlinedTextField(
                    wifiPassword, { wifiPassword = it }, label = { Text("Wi-Fi password (8+ characters)") }, singleLine = true,
                    isError = wifiPassword.isNotEmpty() && !wifiOk,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                OutlinedTextField(
                    modulePassword, { modulePassword = it }, label = { Text("New module password (optional)") }, singleLine = true,
                    isError = !moduleOk,
                    supportingText = { Text("Protects setup and updates. Leave empty to keep the current one.") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onApply(ssid, wifiPassword, modulePassword.ifEmpty { null }) },
                enabled = ssidOk && wifiOk && moduleOk && moduleCount > 0,
            ) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
