package org.fips.node.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fips.node.Battery
import org.fips.node.NodeStatus
import org.fips.node.lanes.Lane
import org.fips.node.lanes.Lanes
import org.fips.node.lanes.Requirement

/** Icon for each lane. */
fun Lane.glyph(): ImageVector = laneGlyph(key)

/** Icon for a lane key: "lan", "ble", "aware", "usb", "internet". */
fun laneGlyph(key: String): ImageVector = when (key) {
    "ble" -> Glyphs.Bluetooth
    "aware" -> Glyphs.Aware
    "usb" -> Glyphs.Usb
    "lan" -> Glyphs.Lan
    else -> Glyphs.Globe
}

/** Peers linked over [lane] now: any of their paths on it. */
fun linksOver(lane: Lane, peers: List<NodeStatus.Peer>): Int = peers.count { p ->
    p.connected && p.paths.any { it.lane == lane.key && it.state != "dead" }
}

/**
 * The ways this phone reaches its neighbours, each with its switch. A switch
 * never restarts the node: it starts and stops that radio only. Under a lane
 * that is on: whatever it still needs (a permission, location services), each
 * with its own button.
 */
@Composable
fun LanesScreen(
    status: NodeStatus,
    /** Bumped by the caller whenever a switch or permission changed. */
    rev: Int,
    onToggle: (Lane, Boolean) -> Unit,
    onFix: (Lane, Requirement) -> Unit,
    onRestart: () -> Unit,
    onBack: () -> Unit,
) = Page("Ways to connect", onBack) {
    val context = LocalContext.current
    @Suppress("UNUSED_EXPRESSION") rev
    Panel {
        Lanes.all.forEachIndexed { i, lane ->
            if (i > 0) HorizontalDivider(color = Look.border, thickness = 0.5.dp)
            val supported = lane.supported(context)
            val on = supported && Lanes.enabled(context, lane)
            val missing = if (on) lane.requirements(context).filterNot { it.met(context) } else emptyList()
            val links = linksOver(lane, status.peers)
            // Switched off with a link still up: only USB can be left like
            // that (the others close with their radio).
            val lingering = !on && status.on && links > 0
            val line = when {
                !supported -> "This phone doesn't have it."
                on && status.on && links > 0 -> if (links == 1) "1 link" else "$links links"
                else -> lane.hint
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(
                    lane.glyph(),
                    contentDescription = null,
                    tint = when {
                        !supported -> Look.border
                        missing.isNotEmpty() -> Look.amber
                        on && links > 0 && status.on -> Look.cyanBright
                        on -> Look.cyan
                        else -> Look.textQuiet
                    },
                    modifier = Modifier.size(24.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(lane.title, color = if (supported) Look.text else Look.textQuiet)
                    Text(line, color = Look.textQuiet, fontSize = 13.sp, lineHeight = 18.sp)
                }
                Switch(
                    checked = on,
                    enabled = supported,
                    onCheckedChange = { onToggle(lane, it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Look.page,
                        checkedTrackColor = Look.cyan,
                        uncheckedTrackColor = Look.page,
                        uncheckedBorderColor = Look.border,
                    ),
                )
            }
            missing.forEach { req ->
                SubItem(
                    title = if (req is Requirement.Permission) "Needs: ${req.label}" else req.label,
                    why = req.why,
                    button = if (req is Requirement.Setting) req.button else "Grant",
                    onClick = { onFix(lane, req) },
                )
            }
            if (lingering) {
                SubItem(
                    title = "Still linked over ${lane.title}",
                    why = "The link couldn't be closed from here. Unplug the cable, or restart the node to drop it.",
                    button = "Restart",
                    onClick = onRestart,
                )
            }
        }
    }
    if (!Battery.exempt(context)) {
        Panel {
            SubItem(
                title = "Android may stop FIPS",
                why = "Battery saving cuts the radios while the screen is off. Leave FIPS out of it to stay on the mesh.",
                button = "Allow",
                onClick = { runCatching { context.startActivity(Battery.ask(context)) } },
            )
        }
    }
    Panel {
        Quiet(
            "The internet lane (public nodes and peers you added) is always on while the node is. " +
                "Bluetooth is the slowest: links move to Wi-Fi, the LAN or USB when one of those is up.",
        )
    }
}

/** A line under a lane: what is wrong, why, and the button that fixes it. */
@Composable
private fun SubItem(title: String, why: String, button: String, onClick: () -> Unit) {
    Row(
        Modifier.padding(start = 38.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Look.amber, fontSize = 13.sp)
            Text(why, color = Look.textQuiet, fontSize = 12.sp, lineHeight = 16.sp)
        }
        OutlinedButton(
            onClick = onClick,
            border = BorderStroke(1.dp, Look.amber),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Look.amber, containerColor = Color.Transparent),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            modifier = Modifier.heightIn(min = 32.dp),
        ) { Text(button, fontSize = 13.sp) }
    }
    Spacer(Modifier.size(2.dp))
}

/** One line for the home page: the lanes that are on. */
fun lanesHint(context: android.content.Context): String {
    val on = Lanes.all.filter { it.supported(context) && Lanes.enabled(context, it) }
    val needs = on.any { lane -> lane.requirements(context).any { !it.met(context) } }
    val text = when (on.size) {
        0 -> "Internet only"
        Lanes.all.count { it.supported(context) } -> "All on"
        else -> on.joinToString(", ") { it.title }
    }
    return if (needs) "$text · needs attention" else text
}
