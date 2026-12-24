package org.fips.node.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fips.node.Nickname
import org.fips.node.NodeStatus

/**
 * The nickname of a device, and under it the name that comes of it. [free] is
 * that name as this device can have it: numbered when another has it.
 */
@Composable
fun NicknameField(text: String, free: (String) -> String?, onChange: (String) -> Unit) {
    Field("Nickname (optional)", text, onChange)
    val name = Nickname.make(text)?.let(free)
    when {
        text.isBlank() -> Quiet("Gives it a short name, like homelab.fips. The nickname stays on this phone.")
        name == null -> Quiet("No short name can be made from this. Use letters or numbers.")
        else -> Text("$name.fips", color = Look.text, fontFamily = Look.mono, fontSize = 13.sp)
    }
}

/** Change the nickname of [device]. [onSave] gets the name made of it, empty
 *  for none, and returns null or why it was refused. */
@Composable
fun NicknameDialog(
    device: NodeStatus.SavedPeer,
    free: (String) -> String?,
    onSave: (String) -> String?,
    onClose: () -> Unit,
) {
    var text by rememberSaveable(device.npub) { mutableStateOf(device.alias.orEmpty()) }
    var problem by rememberSaveable(device.npub) { mutableStateOf<String?>(null) }
    val name = Nickname.make(text)
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Look.panel,
        title = { Text("Nickname", color = Look.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Quiet(NodeStatus.short(device.npub))
                NicknameField(text, free) { text = it; problem = null }
                problem?.let { Text(it, color = Look.red, fontSize = 13.sp) }
                Quiet("A change restarts the node, which drops its links for a few seconds.")
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    problem = if (name.orEmpty() == device.alias.orEmpty()) null else onSave(name.orEmpty())
                    if (problem == null) onClose()
                },
                enabled = text.isBlank() || name != null,
            ) { Text("Save", color = if (text.isBlank() || name != null) Look.cyan else Look.textQuiet) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel", color = Look.textQuiet) } },
    )
}
