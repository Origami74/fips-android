package org.fips.node.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fips.node.NodeStatus

/**
 * Home: one big switch over the mesh globe. Under it, what state the node is
 * in, the numbers it reports (a number it has not given is left out, never
 * shown as 0), who this node is, and the pages for peers and apps.
 */
@Composable
fun HomeScreen(
    status: NodeStatus,
    onToggle: (Boolean) -> Unit,
    onPeers: () -> Unit,
    onLanes: () -> Unit,
    onApps: () -> Unit,
    /** Bumped when a lane switch changed, so the hint is read again. */
    lanesRev: Int = 0,
) {
    val on = status.on
    Column(
        Modifier.fillMaxSize().background(Look.page).systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = if (on) 12.dp else 64.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        status.error?.let { Banner(it); Spacer(Modifier.height(12.dp)) }

        Box(Modifier.fillMaxWidth().height(264.dp), contentAlignment = Alignment.Center) {
            MeshBackdrop(on = on, modifier = Modifier.requiredSize(420.dp, 320.dp))
            PowerButton(on = on, changing = status.changing, stopping = status.phase == NodeStatus.Phase.STOPPING) {
                onToggle(!on)
            }
        }

        Text(
            when (status.phase) {
                NodeStatus.Phase.STARTING -> "Turning on…"
                NodeStatus.Phase.STOPPING -> "Turning off…"
                NodeStatus.Phase.ON -> "FIPS is on"
                NodeStatus.Phase.OFF -> "FIPS is off"
            },
            color = Look.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 18.dp),
        )
        subtitle(status)?.let {
            Text(it, color = Look.textQuiet, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.height(22.dp))

        if (on) {
            StatsGrid(stats(status))
            status.npub?.let { npub ->
                Spacer(Modifier.height(10.dp))
                Column(Modifier.fillMaxWidth().background(Look.panel, Look.panelShape).padding(horizontal = 14.dp, vertical = 4.dp)) {
                    CopyRow("Address (npub)", npub, NodeStatus.short(npub))
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        LinkRow("Peers", hint = peersHint(status), onClick = onPeers)
        Spacer(Modifier.height(10.dp))
        val context = androidx.compose.ui.platform.LocalContext.current
        LinkRow("Ways to connect", hint = lanesRev.let { lanesHint(context) }, onClick = onLanes)
        Spacer(Modifier.height(10.dp))
        LinkRow("Apps using this node", hint = appsHint(status), onClick = onApps)
    }
}

private fun subtitle(s: NodeStatus): String? = when {
    s.changing -> null
    !s.on -> "Tap to join the mesh"
    s.linked == 0 && s.savedPeers.isEmpty() -> "Looking for nodes on this Wi-Fi"
    s.linked == 0 -> "Looking for peers"
    else -> null
}

private fun peersHint(s: NodeStatus): String = when {
    s.on -> "${s.linked} linked"
    s.savedPeers.isNotEmpty() -> "${s.savedPeers.size} added"
    else -> "Add a peer"
}

private fun appsHint(s: NodeStatus): String = when {
    !s.sharing -> "Off"
    s.apps.isEmpty() -> "None"
    else -> "${s.apps.size}"
}

@Composable
private fun Banner(text: String) {
    Text(
        text, color = Look.amber, fontSize = 13.sp,
        modifier = Modifier.fillMaxWidth().background(Look.panel, Look.panelShape).padding(12.dp),
    )
}

@Composable
private fun PowerButton(on: Boolean, changing: Boolean, stopping: Boolean, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val ring by animateColorAsState(if (on || changing) Look.cyan else Look.border, tween(200), label = "ring")
    val glyph by animateColorAsState(if (on) Look.cyanBright else Look.textQuiet, tween(200), label = "glyph")
    Box(
        Modifier.size(160.dp)
            .shadow(if (on) 28.dp else 0.dp, CircleShape, ambientColor = Look.cyan, spotColor = Look.cyan)
            .clip(CircleShape)
            .background(Look.page.copy(alpha = 0.85f))
            .border(5.dp, ring, CircleShape)
            .clickable(enabled = !changing, role = Role.Switch) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            }
            .semantics {
                contentDescription = if (on) "Turn FIPS off" else "Turn FIPS on"
                stateDescription = when {
                    stopping -> "Turning off"
                    changing -> "Turning on"
                    on -> "On"
                    else -> "Off"
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (changing) {
            CircularProgressIndicator(color = Look.cyan, strokeWidth = 3.dp, modifier = Modifier.size(44.dp))
        } else {
            Icon(Glyphs.Power, contentDescription = null, tint = glyph, modifier = Modifier.size(64.dp))
        }
    }
}

private data class Stat(val label: String, val value: String, val note: String? = null)

private fun stats(s: NodeStatus): List<Stat> = buildList {
    add(Stat("Peers", "${s.linked}"))
    s.uptimeS?.let { add(Stat("Up", Format.duration(it))) }
    s.bestPeer?.let { add(Stat("Best ping", Format.ms(it.srttMs!!))) }
    add(Stat("Apps", if (s.sharing) "${s.apps.size}" else "Off"))
}

/** The numbers in one strip: one panel, a cell each, thin dividers. */
@Composable
private fun StatsGrid(stats: List<Stat>) {
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).background(Look.panel, Look.panelShape)
            .padding(vertical = 10.dp),
    ) {
        stats.forEachIndexed { i, s ->
            if (i > 0) Box(Modifier.width(0.5.dp).fillMaxHeight().background(Look.border))
            Column(
                Modifier.weight(1f).padding(horizontal = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(s.value, color = Look.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(s.label, color = Look.textQuiet, fontSize = 11.sp, maxLines = 1)
            }
        }
    }
}

/** Numbers as people read them. */
object Format {
    fun duration(seconds: Long): String = when {
        seconds < 60 -> "${seconds}s"
        seconds < 3_600 -> "${seconds / 60}m"
        seconds < 86_400 -> "${seconds / 3_600}h ${seconds % 3_600 / 60}m"
        else -> "${seconds / 86_400}d ${seconds % 86_400 / 3_600}h"
    }

    fun ms(ms: Double): String = if (ms < 10) "%.1f ms".format(ms) else "${ms.toLong()} ms"
}
