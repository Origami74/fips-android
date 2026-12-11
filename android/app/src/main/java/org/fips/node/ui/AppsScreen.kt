package org.fips.node.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import org.fips.node.NodeStatus
import org.fips.node.vpn.DnsOverride
import org.fips.node.vpn.VpnSharing

/**
 * Apps using this node, two ways:
 *
 * - The VPN ("Let other apps use this node"): every app on the phone reaches
 *   `.fips` names and fd00::/8 through the node. Takes the phone's one VPN
 *   slot, so it is off by default and warns when another VPN is up.
 * - Direct attach: FIPS-aware apps bind the node's service and get their own
 *   packet pipe, no VPN needed. Each app also needs the user's permission,
 *   granted and revoked in that app's own settings.
 */
@Composable
fun AppsScreen(
    status: NodeStatus,
    vpnWanted: Boolean,
    vpn: VpnSharing.State,
    onVpn: (Boolean) -> Unit,
    onSharing: (Boolean) -> Unit,
    onBack: () -> Unit,
) = Page("Apps using this node", onBack) {
    val pm = LocalContext.current.packageManager

    Panel {
        SwitchRow(
            "Let other apps use this node",
            "Any app can reach the mesh. Uses the phone's VPN slot: only one VPN can run at a time.",
            vpnWanted,
            onVpn,
        )
        when {
            vpn.failure != null -> Text(VpnSharing.explain(vpn.failure), color = Look.amber, fontSize = 13.sp)
            vpnWanted && vpn.up -> Quiet("VPN is up.")
            vpnWanted && status.phase != NodeStatus.Phase.ON -> Quiet("Starts with the node.")
        }
    }

    DnsOverridePanel()

    Panel {
        SwitchRow(
            "FIPS apps attach directly",
            "Apps built for FIPS use the node without the VPN, each with your permission.",
            status.sharing,
            onSharing,
        )
    }

    Panel("Attached now") {
        when {
            !status.sharing -> Quiet("Direct attach is off.")
            status.apps.isEmpty() -> Quiet("No app is attached.")
            else -> status.apps.forEach { app ->
                val name = pm.getPackagesForUid(app.uid)?.firstOrNull()?.let { pkg ->
                    runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                } ?: "uid ${app.uid}"
                Column {
                    Text(name, color = Look.text)
                    Text("for ${Format.duration(app.sinceS)}", color = Look.textQuiet, fontSize = 12.sp)
                }
            }
        }
    }

    Panel("For developers") {
        Quiet(
            "Bind Intent(\"org.fips.NODE\") holding org.fips.permission.USE_NODE, or use the " +
                "org.fips.client library. attach() gives a packet pipe: run fips-host's " +
                "share::Client on it.",
        )
    }
}

/** Resolvers on the mesh, by npub, for the VPN's DNS. See [DnsOverride]. */
@Composable
private fun DnsOverridePanel() = Panel("DNS override") {
    val context = LocalContext.current
    var saved by remember { mutableStateOf(DnsOverride.get(context)) }
    var text by remember { mutableStateOf(saved.joinToString("\n")) }
    Quiet(
        "Send apps' DNS to resolvers on the mesh: paste their npubs. If none of them " +
            "answers, the lookup fails. It never goes to the network's DNS instead.",
    )
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("npub1…, one per line") },
        textStyle = androidx.compose.ui.text.TextStyle(fontFamily = Look.mono, fontSize = 13.sp, color = Look.text),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Look.cyan,
            unfocusedBorderColor = Look.border,
            focusedLabelColor = Look.cyan,
            unfocusedLabelColor = Look.textQuiet,
            cursorColor = Look.cyan,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
    if (DnsOverride.parse(text) != saved) {
        TextButton(onClick = {
            saved = DnsOverride.parse(text)
            DnsOverride.set(context, saved)
            text = saved.joinToString("\n")
        }) { Text("Save", color = Look.cyan) }
    }
    Quiet(
        if (saved.isEmpty()) "DNS: the network's resolvers."
        else "DNS: ${saved.size} server${if (saved.size == 1) "" else "s"}, nothing else (fails closed).",
    )
}

@Composable
private fun SwitchRow(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Look.text)
            Quiet(hint)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Look.page,
                checkedTrackColor = Look.cyan,
                uncheckedTrackColor = Look.page,
                uncheckedBorderColor = Look.border,
            ),
        )
    }
}

/** Shown before taking the VPN slot from another VPN that is up now. */
@Composable
fun OtherVpnDialog(onGo: () -> Unit, onCancel: () -> Unit) = AlertDialog(
    onDismissRequest = onCancel,
    containerColor = Look.panel,
    title = { Text("Another VPN is on", color = Look.text) },
    text = {
        Text(
            "Android runs one VPN at a time. Turning this on disconnects the other VPN. " +
                "If that VPN is set to always-on, Android won't let FIPS take over: turn always-on " +
                "off for it in Settings › Network › VPN first.",
            color = Look.textQuiet,
        )
    },
    confirmButton = { TextButton(onClick = onGo) { Text("Turn on anyway", color = Look.cyan) } },
    dismissButton = { TextButton(onClick = onCancel) { Text("Cancel", color = Look.textQuiet) } },
)
