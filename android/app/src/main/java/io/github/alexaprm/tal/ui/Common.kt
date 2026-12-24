package io.github.alexaprm.tal.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.alexaprm.tal.Rgb

val Good = Color(0xFF6EE7A0)
val Warn = Color(0xFFFBBF24)
val Bad = Color(0xFFF87171)

private val colors = darkColorScheme(
    primary = Color(0xFF7FDBFF),
    onPrimary = Color(0xFF00212C),
    primaryContainer = Color(0xFF12414F),
    onPrimaryContainer = Color(0xFFCFF2FF),
    secondary = Color(0xFFE879F9),
    onSecondary = Color(0xFF3A0044),
    secondaryContainer = Color(0xFF3B2A45),
    onSecondaryContainer = Color(0xFFF6D9FF),
    background = Color(0xFF0B0C10),
    onBackground = Color(0xFFE6E8EE),
    surface = Color(0xFF0B0C10),
    onSurface = Color(0xFFE6E8EE),
    surfaceVariant = Color(0xFF1A1D25),
    onSurfaceVariant = Color(0xFFA5ABB8),
    surfaceContainer = Color(0xFF14161C),
    surfaceContainerHigh = Color(0xFF1A1D25),
    surfaceContainerHighest = Color(0xFF22262F),
    outline = Color(0xFF4A5060),
    outlineVariant = Color(0xFF2A2E38),
    error = Bad,
)

@Composable
fun TalTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
fun Section(title: String? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

/** A "label ........ value" line. */
@Composable
fun Line(label: String, value: String, valueColor: Color = MaterialTheme.colorScheme.onSurface) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Text(value, color = valueColor, style = MaterialTheme.typography.bodyMedium)
    }
}

fun Rgb.toColor() = Color(r, g, b)

/** Hue 0..360 and saturation 0..1 of a strip colour; the value is always full, brightness is set separately. */
fun Rgb.toHueSaturation(): Pair<Float, Float> {
    val hsv = FloatArray(3)
    android.graphics.Color.RGBToHSV(r, g, b, hsv)
    return hsv[0] to hsv[1]
}

fun rgbOf(hue: Float, saturation: Float): Rgb {
    val c = android.graphics.Color.HSVToColor(floatArrayOf(hue.coerceIn(0f, 360f), saturation.coerceIn(0f, 1f), 1f))
    return Rgb(android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c))
}

fun signalText(rssi: Int) = when {
    rssi >= -60 -> "strong"
    rssi >= -75 -> "good"
    rssi >= -88 -> "weak"
    else -> "very weak"
}

fun durationText(seconds: Long): String {
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return when {
        h > 0 -> "$h h $m min"
        m > 0 -> "$m min $s s"
        else -> "$s s"
    }
}
