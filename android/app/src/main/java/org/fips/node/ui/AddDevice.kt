package org.fips.node.ui

import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.fips.node.Nickname
import org.fips.node.PeerText

/**
 * Add a device by its npub: typed, pasted or scanned. The nickname and the
 * address are optional. [freeName] is the name a device can have for one, see
 * [NicknameField]. [onAdd] returns null, or why the device was not added.
 */
@Composable
fun AddDevicePanel(
    freeName: (npub: String, name: String) -> String?,
    onAdd: (npub: String, addr: String, name: String) -> String?,
) = Panel("Add a device") {
    val context = LocalContext.current
    // Saveable: the scanner is another activity, and this one may be
    // rebuilt behind it.
    var npub by rememberSaveable { mutableStateOf("") }
    var nickname by rememberSaveable { mutableStateOf("") }
    var addr by rememberSaveable { mutableStateOf("") }
    var problem by rememberSaveable { mutableStateOf<String?>(null) }

    fun fill(text: String, otherwise: String) {
        val found = PeerText.parse(text)
        if (found == null) {
            problem = otherwise
            return
        }
        npub = found.npub
        addr = found.addr
        problem = null
    }

    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        // Null when the user backed out, or refused the camera.
        result.contents?.let { fill(it, "That QR code has no npub in it") }
    }

    Field("npub", npub) { npub = it; problem = null }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SmallButton("Paste", Modifier.weight(1f)) {
            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)
            fill(text?.toString().orEmpty(), "There is no npub on the clipboard")
        }
        SmallButton("Scan QR code", Modifier.weight(1f)) {
            scan.launch(
                ScanOptions()
                    .setCaptureActivity(ScanActivity::class.java)
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan the npub of your device")
                    .setBeepEnabled(false),
            )
        }
    }
    NicknameField(nickname, { freeName(npub.trim(), it) }) { nickname = it; problem = null }
    Field("Address, host:port (optional)", addr) { addr = it; problem = null }
    Quiet("Only if you know it. Without one, the device is found nearby, by the address it publishes, or through the mesh.")
    problem?.let { Text(it, color = Look.red, fontSize = 13.sp) }
    Button(
        onClick = {
            problem = onAdd(npub, addr, Nickname.make(nickname).orEmpty())
            if (problem == null) { npub = ""; nickname = ""; addr = "" }
        },
        enabled = npub.isNotBlank() && (nickname.isBlank() || Nickname.make(nickname) != null),
        colors = ButtonDefaults.buttonColors(containerColor = Look.cyan, contentColor = Look.page),
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Add") }
    Quiet("It can then open connections to apps on this phone while the VPN is on. Remove it to stop that.")
    Quiet("Nobody has to accept. For a direct link to a device behind a home router, add this phone there too.")
    Quiet("A device added with a nickname, or without an address, restarts the node, which drops its links for a few seconds.")
}

/** The scanner's own activity, upright: the library's is landscape only
 *  (see the manifest). */
class ScanActivity : CaptureActivity()

@Composable
private fun SmallButton(label: String, modifier: Modifier, onClick: () -> Unit) =
    OutlinedButton(
        onClick = onClick,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Look.cyan),
        modifier = modifier,
    ) { Text(label, maxLines = 1) }

/** One line of text, in the app's look. */
@Composable
fun Field(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        textStyle = TextStyle(fontFamily = Look.mono, fontSize = 13.sp, color = Look.text),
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
