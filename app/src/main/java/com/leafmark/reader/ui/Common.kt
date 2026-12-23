package com.leafmark.reader.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.leafmark.reader.core.App

private val Light = lightColorScheme(
    primary = Color(0xFF14625C), onPrimary = Color.White, primaryContainer = Color(0xFFCBE6DF), onPrimaryContainer = Color(0xFF06302C),
    secondary = Color(0xFF8A5A14), secondaryContainer = Color(0xFFFBE3BC), onSecondaryContainer = Color(0xFF3A2500),
    background = Color(0xFFFBF8F1), surface = Color(0xFFFBF8F1), surfaceVariant = Color(0xFFECE7DA), onSurface = Color(0xFF1C2422), onSurfaceVariant = Color(0xFF55605D),
    surfaceContainer = Color(0xFFF3EEE2), surfaceContainerLow = Color(0xFFF7F3E9), surfaceContainerHigh = Color(0xFFEDE8DB), outlineVariant = Color(0xFFD5D0C2),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF86CFC3), onPrimary = Color(0xFF05332E), primaryContainer = Color(0xFF1D4A46), onPrimaryContainer = Color(0xFFCBE6DF),
    secondary = Color(0xFFF2B75E), secondaryContainer = Color(0xFF4A3614), onSecondaryContainer = Color(0xFFFBE3BC),
    background = Color(0xFF101716), surface = Color(0xFF101716), surfaceVariant = Color(0xFF283331), onSurface = Color(0xFFE0E6E3), onSurfaceVariant = Color(0xFFA3B0AC),
    surfaceContainer = Color(0xFF182120), surfaceContainerLow = Color(0xFF141C1B), surfaceContainerHigh = Color(0xFF202A28), outlineVariant = Color(0xFF394542),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = when (App.prefs.appTheme) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
    val t = Typography()
    fun s(x: androidx.compose.ui.text.TextStyle) = x.copy(fontFamily = FontFamily.Serif)
    MaterialTheme(if (dark) Dark else Light, typography = t.copy(headlineMedium = s(t.headlineMedium), headlineSmall = s(t.headlineSmall), titleLarge = s(t.titleLarge)), content = content)
}

@Composable
fun SwitchRow(label: String, value: Boolean, set: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().clickable { set(!value) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(label, Modifier.weight(1f).padding(end = 12.dp)); Switch(value, set)
}

@Composable
fun SliderRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, done: () -> Unit = {}, set: (Float) -> Unit) = Column(Modifier.padding(top = 6.dp)) {
    Row { Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall); Text(shown, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
    Slider(value.coerceIn(range), set, valueRange = range, onValueChangeFinished = done)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Choice(options: List<Pair<String, String>>, selected: String, set: (String) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    options.forEach { (k, n) -> FilterChip(k == selected, { set(k) }, { Text(n) }) }
}
