package org.fips.node.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Line icons on a 24 grid, stroked, so they tint like text. */
object Glyphs {
    private fun line(name: String, build: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = build,
        ).build()

    val Power = line("power") {
        moveTo(12f, 3f); lineTo(12f, 11f)
        moveTo(7.05f, 6.05f)
        arcTo(7f, 7f, 0f, true, false, 16.95f, 6.05f)
    }

    val Copy = line("copy") {
        moveTo(9f, 9f); lineTo(19f, 9f); lineTo(19f, 19f); lineTo(9f, 19f); close()
        moveTo(5f, 15f); lineTo(5f, 5f); lineTo(15f, 5f)
    }

    val Check = line("check") {
        moveTo(5f, 12.5f); lineTo(10f, 17.5f); lineTo(19f, 7f)
    }

    val Chevron = line("chevron") {
        moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f)
    }

    val Back = line("back") {
        moveTo(19f, 12f); lineTo(5f, 12f)
        moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f)
    }

    /** The Bluetooth rune. */
    val Bluetooth = line("bluetooth") {
        moveTo(7f, 7.5f); lineTo(17f, 16.5f); lineTo(12f, 21f); lineTo(12f, 3f); lineTo(17f, 7.5f); lineTo(7f, 16.5f)
    }

    /** Two phones with waves between them: a direct radio link, no router. */
    val Aware = line("aware") {
        // The Wi-Fi fan, read as "direct Wi-Fi": the radio itself, no router.
        moveTo(2.5f, 8.5f); quadTo(12f, 0.5f, 21.5f, 8.5f)
        moveTo(5.5f, 12f); quadTo(12f, 6.5f, 18.5f, 12f)
        moveTo(8.5f, 15.5f); quadTo(12f, 12.5f, 15.5f, 15.5f)
        moveTo(12f, 19.5f); lineTo(12.01f, 19.5f)
    }

    /** The USB trident. */
    val Usb = line("usb") {
        moveTo(12f, 3f); lineTo(12f, 18f)
        moveTo(10f, 5f); lineTo(12f, 3f); lineTo(14f, 5f)
        moveTo(12f, 14f); lineTo(7f, 11f); lineTo(7f, 8.5f)
        moveTo(12f, 12f); lineTo(17f, 9f); lineTo(17f, 6.5f)
        moveTo(16f, 5.5f); lineTo(18f, 5.5f); lineTo(18f, 7.5f); lineTo(16f, 7.5f); close()
        moveTo(13.5f, 19.5f)
        arcTo(1.5f, 1.5f, 0f, true, true, 10.5f, 19.5f)
        arcTo(1.5f, 1.5f, 0f, true, true, 13.5f, 19.5f)
    }

    /** A router with its waves: the local network. */
    val Lan = line("lan") {
        // A local network: one box up top, wired to two below.
        moveTo(9f, 3f); lineTo(15f, 3f); lineTo(15f, 8f); lineTo(9f, 8f); close()
        moveTo(2f, 16f); lineTo(8f, 16f); lineTo(8f, 21f); lineTo(2f, 21f); close()
        moveTo(16f, 16f); lineTo(22f, 16f); lineTo(22f, 21f); lineTo(16f, 21f); close()
        moveTo(12f, 8f); lineTo(12f, 12f)
        moveTo(5f, 16f); lineTo(5f, 12f); lineTo(19f, 12f); lineTo(19f, 16f)
    }

    /** The internet: a globe. */
    val Globe = line("globe") {
        moveTo(21f, 12f); arcTo(9f, 9f, 0f, true, true, 3f, 12f); arcTo(9f, 9f, 0f, true, true, 21f, 12f)
        moveTo(3f, 12f); lineTo(21f, 12f)
        moveTo(12f, 3f); quadTo(16.5f, 7.5f, 16.5f, 12f); quadTo(16.5f, 16.5f, 12f, 21f)
        moveTo(12f, 3f); quadTo(7.5f, 7.5f, 7.5f, 12f); quadTo(7.5f, 16.5f, 12f, 21f)
    }

    /** The mesh: three linked nodes. */
    val Lanes = line("lanes") {
        moveTo(8f, 6f); lineTo(16f, 6f)
        moveTo(7f, 8f); lineTo(11f, 16f)
        moveTo(17f, 8f); lineTo(13f, 16f)
        moveTo(8f, 6f); arcTo(2f, 2f, 0f, true, true, 4f, 6f); arcTo(2f, 2f, 0f, true, true, 8f, 6f)
        moveTo(20f, 6f); arcTo(2f, 2f, 0f, true, true, 16f, 6f); arcTo(2f, 2f, 0f, true, true, 20f, 6f)
        moveTo(14f, 18f); arcTo(2f, 2f, 0f, true, true, 10f, 18f); arcTo(2f, 2f, 0f, true, true, 14f, 18f)
    }

    val Close = line("close") {
        moveTo(6f, 6f); lineTo(18f, 18f)
        moveTo(18f, 6f); lineTo(6f, 18f)
    }
}
