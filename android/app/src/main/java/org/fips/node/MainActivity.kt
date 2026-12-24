package org.fips.node

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.fips.node.lanes.Lane
import org.fips.node.lanes.Lanes
import org.fips.node.lanes.Requirement
import org.fips.node.service.Sharing
import org.fips.node.ui.AppsScreen
import org.fips.node.ui.FipsTheme
import org.fips.node.ui.HomeScreen
import org.fips.node.ui.LanesScreen
import org.fips.node.ui.OtherVpnDialog
import org.fips.node.ui.PeersScreen
import org.fips.node.ui.SetupCard
import org.fips.node.ui.SetupStep
import org.fips.node.vpn.VpnSharing

class MainActivity : ComponentActivity() {

    /** Bumped when a lane switch or its permissions changed. */
    private var lanesRev by mutableStateOf(0)

    /** Whether the last permission dialog came from one Grant button: a
     *  refusal then opens the app's settings, since Android stops showing a
     *  dialog the user refused twice. */
    private var pendingSingle = false

    private val askLanePermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            val refused = granted.filterValues { !it }.keys
            if (refused.isNotEmpty() && pendingSingle && refused.none { shouldShowRequestPermissionRationale(it) }) {
                // Refused for good: only the app's settings can grant it now.
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.fromParts("package", packageName, null)),
                )
            }
            // A grant can unblock several lanes (one prompt, one group).
            if (Node.status.value.on) Lanes.startAll(this)
            lanesRev++
        }

    // ---- first start: the setup cards ----

    /** The setup cards still to show before the first start; null when none
     *  is up. */
    private var setup by mutableStateOf<List<SetupStep>?>(null)

    private val askSetupPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { nextSetupStep() }

    private val askBattery =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { nextSetupStep() }

    // ---- the VPN ----

    /** Whether the VPN switch is on (the saved wish, not whether it is up). */
    private var vpnWanted by mutableStateOf(false)

    /** Another VPN is up: the warning shows before taking the slot. */
    private var warnOtherVpn by mutableStateOf(false)

    private val askVpn =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) vpnOn() else Toast.makeText(this, "VPN not allowed", Toast.LENGTH_SHORT).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        vpnWanted = VpnSharing.wanted(this)

        setContent {
            FipsTheme {
                val status by Node.status.collectAsStateWithLifecycle()
                val vpn by VpnSharing.state.collectAsStateWithLifecycle()
                if (warnOtherVpn) {
                    OtherVpnDialog(
                        onGo = { warnOtherVpn = false; askConsentThenOn() },
                        onCancel = { warnOtherVpn = false },
                    )
                }
                var page by rememberSaveable { mutableStateOf("home") }
                BackHandler(enabled = page != "home") { page = "home" }
                when (page) {
                    "peers" -> PeersScreen(
                        status = status,
                        freeName = FipsNative::freeName,
                        onAdd = { npub, addr, name -> Node.addPeer(this, npub, addr, name) },
                        onRename = { npub, name -> Node.renamePeer(this, npub, name) },
                        onRemove = { FipsNative.removePeer(it); Node.refresh() },
                        onBack = { page = "home" },
                    )
                    "apps" -> AppsScreen(
                        status = status,
                        vpnWanted = vpnWanted,
                        vpn = vpn,
                        onVpn = { on -> if (on) vpnSwitchedOn() else vpnOff() },
                        onSharing = { Sharing.set(this, it); Node.refresh() },
                        onBack = { page = "home" },
                    )
                    "lanes" -> LanesScreen(
                        status = status,
                        rev = lanesRev,
                        onToggle = { lane, on -> if (on) laneOn(lane) else laneOff(lane) },
                        onFix = { _, req -> fix(req) },
                        onRestart = { Node.restart(this) },
                        onBack = { page = "home" },
                    )
                    else -> HomeScreen(
                        status = status,
                        onToggle = { on -> if (on) switchedOn() else flip(false) },
                        onPeers = { page = "peers" },
                        onLanes = { page = "lanes" },
                        onApps = { page = "apps" },
                        lanesRev = lanesRev,
                    )
                }
                setup?.firstOrNull()?.let { step ->
                    val all = setupTotal
                    SetupCard(
                        step = step,
                        index = all - setup!!.size,
                        count = all,
                        onAllow = { askFor(step) },
                        onSkip = { nextSetupStep() },
                    )
                }
            }
        }
    }

    // ---- first start ----

    private var setupTotal = 0

    /** The power button, on: the first time, the setup cards come first. */
    private fun switchedOn() {
        if (!Setup.done(this)) {
            val steps = setupSteps(this)
            if (steps.isNotEmpty()) {
                setupTotal = steps.size
                setup = steps
                return
            }
            Setup.markDone(this)
        }
        flip(true)
    }

    /** The user's switch: the node goes on or off, with its vibration. Only
     *  here, so a start the user didn't ask for (a reboot, an update, a
     *  restart) stays still; and once, however often the button is tapped. */
    private fun flip(on: Boolean) {
        if (Node.setupError == null && Node.wantedOn(this) != on) {
            NodeHaptics.play(this, on)
        }
        Node.set(this, on)
    }

    /** One card's Allow: Android's own prompt. */
    private fun askFor(step: SetupStep) {
        if (step is SetupStep.KeepRunning) {
            runCatching { askBattery.launch(Battery.ask(this)) }.onFailure { nextSetupStep() }
            return
        }
        askSetupPermission.launch(step.permissions.toTypedArray())
    }

    /** Past one card (allowed, refused or skipped): the next, or the start. */
    private fun nextSetupStep() {
        val rest = setup?.drop(1).orEmpty()
        if (rest.isNotEmpty()) {
            setup = rest
            return
        }
        setup = null
        Setup.markDone(this)
        lanesRev++
        flip(true)
    }

    // ---- lanes ----

    /** Switched on: the switch stays on whatever is granted; what is still
     *  missing shows under it, each with its own button. All missing
     *  permissions are asked for once, here. */
    private fun laneOn(lane: Lane) {
        Lanes.setEnabled(this, lane, true)
        val missing = Lanes.missingPermissions(this, lane)
        if (missing.isNotEmpty()) {
            pendingSingle = false
            askLanePermissions.launch(Lanes.withGroupmates(this, missing).toTypedArray())
        } else {
            startIfRunnable(lane)
        }
        // Wi-Fi Aware needs Wi-Fi on; the radio waits for it, but say so.
        if (lane.key == "aware" &&
            getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled == false
        ) {
            runCatching { startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
                .recoverCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
        lanesRev++
    }

    private fun laneOff(lane: Lane) {
        Lanes.setEnabled(this, lane, false)
        runCatching { lane.stop(this) }
        runCatching { lane.turnedOff(this) }
        lanesRev++
    }

    /** One requirement's button: its permission dialog (with the other
     *  missing ones of its group, so one prompt clears them all), or its
     *  settings. */
    private fun fix(req: Requirement) {
        when (req) {
            is Requirement.Permission -> {
                pendingSingle = true
                askLanePermissions.launch(Lanes.withGroupmates(this, req.names).toTypedArray())
            }
            is Requirement.Setting -> runCatching { startActivity(req.intent) }
        }
    }

    /** Start the lane if the node is on and nothing blocks it. */
    private fun startIfRunnable(lane: Lane) {
        if (Node.status.value.on && Lanes.runnable(this, lane)) runCatching { lane.start(this) }
    }

    // ---- the VPN ----

    /** The checks, in order: another VPN up (warn), consent, then on. */
    private fun vpnSwitchedOn() {
        if (VpnSharing.otherVpnActive(this)) warnOtherVpn = true else askConsentThenOn()
    }

    private fun askConsentThenOn() {
        val consent = VpnSharing.consentIntent(this)
        if (consent != null) askVpn.launch(consent) else vpnOn()
    }

    private fun vpnOn() {
        VpnSharing.setWanted(this, true)
        vpnWanted = true
        val status = Node.status.value
        if (status.phase == NodeStatus.Phase.ON || status.phase == NodeStatus.Phase.STARTING) {
            VpnSharing.startIfWanted(this, status.address)
        }
    }

    private fun vpnOff() {
        VpnSharing.setWanted(this, false)
        vpnWanted = false
        VpnSharing.stop(this)
    }

    override fun onResume() {
        super.onResume()
        lanesRev++ // a permission or setting may have changed in Settings
        // A lane waiting on a permission granted there starts now (start is
        // idempotent for a lane already running).
        if (Node.status.value.on) Lanes.startAll(this)
        // Switched on before, but the node isn't running (the process was
        // restarted): bring it back. Not when the core stopped it with an
        // error, such as after a caught panic: starting would clear the error
        // before anyone saw it, so the app shows it and the switch is the
        // user's.
        if (Node.setupError != null) return
        Node.refresh()
        val status = Node.status.value
        if (Node.wantedOn(this) && status.phase == NodeStatus.Phase.OFF && status.error == null) Node.set(this, true)
    }

    companion object {
        /** The cards the first start shows: only those with something to ask. */
        fun setupSteps(context: Context): List<SetupStep> = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(SetupStep.Notifications)
            }
            val missing = Lanes.allMissing(context)
            if (missing.isNotEmpty()) add(SetupStep.Nearby(missing))
            if (!Battery.exempt(context)) add(SetupStep.KeepRunning)
        }
    }
}

/** Whether the first-start setup has run (shown once; later fixes live on
 *  the Ways to connect page). */
object Setup {
    private const val PREFS = "fips"
    private const val KEY = "setup_done"

    fun done(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun markDone(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, true).apply()
    }
}
