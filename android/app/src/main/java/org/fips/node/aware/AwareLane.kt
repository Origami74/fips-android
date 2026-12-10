package org.fips.node.aware

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.fips.node.FipsNative
import org.fips.node.NodeStatus
import org.fips.node.lanes.Lane

/**
 * The Wi-Fi Aware lane: phones nearby over direct Wi-Fi, no router. Runs
 * while the node does, inside NodeService's foreground; no service of its
 * own. See [AwareRadio]. From Myco's `AwareService`.
 */
object AwareLane : Lane {
    override val key = "aware"
    override val title = "Wi-Fi Aware"
    override val hint = "Phones nearby over direct Wi-Fi. Fast, no router needed."

    private const val TAG = "FipsAware"
    private val main = Handler(Looper.getMainLooper())
    private var radio: AwareRadio? = null
    private var pending: Runnable? = null

    /** The hardware, and the API the lane relies on (peer IPv6 from
     *  `WifiAwareNetworkInfo` is API 29, this app's minSdk). */
    override fun supported(context: Context) =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)

    /** What the lane needs, and what is stopping it now (Myco's `RadioWarnings`). */
    override fun requirements(context: Context): List<org.fips.node.lanes.Requirement> = permissions() + listOf(
        org.fips.node.lanes.Requirement.Setting(
            "Wi-Fi is off", "Wi-Fi Aware needs the phone's Wi-Fi on. It doesn't need to join a network.",
            Intent(Settings.Panel.ACTION_WIFI),
        ) { ctx -> ctx.getSystemService(WifiManager::class.java)?.isWifiEnabled != false },
        org.fips.node.lanes.Requirement.Setting(
            "Wi-Fi Aware was refused",
            "Android refused it for lack of the nearby devices permission. Grant it in settings, then turn this off and on.",
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            "Open",
        ) { !AwareHealth.permissionDenied },
    )

    /** NEARBY_WIFI_DEVICES on 33+ (declared neverForLocation). On 29–32
     *  location: the permission, and location services on, without which
     *  Wi-Fi Aware is unavailable. */
    private fun permissions(): List<org.fips.node.lanes.Requirement> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(
                org.fips.node.lanes.Requirement.Permission(
                    "Nearby Wi-Fi devices", "To find and link with phones nearby.",
                    listOf(Manifest.permission.NEARBY_WIFI_DEVICES),
                ),
            )
        } else {
            listOf(
                org.fips.node.lanes.Requirement.location(
                    "Android 12 and older only allow Wi-Fi Aware with it. FIPS doesn't read your location.",
                ),
                org.fips.node.lanes.Requirement.locationOn(
                    "Android 12 and older turn Wi-Fi Aware off while location is off.",
                ),
            )
        }

    override fun start(context: Context) {
        val app = context.applicationContext
        main.post { startOnMain(app, attempt = 0) }
    }

    override fun stop(context: Context) {
        main.post {
            pending?.let { main.removeCallbacks(it) }
            pending = null
            radio?.shutdown()
            radio = null
        }
    }

    /** The node's npub may lag its start by a moment: try a few times. */
    private fun startOnMain(app: Context, attempt: Int) {
        pending = null
        if (radio != null) return
        AwareHealth.permissionDenied = false // fresh start clears the stale flag
        val status = runCatching { NodeStatus.parse(FipsNative.status()) }.getOrNull()
        val npub = status?.npub
        if (npub == null) {
            if (attempt >= NPUB_ATTEMPTS) {
                Log.w(TAG, "no node identity; Wi-Fi Aware not started")
                return
            }
            val retry = Runnable { startOnMain(app, attempt + 1) }
            pending = retry
            main.postDelayed(retry, NPUB_RETRY_MS)
            return
        }
        // Base port and pool size both come from the core, which is what
        // actually bound the sockets — the radio gives each peer a slot within
        // that range and pins slot i's socket to peer i's data path.
        val port = status.awarePort
        val slots = status.awareSlots
        // The radio attaches now if Aware is available, or waits for it to
        // become available (e.g. once the user turns Wi-Fi on) — it does not
        // bail, so the lane stays armed. The UI pops the Wi-Fi panel when needed.
        val r = AwareRadio(app, npub, port, slots)
        r.start()
        radio = r
        Log.i(TAG, "Wi-Fi Aware lane started (ports $port..${port + slots - 1}, available=${r.isAvailable()})")
    }

    private const val NPUB_ATTEMPTS = 10
    private const val NPUB_RETRY_MS = 1_000L
}
