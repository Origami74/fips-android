package org.fips.node.ble

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.fips.node.lanes.Lane

/**
 * The Bluetooth LE lane: owns the [BleRadio] and hands it to the node.
 *
 * 1. build the radio and its bridge ([BleNative.bridgeNew]), which goes into
 *    the node's radio slot (now, or when the node is built);
 * 2. the node's BLE transport then drives it: listen, advertise, scan.
 *
 * No service of its own: the radio runs while [org.fips.node.service.NodeService]
 * keeps the process in the foreground, and the lane starts and stops with it.
 *
 * It also follows the **Bluetooth adapter**, for the radio's whole life. A
 * radio built against an adapter that is off has no listener, no advert and
 * no scan, so the lane parks when Bluetooth goes away and rebuilds the radio
 * when it comes back. It rebuilds, too, when the scanner goes deaf under an
 * adapter that says it is on, and when the core asks for a fresh radio.
 *
 * Every state change runs on the main thread.
 */
object BleLane : Lane {
    override val key = "ble"
    override val title = "Bluetooth"
    override val hint = "Phones nearby, no network needed. Slow."

    private const val TAG = "FipsBleLane"

    /** How long a settled adapter state stands before it is acted on: it
     *  collapses an off/on/off flurry into one decision, and gives the stack a
     *  moment after STATE_ON, before which an L2CAP listener often won't bind. */
    private const val ADAPTER_SETTLE_MS = 1_500L

    /** How long after a rebuild to confirm the listener actually bound. */
    private const val REBUILD_CHECK_MS = 5_000L

    /** Rebuild attempts per adapter change before the lane is left alone, so
     *  a chipset that will not open a listener cannot loop forever. */
    private const val MAX_REBUILDS = 3

    private val handler = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var radio: BleRadio? = null
    private var bridgeHandle: Long = 0

    /** Between [start] and [stop], whether or not a radio is up. */
    private var running = false

    /** The lane is down because Bluetooth is off. Only a parked lane is
     *  rebuilt on STATE_ON, so a duplicate ON cannot bounce a healthy radio. */
    private var parked = false

    /** An adapter STATE_OFF was broadcast since the last settle: a Bluetooth
     *  process restart goes OFF and ON inside [ADAPTER_SETTLE_MS], and the
     *  radio's scanner, advert and listener died with the old process. */
    private var sawOff = false

    /** Consecutive rebuilds that came up without an L2CAP listener. */
    private var rebuilds = 0

    private var adapterWatch: BroadcastReceiver? = null
    private var visibility: Visibility? = null

    override fun supported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter != null

    /** Nearby devices on 31+ (scan declared neverForLocation). On 29–30 BLE
     *  scanning is gated on location: the permission, and location services
     *  switched on, or scans return nothing. */
    override fun requirements(context: Context): List<org.fips.node.lanes.Requirement> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // One Android prompt ("Nearby devices") grants all three.
            listOf(
                org.fips.node.lanes.Requirement.Permission(
                    "Nearby devices", "To find, be found by and link with phones nearby.",
                    listOf(
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT,
                    ),
                ),
            )
        } else {
            listOf(
                org.fips.node.lanes.Requirement.location(
                    "Android 10 and 11 only let apps scan for Bluetooth with it. FIPS doesn't read your location.",
                ),
                org.fips.node.lanes.Requirement.locationOn(
                    "On Android 10 and 11 Bluetooth scans find nothing while location is off.",
                ),
            )
        }

    override fun start(context: Context) {
        val app = context.applicationContext
        onMain { startLane(app) }
    }

    override fun stop(context: Context) {
        onMain { stopLane() }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    private fun startLane(context: Context) {
        if (running) return
        appContext = context
        running = true
        registerAdapterWatch(context)
        visibility = Visibility(context).also { it.register() }
        buildRadio()
    }

    private fun stopLane() {
        if (!running) return
        handler.removeCallbacks(settleAdapterState)
        handler.removeCallbacks(checkRebuild)
        handler.removeCallbacks(rebuildDeafLane)
        handler.removeCallbacks(rebuildRequested)
        teardown()
        visibility?.unregister()
        visibility = null
        val ctx = appContext
        adapterWatch?.let { w -> ctx?.let { runCatching { it.unregisterReceiver(w) } } }
        adapterWatch = null
        running = false
        parked = false
        sawOff = false
        rebuilds = 0
        Log.i(TAG, "BLE lane stopped")
    }

    /** Build a radio and hand it to the node. */
    private fun buildRadio() {
        if (radio != null) return
        val ctx = appContext ?: return
        val r = BleRadio(ctx)
        // Seeded before native code can start a scan.
        r.setBackgroundMode(visibility?.visible == false)
        r.onScannerDeaf = { handler.post(rebuildDeafLane) }
        r.onRebuildRequested = { handler.post(rebuildRequested) }
        val handle = runCatching { BleNative.bridgeNew(r) }
            .onFailure { Log.e(TAG, "native BLE bridge unavailable", it) }
            .getOrDefault(0L)
        if (handle == 0L) {
            Log.e(TAG, "bridgeNew failed")
            r.shutdown()
            return
        }
        r.bindBridge(handle)
        radio = r
        bridgeHandle = handle
        // A radio built with the adapter off has no listener, advert or scan;
        // STATE_ON then knows there is a lane to recover.
        parked = !adapterOn()
        if (parked) {
            Log.w(TAG, "BLE lane started with Bluetooth off — parked, waiting for the adapter")
        } else {
            Log.i(TAG, "BLE lane started")
        }
    }

    /** Drop the radio and retract it from the node. Shutting the radio down
     *  closes its channels, which the node sees as links lost. */
    private fun teardown() {
        radio?.shutdown()
        radio = null
        if (bridgeHandle != 0L) runCatching { BleNative.release(bridgeHandle) }
        bridgeHandle = 0
    }

    // ---- Bluetooth adapter watch ----

    private fun registerAdapterWatch(context: Context) {
        if (adapterWatch != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                // Settled states only: mid-flight the stack still refuses a
                // listener and hands out a null scanner.
                if (state != BluetoothAdapter.STATE_ON && state != BluetoothAdapter.STATE_OFF) return
                Log.i(TAG, "bluetooth adapter ${if (state == BluetoothAdapter.STATE_ON) "ON" else "OFF"}")
                if (state == BluetoothAdapter.STATE_OFF) sawOff = true
                // Coalesce: one rebuild-or-park against whatever the adapter
                // finally settled on.
                handler.removeCallbacks(settleAdapterState)
                handler.postDelayed(settleAdapterState, ADAPTER_SETTLE_MS)
            }
        }
        adapterWatch = receiver
        // A system broadcast: no export flag needed for it.
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    private val settleAdapterState = Runnable { applyAdapterState() }

    /** The scanner stayed deaf under an adapter that reports ON, even after
     *  the radio restarted it once. Rebuild, but never under a live link: a
     *  rebuild closes every channel and binds a new PSM. */
    private val rebuildDeafLane = Runnable {
        if (!running || parked || !adapterOn()) return@Runnable
        val r = radio
        if (r != null && r.hasLiveLink()) {
            Log.i(TAG, "scanner deaf but a link is live — keeping the lane, restarting the scanner only")
            r.restartScanner()
            return@Runnable
        }
        rebuilds = 0
        rebuildLane("scanner heard nothing for ${BleRadio.DEAF_WINDOWS} windows")
    }

    /** The core asked for a fresh radio: the node was rebuilt under this one. */
    private val rebuildRequested = Runnable {
        if (!running || parked) return@Runnable
        rebuilds = 0
        rebuildLane("the node was rebuilt")
    }

    /**
     * Bring the lane into line with the adapter. Recovery is a full rebuild
     * of the radio, not a re-issued scan: with Bluetooth off the L2CAP
     * listener never opened either, and a rebuild has the core re-apply
     * listen → advertise → scan in that order, so the PSM it advertises is
     * the one `listen()` just bound.
     */
    private fun applyAdapterState() {
        if (!running) return
        if (adapterOn()) {
            val restarted = sawOff
            sawOff = false
            if (!parked && !restarted) return
            rebuilds = 0
            rebuildLane(if (parked) "bluetooth came back" else "bluetooth restarted under a live radio")
        } else {
            sawOff = false
            handler.removeCallbacks(checkRebuild)
            if (parked && radio == null) return
            parked = true
            Log.w(TAG, "bluetooth off — parking the BLE lane")
            teardown()
        }
    }

    /** Rebuild the radio from scratch and check, once, that it came up. */
    private fun rebuildLane(why: String) {
        rebuilds++
        Log.i(TAG, "$why — rebuilding the BLE lane (attempt $rebuilds)")
        teardown()
        // buildRadio re-reads the adapter and sets `parked` itself.
        buildRadio()
        handler.removeCallbacks(checkRebuild)
        handler.postDelayed(checkRebuild, REBUILD_CHECK_MS)
    }

    /** Did the rebuild produce a dialable radio? [BleRadio.listenPsm] is
     *  non-zero only while a real L2CAP server socket is bound. */
    private val checkRebuild = Runnable {
        if (!running) return@Runnable
        val psm = radio?.listenPsm ?: 0
        when {
            !adapterOn() -> Unit // an OFF overtook us; applyAdapterState owns it
            psm != 0 -> {
                Log.i(TAG, "BLE lane recovered: L2CAP listener on PSM $psm")
                rebuilds = 0
            }
            rebuilds >= MAX_REBUILDS ->
                Log.e(TAG, "BLE lane still has no L2CAP listener after $rebuilds rebuilds — waiting for the adapter")
            else -> rebuildLane("no L2CAP listener after rebuild $rebuilds")
        }
    }

    private fun adapterOn(): Boolean =
        (appContext?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true

    /**
     * Whether any of the app's activities is started. While none is (home
     * button, screen off), discovery drops from LOW_LATENCY to a duty-cycled
     * LOW_POWER scan — the dominant background battery cost.
     */
    private class Visibility(context: Context) : Application.ActivityLifecycleCallbacks {
        private val app = context.applicationContext as Application
        private var started = if (inForeground()) 1 else 0

        val visible: Boolean get() = started > 0

        fun register() = app.registerActivityLifecycleCallbacks(this)

        fun unregister() = app.unregisterActivityLifecycleCallbacks(this)

        override fun onActivityStarted(activity: Activity) {
            started++
            if (started == 1) radio?.setBackgroundMode(false)
        }

        override fun onActivityStopped(activity: Activity) {
            if (started == 0) return
            started--
            if (started == 0) radio?.setBackgroundMode(true)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}

        /** An activity is visible now (registered after it started). */
        private fun inForeground(): Boolean {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }
    }
}
