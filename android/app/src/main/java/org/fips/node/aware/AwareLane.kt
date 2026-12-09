package org.fips.node.aware

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.fips.node.FipsNative
import org.fips.node.NodeStatus
import org.fips.node.lanes.Lane

/**
 * The Wi-Fi Aware lane: phones nearby over direct Wi-Fi, no router. Runs
 * while the node does, inside NodeService's foreground; no service of its
 * own. See [AwareRadio].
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

    /** NEARBY_WIFI_DEVICES on 33+ (declared neverForLocation). On 29–32
     *  location: the permission, and location services on, without which
     *  Wi-Fi Aware is unavailable. */
    override fun requirements(context: Context): List<org.fips.node.lanes.Requirement> =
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
        val npub = runCatching { NodeStatus.parse(FipsNative.status()).npub }.getOrNull()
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
        radio = AwareRadio(app, npub).also { it.start() }
        Log.i(TAG, "Wi-Fi Aware lane started")
    }

    private const val NPUB_ATTEMPTS = 10
    private const val NPUB_RETRY_MS = 1_000L
}
