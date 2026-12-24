package io.github.alexaprm.tal.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.alexaprm.tal.AppViewModel
import io.github.alexaprm.tal.CarState
import io.github.alexaprm.tal.LightState
import io.github.alexaprm.tal.ModuleInfo
import io.github.alexaprm.tal.Role
import io.github.alexaprm.tal.Welcome
import io.github.alexaprm.tal.doorStateNames

private val boardNames = listOf("Standard (two MCP2515)", "Autosport Labs ESP32-CAN-X2")

@Composable
fun DiagnosticsScreen(vm: AppViewModel, selected: String?, onSelect: (String) -> Unit) {
    val found by vm.modules.collectAsStateWithLifecycle()
    val ui by vm.diag.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val modules = vm.sortedModules(found)
    val address = selected?.takeIf { it in found } ?: modules.firstOrNull()?.address

    // Poll the selected module while this screen is open and nothing else uses the radio.
    LaunchedEffect(address, busy) {
        if (address != null && busy == null) vm.startDiagnostics(address) else vm.stopDiagnostics()
    }
    DisposableEffect(Unit) { onDispose { vm.stopDiagnostics() } }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (modules.isEmpty()) {
            Text("No modules in range.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (module in modules) {
                FilterChip(
                    selected = module.address == address,
                    onClick = { onSelect(module.address) },
                    label = { Text(if (module.role == Role.UNASSIGNED) "New ${module.advertised?.id ?: ""}" else module.role.title) },
                )
            }
        }

        val info = ui.info.takeIf { ui.address == address }
        val state = ui.state.takeIf { ui.address == address }
        ui.error?.let { Text(it, color = Bad) }
        if (info == null) {
            if (ui.error == null) {
                LinearProgressIndicator()
                Text("Connecting…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Column
        }

        val problems = problems(info, state)
        Section(if (problems.isEmpty()) "No problems found" else "Needs attention") {
            if (problems.isEmpty()) Text("Everything this module reports looks healthy.", color = Good)
            for (problem in problems) Text("• $problem", color = Warn)
        }
        ModuleSection(info, found[address]?.rssi, busy == null) { vm.setBoard(address!!, it) }
        if (state != null) LightSection(info, state)
        state?.car?.let { CarSection(it) }
        Spacer(Modifier.height(8.dp))
    }
}

/** Turns the raw numbers into things worth acting on. */
private fun problems(info: ModuleInfo, state: LightState?): List<String> {
    val list = mutableListOf<String>()
    val master = info.role == Role.MASTER
    if (info.role == Role.UNASSIGNED) list += "The module has no role. Assign one on the Modules tab."
    if (info.defaultPassword) list += "The module still uses the default password. Anyone nearby could change its settings; set your own on the Modules tab."
    if (info.resetReason == 9) list += "The last restart was a brownout: the supply voltage dropped. Check the power wiring."
    if (info.resetReason == 4) list += "The last restart was a crash."
    if (info.resetReason in 5..7) list += "The last restart was forced by the watchdog: the firmware hung."
    if (info.minFreeHeap in 1 until 20_000) list += "Memory ran low (${info.minFreeHeap / 1024} KB free at the worst moment)."
    if (!master && info.role != Role.UNASSIGNED) {
        if (!info.wifiUp) list += "Not connected to the master's Wi-Fi network. Check that the master is powered and that all modules share the same network name and password."
        else if (info.rssi < -80) list += "The Wi-Fi signal from the master is weak (${info.rssi} dBm)."
        val age = info.lastPacketAgeMs
        if (info.wifiUp && (age == null || age > 15_000)) list += "On Wi-Fi, but no light data is arriving from the master."
    }
    if (master) {
        if (!info.wifiUp) list += "The master's Wi-Fi network is not running."
        else if (info.stations < 4) list += "Only ${info.stations} of 4 door modules are connected to the master's Wi-Fi."
        val car = state?.car
        if (car != null) {
            if (!car.vehicleBusOk) list += "The vehicle CAN interface did not start. Check the board type below and the wiring."
            else if (car.vehicleAgeMs == null) list += "No frames received on the vehicle CAN bus since the master started."
            else if (car.vehicleAgeMs > 5_000 && car.displayOn) list += "The vehicle CAN bus has been silent for ${car.vehicleAgeMs / 1000} s."
            if (!car.chassisBusOk) list += "The chassis CAN interface did not start. Blind spot and Autopilot alerts need it."
            else if (car.chassisAgeMs == null) list += "No frames received on the chassis CAN bus since the master started."
        }
    }
    return list
}

@Composable
private fun ModuleSection(info: ModuleInfo, bluetoothRssi: Int?, canChange: Boolean, onBoard: (Int) -> Unit) {
    var boardDialog by remember { mutableStateOf(false) }
    val master = info.role == Role.MASTER
    Section("Module") {
        Line("Role", info.role.title)
        Line("Firmware", info.version.toString())
        Line("Chip", info.chip.title)
        Line("Running for", durationText(info.uptimeSeconds))
        Line("Last restart", info.resetReasonText, if (info.resetReason in listOf(4, 5, 6, 7, 9)) Warn else MaterialTheme.colorScheme.onSurface)
        Line("Free memory", "${info.freeHeap / 1024} KB (lowest ${info.minFreeHeap / 1024} KB)")
        if (bluetoothRssi != null) Line("Bluetooth signal", "$bluetoothRssi dBm, ${signalText(bluetoothRssi)}")
        if (master) {
            Line("Wi-Fi network", if (info.wifiUp) "running, ${info.stations} doors connected" else "not running", if (info.wifiUp) Good else Bad)
        } else {
            Line("Wi-Fi", if (info.wifiUp) "connected, ${info.rssi} dBm, channel ${info.wifiChannel}" else "not connected", if (info.wifiUp) Good else Bad)
        }
        if (info.wifiUp) Line("IP address", info.ip)
        Line("MAC address", info.mac)
        Line(
            if (master) "Last light packet sent" else "Last light packet received",
            info.lastPacketAgeMs?.let { if (it < 1000) "$it ms ago" else "${it / 1000} s ago" } ?: "never",
        )
        Line(if (master) "Packets sent" else "Packets received", info.packets.toString())
        Line("Room for an update", "${info.otaMaxSize / 1024} KB")
        Line("Password", if (info.defaultPassword) "default" else "set", if (info.defaultPassword) Warn else Good)
        if (master) {
            Line("CAN board", boardNames.getOrElse(info.boardType) { "?" })
            TextButton(onClick = { boardDialog = true }, enabled = canChange) { Text("Change board type") }
        }
    }
    if (boardDialog) {
        AlertDialog(
            onDismissRequest = { boardDialog = false },
            title = { Text("CAN board of the master") },
            text = {
                Column {
                    Text("Selects the pins and CAN drivers. The master restarts.", style = MaterialTheme.typography.bodySmall)
                    boardNames.forEachIndexed { i, name ->
                        TextButton(onClick = {
                            boardDialog = false
                            if (i != info.boardType) onBoard(i)
                        }) { Text(if (i == info.boardType) "$name (current)" else name) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { boardDialog = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun LightSection(info: ModuleInfo, state: LightState) {
    Section(if (info.role == Role.MASTER) "Lights (what the master sends)" else "Lights (what this module received)") {
        Line("Brightness", "${state.brightness * 100 / 255} %")
        val doors = listOf("Front right", "Front left", "Rear right", "Rear left")
        for (i in 0..3) Line(doors[i], doorStateNames.getOrElse(state.doorStates[i]) { "state ${state.doorStates[i]}" })
        Line("Welcome animation in use", Welcome.name(state.activeWelcome).substringBefore(" —"))
        if (info.role == Role.MASTER) Line("Footwell", if (state.footwellOn) "on" else "off")
    }
}

@Composable
private fun CarSection(car: CarState) {
    fun yes(b: Boolean) = if (b) "yes" else "no"
    fun age(ms: Long?) = when {
        ms == null -> "never"
        ms < 1000 -> "$ms ms ago"
        else -> "${ms / 1000} s ago"
    }
    val doors = listOf("front right", "front left", "rear right", "rear left")
    Section("CAN bus") {
        Line("Vehicle bus", if (car.vehicleBusOk) "started" else "failed to start", if (car.vehicleBusOk) Good else Bad)
        Line("Vehicle frames", "${car.vehicleFrames}, last ${age(car.vehicleAgeMs)}")
        Line("Chassis bus", if (car.chassisBusOk) "started" else "failed to start", if (car.chassisBusOk) Good else Bad)
        Line("Chassis frames", "${car.chassisFrames}, last ${age(car.chassisAgeMs)}")
        // Chosen automatically by the master: the input that delivers each frame most often.
        car.sources.forEachIndexed { i, src ->
            val (id, what) = CarState.sourceIds[i]
            Line(
                "0x%03X %s".format(id, what),
                when (src) { 0 -> "vehicle bus"; 1 -> "chassis bus"; else -> "not seen yet" },
                if (src > 1) Warn else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
    Section("What the master reads from the car") {
        Line("Display", if (car.displayOn) "on, brightness ${car.brightness * 100 / 255} %" else "off (car asleep)")
        Line("Ambient Light switch", if (car.ambientLight) "on" else "off")
        Line("Gear", car.gearText)
        Line("Open doors", doors.filterIndexed { i, _ -> car.doorOpen[i] }.joinToString().ifEmpty { "none" })
        Line("Frunk", if (car.frunkOpen) "open" else "closed")
        Line("Unbuckled, occupied seats", doors.filterIndexed { i, _ -> car.beltUnbuckled[i] }.joinToString().ifEmpty { "none" })
        Line("Turn signal", listOfNotNull("left".takeIf { car.turningLeft }, "right".takeIf { car.turningRight }).joinToString().ifEmpty { "off" })
        Line("Blind spot", listOfNotNull("left".takeIf { car.blindSpotLeft }, "right".takeIf { car.blindSpotRight }).joinToString().ifEmpty { "clear" })
        Line("Autosteer", yes(car.autosteer))
        if (car.autosteer) Line("Hands on the wheel", if (car.handsOnRequired) yes(car.handsOn) else "not requested")
    }
}
