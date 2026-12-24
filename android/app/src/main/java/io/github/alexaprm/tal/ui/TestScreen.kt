package io.github.alexaprm.tal.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.alexaprm.tal.AppViewModel
import io.github.alexaprm.tal.Role
import io.github.alexaprm.tal.TestState

// Firmware door order: front right, front left, rear right, rear left.
private val doorNames = listOf("Front right", "Front left", "Rear right", "Rear left")

@Composable
fun TestScreen(vm: AppViewModel) {
    val test by vm.test.collectAsStateWithLifecycle()
    val found by vm.modules.collectAsStateWithLifecycle()
    val masterInRange = found.values.any { it.role == Role.MASTER }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Section {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Test mode")
                    Text(
                        if (masterInRange) "The lights show the situation below instead of what the car says. " +
                            "Ends when you leave this tab or the app disconnects. Nothing is sent to the car."
                        else "The master module is not in range.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = test != null,
                    enabled = masterInRange,
                    onCheckedChange = { vm.setTest(if (it) TestState() else null) },
                )
            }
        }

        val s = test ?: return@Column
        fun set(new: TestState) = vm.setTest(new)

        Section("Car") {
            Toggle("Display on (car awake)", s.displayOn) { set(s.copy(displayOn = it)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Display brightness", Modifier.weight(1f))
                Text("${s.brightness * 100 / 255} %", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Slider(value = s.brightness.toFloat(), onValueChange = { set(s.copy(brightness = it.toInt())) }, valueRange = 0f..255f)
            Text("Gear")
            Chips(listOf("P", "R", "N", "D"), s.gear - 1) { set(s.copy(gear = it + 1)) }
        }

        Section("Turn signals and blind spot") {
            Toggle("Turn signal left", s.turnLeft) { set(s.copy(turnLeft = it)) }
            Toggle("Turn signal right", s.turnRight) { set(s.copy(turnRight = it)) }
            Toggle("Car in left blind spot", s.blindSpotLeft) { set(s.copy(blindSpotLeft = it)) }
            Toggle("Car in right blind spot", s.blindSpotRight) { set(s.copy(blindSpotRight = it)) }
        }

        Section("Autopilot") {
            Chips(listOf("Off", "Hands on", "Warning", "Alert"), s.handsOn) { set(s.copy(handsOn = it)) }
        }

        Section("Doors") {
            for (i in 0 until 4)
                Toggle("${doorNames[i]} open", s.doorOpen[i]) { on -> set(s.copy(doorOpen = s.doorOpen.toMutableList().also { it[i] = on })) }
        }

        Section("Seat belts (alert shows in Drive)") {
            for (i in 0 until 4)
                Toggle("${doorNames[i]} unbuckled", s.beltUnbuckled[i]) { on ->
                    set(s.copy(beltUnbuckled = s.beltUnbuckled.toMutableList().also { it[i] = on }))
                }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun Toggle(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Chips(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, label ->
            FilterChip(selected = i == selected, onClick = { onSelect(i) }, label = { Text(label) })
        }
    }
}
