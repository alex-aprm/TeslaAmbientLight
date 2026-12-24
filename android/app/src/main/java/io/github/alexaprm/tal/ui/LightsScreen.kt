package io.github.alexaprm.tal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.alexaprm.tal.AppViewModel
import io.github.alexaprm.tal.CarConfig
import io.github.alexaprm.tal.Feature
import io.github.alexaprm.tal.Rgb
import io.github.alexaprm.tal.Strip
import io.github.alexaprm.tal.Welcome

private class Preset(val name: String, val start: Rgb, val end: Rgb)

private val presets = listOf(
    Preset("Stock", Rgb(255, 0, 255), Rgb(0, 230, 255)),
    Preset("Ice", Rgb(255, 255, 255), Rgb(0, 120, 255)),
    Preset("Sunset", Rgb(255, 90, 0), Rgb(255, 0, 140)),
    Preset("Aurora", Rgb(0, 255, 120), Rgb(150, 0, 255)),
    Preset("Ember", Rgb(255, 0, 0), Rgb(255, 150, 0)),
    Preset("Ocean", Rgb(0, 60, 255), Rgb(0, 255, 200)),
    Preset("White", Rgb(255, 255, 255), Rgb(255, 255, 255)),
    Preset("Warm", Rgb(255, 170, 80), Rgb(255, 170, 80)),
)

@Composable
fun LightsScreen(vm: AppViewModel) {
    val ui by vm.lights.collectAsStateWithLifecycle()
    val found by vm.modules.collectAsStateWithLifecycle()
    val masterInRange = found.values.any { it.role == io.github.alexaprm.tal.Role.MASTER }

    // Load once the master shows up.
    LaunchedEffect(masterInRange) {
        if (ui.config == null && masterInRange) vm.loadLights()
    }

    val config = ui.config
    if (config == null) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (ui.loading) {
                CircularProgressIndicator()
                Spacer(Modifier.height(16.dp))
                Text("Connecting to the master…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(
                    ui.error ?: "Light settings live on the master module. Looking for it…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                OutlinedButton(onClick = { vm.loadLights() }) { Text("Try again") }
            }
        }
        return
    }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ui.error?.let { Text("Not saved: $it", color = Bad) }

        Section("Colour") {
            StripPreview(config)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (preset in presets) {
                    val selected = preset.start == config.colorStart && preset.end == config.colorEnd
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.clickable {
                            vm.setConfig(config.copy(colorStart = preset.start, colorEnd = preset.end), persist = true)
                        },
                    ) {
                        Box(
                            Modifier
                                .size(46.dp)
                                .clip(CircleShape)
                                .background(Brush.horizontalGradient(listOf(preset.start.toColor(), preset.end.toColor())))
                                .border(2.dp, if (selected) Color.White else Color.Transparent, CircleShape)
                        )
                        Text(preset.name, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
            ColorEditor("Front of the car", config.colorStart) { rgb, done ->
                vm.setConfig(config.copy(colorStart = rgb), persist = done)
            }
            ColorEditor("Rear of the car", config.colorEnd) { rgb, done ->
                vm.setConfig(config.copy(colorEnd = rgb), persist = done)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Brightness", Modifier.weight(1f))
                Text("${config.brightnessScale * 100 / 255} %", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Slider(
                value = config.brightnessScale.toFloat(),
                onValueChange = { vm.setConfig(config.copy(brightnessScale = it.toInt()), persist = false) },
                onValueChangeFinished = { vm.setConfig(vm.lights.value.config ?: config, persist = true) },
                valueRange = 25f..255f,
            )
            Text(
                "On top of the car's own display brightness, which the strips keep following.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Section("Welcome animation") {
            var menu by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(Welcome.name(config.welcome).substringBefore(" —"))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        for ((id, name) in Welcome.names) {
                            DropdownMenuItem(
                                text = { Text(name, fontWeight = if (id == config.welcome) FontWeight.Bold else FontWeight.Normal) },
                                onClick = {
                                    menu = false
                                    vm.setConfig(config.copy(welcome = id), persist = true)
                                },
                            )
                        }
                    }
                }
                FilledTonalButton(onClick = { vm.replayWelcome() }) { Text("Play") }
            }
            Text(
                "Plays when the car wakes up and when a door closes. Play shows it now on every door that is idle.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Section("Strips") {
            FilledTonalButton(onClick = { vm.blinkAll() }, modifier = Modifier.fillMaxWidth()) { Text("Blink all strips") }
            Text(
                "LED counts. The mirror's middle segment is worked out from its count.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            for (i in config.leds.indices) {
                Stepper(Strip.entries[i].title, config.leds[i], 1..CarConfig.maxLeds(i)) { n ->
                    vm.setConfig(config.copy(leds = config.leds.toMutableList().also { it[i] = n }), persist = true)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(
                "Brightness correction per strip, to even them out.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            for (strip in Strip.entries) {
                val value = config.trim[strip.ordinal]
                fun with(v: Int) = config.copy(trim = config.trim.toMutableList().also { it[strip.ordinal] = v })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(strip.title, Modifier.weight(1f))
                    Text("$value %", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Slider(
                    value = value.toFloat(),
                    onValueChange = { vm.setConfig(with(it.toInt()), persist = false) },
                    onValueChangeFinished = { vm.setConfig(vm.lights.value.config ?: config, persist = true) },
                    valueRange = 0f..CarConfig.MAX_TRIM.toFloat(),
                )
            }
        }

        Section("Features") {
            for (feature in Feature.entries) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(feature.title)
                        if (feature.description.isNotEmpty())
                            Text(feature.description, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = config.has(feature), onCheckedChange = { vm.setConfig(config.with(feature, it), persist = true) })
                }
            }
        }

        // The LED counts and corrections describe the hardware: keep them.
        Button(onClick = {
            vm.setConfig(
                CarConfig(leds = config.leds, trim = config.trim),
                persist = true,
            )
        }, modifier = Modifier.fillMaxWidth()) {
            Text("Back to the stock look")
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** A number with − and + buttons; a long press is not needed for the small ranges here. */
@Composable
private fun Stepper(title: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.weight(1f))
        OutlinedButton(onClick = { onChange((value - 1).coerceIn(range)) }, enabled = value > range.first) { Text("−") }
        Text("$value", Modifier.width(36.dp), fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = { onChange((value + 1).coerceIn(range)) }, enabled = value < range.last) { Text("+") }
    }
}

/** The side of the car as the strips show it: front door, the dark B-pillar, rear door. */
@Composable
private fun StripPreview(config: CarConfig) {
    val start = config.colorStart.toColor()
    val end = config.colorEnd.toColor()
    val dim = 0.35f + 0.65f * config.brightnessScale / 255f
    Column {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            // 25 LEDs' worth hidden in the pillar, as in the firmware.
            // Left side: front left and rear left door.
            val total = (config.leds[1] + 25 + config.leds[3]).toFloat()
            val front = config.leds[1] / total
            val gap = 25f / total
            val brush = Brush.horizontalGradient(listOf(start, end), startX = 0f, endX = size.width)
            val y = size.height / 2
            for ((width, alpha) in listOf(26.dp.toPx() to 0.10f, 14.dp.toPx() to 0.22f, 5.dp.toPx() to 1f)) {
                drawRoundRect(brush, Offset(0f, y - width / 2), Size(size.width * front, width), CornerRadius(width / 2), alpha = alpha * dim)
                drawRoundRect(
                    brush, Offset(size.width * (front + gap), y - width / 2), Size(size.width * (1 - front - gap), width),
                    CornerRadius(width / 2), alpha = alpha * dim,
                )
            }
        }
        Row {
            Text("front door", Modifier.weight(config.leds[1].toFloat()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("rear door", Modifier.weight(config.leds[3].toFloat()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val rainbow = listOf(0f, 60f, 120f, 180f, 240f, 300f, 360f).map { rgbOf(it, 1f).toColor() }

@Composable
private fun ColorEditor(title: String, color: Rgb, onChange: (Rgb, done: Boolean) -> Unit) {
    // Hue is kept here: a fully desaturated colour has none to read back.
    var hue by remember { mutableFloatStateOf(color.toHueSaturation().first) }
    var saturation by remember { mutableFloatStateOf(color.toHueSaturation().second) }
    LaunchedEffect(color) {
        if (rgbOf(hue, saturation) != color) {
            val (h, s) = color.toHueSaturation()
            if (s > 0f) hue = h
            saturation = s
        }
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(color.toColor())
            )
            Spacer(Modifier.width(8.dp))
            Text(title)
        }
        TrackSlider(hue, 0f..360f, Brush.horizontalGradient(rainbow), { hue = it; onChange(rgbOf(hue, saturation), false) }) {
            onChange(rgbOf(hue, saturation), true)
        }
        TrackSlider(
            saturation, 0f..1f, Brush.horizontalGradient(listOf(Color.White, rgbOf(hue, 1f).toColor())),
            { saturation = it; onChange(rgbOf(hue, saturation), false) },
        ) {
            onChange(rgbOf(hue, saturation), true)
        }
    }
}

/** A slider whose track is a colour gradient. */
@Composable
private fun TrackSlider(value: Float, range: ClosedFloatingPointRange<Float>, brush: Brush, onChange: (Float) -> Unit, onDone: () -> Unit) {
    Box(contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp)
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(brush)
        )
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onDone,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.Transparent,
                inactiveTrackColor = Color.Transparent,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
            ),
        )
    }
}
