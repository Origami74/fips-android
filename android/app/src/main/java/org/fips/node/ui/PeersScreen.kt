package org.fips.node.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fips.node.NodeStatus

/**
 * Peers: who the node is linked to now, and the peers the user added by hand
 * (an npub and a `host:port`). Nodes on the same Wi-Fi are found by
 * themselves and need no adding.
 */
@Composable
fun PeersScreen(
    status: NodeStatus,
    onAdd: (npub: String, addr: String) -> String?,
    onRemove: (npub: String) -> Unit,
    onBack: () -> Unit,
) = Page("Peers", onBack) {
    Panel("Linked now") {
        when {
            !status.on -> Quiet("The node is off.")
            status.peers.isEmpty() -> Quiet(status.peersError?.let { "Can't read peers yet: $it" } ?: "No peers yet. Nodes on this Wi-Fi are found by themselves.")
            else -> status.peers.sortedByDescending { it.connected }.forEachIndexed { i, p ->
                if (i > 0) androidx.compose.material3.HorizontalDivider(color = Look.border, thickness = 0.5.dp)
                PeerRow(p, status.bootstrap.firstOrNull { it.second == p.npub }?.first ?: p.name.takeIf { it.isNotEmpty() && !it.startsWith("npub") })
            }
        }
    }

    Panel("Public nodes") {
        Quiet("Run by the FIPS project. This phone links to these by default, over UDP, or TCP where UDP is blocked. They see this phone's IP address, not what it sends.")
        status.bootstrap.forEach { (name, npub) ->
            val linked = status.peers.any { it.npub == npub && it.connected }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(8.dp).background(if (linked) Look.green else Look.border, CircleShape))
                Text(name, color = Look.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(NodeStatus.short(npub), color = Look.textQuiet, fontSize = 12.sp)
            }
        }
    }

    Panel("Added by hand") {
        if (status.savedPeers.isEmpty()) Quiet("None. Add a node you know the address of, such as a public FIPS node.")
        status.savedPeers.forEach { p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(NodeStatus.short(p.npub), color = Look.text, fontFamily = Look.mono, fontSize = 13.sp)
                    Text(p.addr, color = Look.textQuiet, fontSize = 12.sp)
                }
                IconButton(onClick = { onRemove(p.npub) }) {
                    Icon(Glyphs.Close, contentDescription = "Remove", tint = Look.textQuiet, modifier = Modifier.size(18.dp))
                }
            }
        }
    }

    Panel("Add a peer") {
        var npub by remember { mutableStateOf("") }
        var addr by remember { mutableStateOf("") }
        var problem by remember { mutableStateOf<String?>(null) }
        Field("npub", npub) { npub = it; problem = null }
        Field("Address (host:port)", addr) { addr = it; problem = null }
        problem?.let { Text(it, color = Look.red, fontSize = 13.sp) }
        Button(
            onClick = {
                problem = onAdd(npub, addr)
                if (problem == null) { npub = ""; addr = "" }
            },
            enabled = npub.isNotBlank() && addr.isNotBlank(),
            colors = ButtonDefaults.buttonColors(containerColor = Look.cyan, contentColor = Look.page),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Add") }
        Quiet("Saved peers are dialled every time the node starts.")
    }
}

/**
 * One peer: its alias (or npub), the link's numbers, then every transport
 * fips holds to it with that path's numbers. The active path is lit; the
 * others are standbys, faded.
 */
@Composable
private fun PeerRow(p: NodeStatus.Peer, alias: String?) {
    val now = System.currentTimeMillis()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Who, and the link's ping on the right.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).background(if (p.connected) Look.green else Look.border, CircleShape))
            Text(alias ?: NodeStatus.short(p.npub), color = Look.text, fontSize = 15.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            p.srttMs?.let { Text(Format.ms(it), color = Look.text, fontSize = 14.sp) }
        }
        Text(
            listOfNotNull(
                alias?.let { NodeStatus.short(p.npub) },
                p.authenticatedAtMs.takeIf { it > 0 }?.let { "up ${Format.duration((now - it).coerceAtLeast(0) / 1000)}" },
                p.lastSeenMs.takeIf { it > 0 }?.let { "seen ${Format.duration((now - it).coerceAtLeast(0) / 1000)} ago" },
            ).joinToString(" · "),
            color = Look.textQuiet, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 16.dp),
        )
        val paths = p.paths.ifEmpty {
            // A core that reports no paths: the one transport it named.
            if (p.transport.isEmpty()) emptyList() else listOf(
                NodeStatus.Path(p.transport, "", if (p.connected) "live" else "", p.connected, "", null, 0, 0.0, null),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            paths.sortedByDescending { it.active }.forEach { PathRow(it, p.address.takeIf { _ -> it.active }) }
        }
    }
}

/**
 * One transport to a peer, two short lines: icon, name and state with its
 * round trip on the right; then fips's numbers for it. The active one sits
 * on a lit band.
 */
@Composable
private fun PathRow(path: NodeStatus.Path, address: String?) {
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
    Row(
        Modifier.fillMaxWidth()
            // Standbys are live links too, only not carrying traffic now:
            // dimmed a little, not greyed out. Dead ones fade further.
            .alpha(if (path.active) 1f else if (path.state == "dead") 0.5f else 0.85f)
            .then(
                if (path.active) Modifier.background(Look.cyan.copy(alpha = 0.10f), shape)
                    .border(1.dp, Look.cyan.copy(alpha = 0.5f), shape)
                else Modifier,
            )
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(laneGlyph(path.lane), contentDescription = null,
            tint = if (path.active) Look.cyanBright else Look.cyan, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(pathTitle(path), color = Look.text, fontSize = 14.sp, maxLines = 1)
                val tag = when {
                    path.active -> "active" to Look.cyan
                    path.state == "dead" || path.state == "suspect" -> path.state to Look.amber
                    path.state == "live" -> "standby" to Look.textQuiet
                    path.state.isNotEmpty() -> path.state to Look.textQuiet
                    else -> null
                }
                tag?.let { (word, color) -> Text(word, color = color, fontSize = 12.sp, maxLines = 1) }
                if (path.role == "backup") Text("backup", color = Look.textQuiet, fontSize = 12.sp, maxLines = 1)
            }
            // An IPv6 link-local address (Wi-Fi Aware, LAN) means nothing
            // to anyone; an IPv4 one is worth a glance.
            val where = address?.takeIf { it.isNotEmpty() && !it.startsWith("[") && it.count { c -> c == ':' } == 1 }
            Text(
                listOfNotNull(
                    path.etx.takeIf { it > 0 }?.let { "etx %.2f".format(it) },
                    path.score?.let { "score %.2f".format(it) },
                    where,
                ).joinToString(" · "),
                color = Look.textQuiet, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Text(path.minRttMs?.let { "$it ms" } ?: "—",
            color = if (path.active) Look.text else Look.textQuiet, fontSize = 13.sp)
    }
}

private fun pathTitle(path: NodeStatus.Path): String = when (path.lane) {
    "ble" -> "Bluetooth"
    "usb" -> "USB"
    "aware" -> "Wi-Fi Aware"
    "lan" -> "LAN · UDP"
    else -> "Internet · ${path.transport.uppercase()}"
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(fontFamily = Look.mono, fontSize = 13.sp, color = Look.text),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Look.cyan,
            unfocusedBorderColor = Look.border,
            focusedLabelColor = Look.cyan,
            unfocusedLabelColor = Look.textQuiet,
            cursorColor = Look.cyan,
        ),
        modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
    )
}
