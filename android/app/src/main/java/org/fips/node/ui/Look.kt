package org.fips.node.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * The fips.network look: navy page, gray-navy panels, one cyan accent with a
 * bright cyan for glow and highlights. Green only means "on". Dark only.
 */
object Look {
    val page = Color(0xFF0D1117)
    val panel = Color(0xFF151525)
    val border = Color(0xFF404060)
    val text = Color(0xFFE0E0E0)
    val textQuiet = Color(0xFF909090)
    val cyan = Color(0xFF5AB7E0)
    val cyanBright = Color(0xFFA8E0F5)
    val green = Color(0xFF40A060)
    val red = Color(0xFFF87171)
    val amber = Color(0xFFF59E0B)
    val mono = FontFamily.Monospace
    val panelShape = RoundedCornerShape(14.dp)
}

@Composable
fun FipsTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Look.cyan,
            onPrimary = Look.page,
            secondary = Look.cyanBright,
            onSecondary = Look.page,
            background = Look.page,
            onBackground = Look.text,
            surface = Look.panel,
            onSurface = Look.text,
            surfaceVariant = Look.panel,
            onSurfaceVariant = Look.textQuiet,
            surfaceContainerHigh = Look.panel,
            outline = Look.border,
            error = Look.red,
        ),
        content = content,
    )
}
