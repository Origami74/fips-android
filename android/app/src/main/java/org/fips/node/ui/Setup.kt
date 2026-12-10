package org.fips.node.ui

import android.Manifest
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * One card of the first-start setup: what Android is about to ask for, and
 * why, before it asks. Allow opens Android's own prompt; Not now carries on
 * without it (it can be granted later on the Ways to connect page).
 */
sealed class SetupStep(
    val title: String,
    val body: String,
    val allow: String,
    val glyph: ImageVector,
    val permissions: List<String>,
) {
    data object Notifications : SetupStep(
        title = "Notifications",
        body = "FIPS keeps a notification while the node runs, so you can always see it is on " +
            "and turn it off.",
        allow = "Allow notifications",
        glyph = Glyphs.Power,
        permissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
    )

    data object KeepRunning : SetupStep(
        title = "Keep running",
        body = "Android asks to let FIPS run in the background, so it stays on the mesh while the screen is off.",
        allow = "Allow",
        glyph = Glyphs.Power,
        permissions = emptyList(), // not a permission: Battery.ask
    )

    class Nearby(missing: List<String>) : SetupStep(
        title = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "Nearby devices" else "Location",
        body = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "To reach phones around you without the internet, over Bluetooth and Wi-Fi Aware. " +
                "FIPS doesn't use it to find out where you are."
        } else {
            "Android 10 and 11 call Bluetooth and Wi-Fi Aware scanning \"location\". FIPS uses it " +
                "only to reach phones around you, never to find out where you are."
        },
        allow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "Allow nearby devices" else "Allow",
        glyph = Glyphs.Bluetooth,
        permissions = missing,
    )
}

@Composable
fun SetupCard(step: SetupStep, index: Int, count: Int, onAllow: () -> Unit, onSkip: () -> Unit) = Dialog(
    onDismissRequest = onSkip,
    properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.fillMaxWidth().background(Look.panel, RoundedCornerShape(20.dp)).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Progress: one segment per card.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(count) { i ->
                    Box(
                        Modifier.weight(1f).height(4.dp).background(
                            if (i <= index) Look.cyan else Look.border,
                            RoundedCornerShape(2.dp),
                        ),
                    )
                }
            }
            Text("Before FIPS starts · ${index + 1} of $count", color = Look.textQuiet, fontSize = 12.sp)
            Box(
                Modifier.size(52.dp).background(Look.cyan.copy(alpha = 0.12f), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(step.glyph, contentDescription = null, tint = Look.cyanBright, modifier = Modifier.size(28.dp))
            }
            Text(step.title, color = Look.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text(step.body, color = Look.textQuiet, fontSize = 14.sp, lineHeight = 20.sp)
            Button(
                onClick = onAllow,
                colors = ButtonDefaults.buttonColors(containerColor = Look.cyan, contentColor = Look.page),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(step.allow) }
            TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
                Text("Not now", color = Look.textQuiet)
            }
        }
    }
}
