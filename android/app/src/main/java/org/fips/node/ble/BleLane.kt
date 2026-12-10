package org.fips.node.ble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import org.fips.node.core.NativeCore
import org.fips.node.lanes.Lane

/**
 * The Bluetooth LE lane: owns the [BleRadio] and hands it to the node. Myco's
 * `BleService`, without the service: the radio runs while
 * [org.fips.node.service.NodeService] keeps the process in the foreground, and
 * the lane starts and stops with it.
 *
 * 1. create the radio, inject the byte-bridge into the core ([NativeCore.bleBridgeNew]),
 * 2. the node's BLE transport then drives the radio (listen/advertise/scan)
 *    over the bridge.
 *
 * It also owns the **Bluetooth adapter watch**. The radio can only be built
 * against an adapter that is ON, so the lane follows the adapter for the
 * radio's whole life: parking when Bluetooth goes away and rebuilding
 * it when Bluetooth comes back. See [applyAdapterState].
 *
 * Every state change runs on the main thread.
 */
object BleLane : Lane {
    override val key = "ble"
    override val title = "Bluetooth"
    override val hint = "Phones nearby, no network needed. Slow."

    private var appContext: Context? = null
    private var radio: BleRadio? = null
    private var bridgeHandle: Long = 0

    /** True between [start] and [stop], whether or not a radio is up: a
     *  parked lane is running too. */
    private var running = false

    /**
     * The lane is down because **Bluetooth is off**, as opposed to down because
     * nobody asked for it. Only a parked lane is rebuilt on `STATE_ON`, so a
     * duplicate or spurious settle cannot bounce a healthy radio and drop its
     * peers.
     */
    private var parked = false

    /**
     * An adapter `STATE_OFF` was broadcast since the last settle. A Bluetooth
     * process restart (a controller timeout, `hci_timeout_abort`) goes OFF and
     * ON again inside [ADAPTER_SETTLE_MS], so the settle only ever sees ON and
     * the lane never parks — yet the radio's scanner, advertiser and L2CAP
     * listener all belonged to the process that died. Remembering the OFF is
     * what tells that apart from a duplicate ON.
     */
    private var sawOff = false

    /** Consecutive rebuilds that came up without an L2CAP listener. */
    private var rebuilds = 0

    private var adapterWatch: BroadcastReceiver? = null
    private val handler = Handler(Looper.getMainLooper())

    // App-visibility observer: while no activity is visible (home button, screen
    // off), drop BLE discovery from LOW_LATENCY to a duty-cycled LOW_POWER scan —
    // the dominant background battery cost. ProcessLifecycleOwner's onStop fires
    // for both cases; onStart restores full intensity. Established connections
    // are untouched either way.
    private val visibilityObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            radio?.setBackgroundMode(false)
        }

        override fun onStop(owner: LifecycleOwner) {
            radio?.setBackgroundMode(true)
        }
    }

    override fun supported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter != null

    /** What the lane needs, and what is stopping it now (Myco's `RadioWarnings`). */
    override fun requirements(context: Context): List<org.fips.node.lanes.Requirement> = buildList {
        addAll(permissions(context))
        add(
            org.fips.node.lanes.Requirement.Setting(
                "Bluetooth is off", "Nearby peers can't be found while the phone's Bluetooth is off.",
                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
            ) { ctx -> adapterOn(ctx) },
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Some vendors' Bluetooth returns no scan results while location is
            // off, whatever the app declares, and reports no error. Shown only
            // once the scanner has been silent a full minute: on most phones
            // location being off is fine.
            add(
                org.fips.node.lanes.Requirement.Setting(
                    "Location is off",
                    "Others can find this phone, but it can't find them. This phone's Bluetooth scanning needs location on.",
                    Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS),
                ) { ctx ->
                    !BleHealth.scannerConfirmedSilent ||
                        ctx.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled != false
                },
            )
        }
    }

    /** Nearby devices on 31+ (scan declared neverForLocation). On 29–30 BLE
     *  scanning is gated on location: the permission, and location services
     *  switched on, or scans return nothing. */
    private fun permissions(context: Context): List<org.fips.node.lanes.Requirement> =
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
        // Every path to a peer is kept, so one on Wi-Fi Aware is dialled over
        // BLE as well: that standby carries it the moment Wi-Fi goes away.
        BleRadio.multipathCore = true
        // Registered here, exactly once per start, and for the whole
        // of it: the watch has to outlive the radio, because the case it exists
        // for is precisely the one where there is no working radio to hang it
        // off. Unregistered in [stopLane].
        registerAdapterWatch(context)
        BleRadio.onScannerDeaf = { handler.post(rebuildDeafLane) }
        BleRadio.onRebuildRequested = { handler.post(rebuildRequested) }
        startBle()
    }

    private fun stopLane() {
        if (!running) return
        handler.removeCallbacks(settleAdapterState)
        handler.removeCallbacks(checkRebuild)
        handler.removeCallbacks(rebuildDeafLane)
        handler.removeCallbacks(rebuildRequested)
        BleRadio.onScannerDeaf = null
        BleRadio.onRebuildRequested = null
        adapterWatch?.let { w -> runCatching { appContext?.unregisterReceiver(w) } }
        adapterWatch = null
        teardown()
        running = false
        parked = false
        sawOff = false
        rebuilds = 0
        Log.i(TAG, "BLE lane stopped")
    }

    private fun startBle() {
        if (radio != null) return
        val ctx = appContext ?: return
        val r = BleRadio(ctx)
        // CREATED does not replay onStop when the observer is registered. Seed
        // every new radio before native code can start scanning, including an
        // adapter rebuild while no activity is visible.
        r.setBackgroundMode(!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        val handle = runCatching { NativeCore.bleBridgeNew(r) }
            .onFailure { Log.e(TAG, "native BLE bridge unavailable", it) }
            .getOrDefault(0L)
        if (handle == 0L) {
            Log.e(TAG, "bleBridgeNew failed")
            r.shutdown()
            return
        }
        r.bindBridge(handle)
        radio = r
        bridgeHandle = handle

        // Inject-then-start: the node's BLE transport picks up the bridge and
        // begins driving the radio (listen → advertise → scan). A running node
        // is never bounced to adopt this radio: the core resolves the injected
        // bridge per operation, so the fresh one above is picked up in place.
        //
        // Follow subsequent visibility changes; the initial mode was set before
        // exposing the radio to the bridge above.
        ProcessLifecycleOwner.get().lifecycle.addObserver(visibilityObserver)
        // A radio built against an adapter that is off has no listener, no
        // advert and no scan — the core's `listen` returns 0 and both
        // `bluetoothLeScanner` and `bluetoothLeAdvertiser` are null. Record
        // that so `STATE_ON` knows there is a lane to recover, which is the
        // cold-start half of the bug: with Bluetooth already off at launch,
        // nothing later asked the radio to try again.
        parked = !adapterOn()
        if (parked) {
            Log.w(TAG, "BLE lane started with Bluetooth off — parked, waiting for the adapter")
        } else {
            Log.i(TAG, "BLE lane started")
        }
    }

    /** Drop the radio and retract it from the core. The node stays as it is:
     *  shutting the radio down closes its channels, which the core observes as
     *  channel closures. */
    private fun teardown() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(visibilityObserver)
        radio?.shutdown()
        radio = null
        // Retract the dead radio from the core's slot. Without this the core kept
        // holding it, and the next node rebuild (a mesh toggle) installed the
        // shut-down radio into the fresh slot — so `listen` and `start_advertising`
        // ran against closed sockets until `bleBridgeNew` replaced it a second
        // later. An empty slot parks the backend instead, which is correct. The
        // handle goes with it: the radio's I/O threads may still use it as they
        // wind down, and then find no bridge behind it.
        if (bridgeHandle != 0L) runCatching { NativeCore.bleBridgeClear(bridgeHandle) }
        bridgeHandle = 0
    }

    // ---- Bluetooth adapter watch ----

    /**
     * Follow `BluetoothAdapter.ACTION_STATE_CHANGED` for the life of the
     * lane.
     *
     * Without this, turning Bluetooth off and on again left the process
     * permanently deaf: scanning is only ever started by the core's
     * `RadioIntent` when a radio is installed, and nothing re-installed one.
     * The adapter is the only thing that knows it came back.
     */
    private fun registerAdapterWatch(context: Context) {
        if (adapterWatch != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                // STATE_TURNING_ON / STATE_TURNING_OFF broadcast too, and acting
                // on them is worse than useless: mid-flight the stack still
                // rejects `listenUsingInsecureL2capChannel` and still hands out
                // a null scanner, so a rebuild there fails and leaves the lane
                // looking rebuilt. Settled states only.
                if (state != BluetoothAdapter.STATE_ON && state != BluetoothAdapter.STATE_OFF) return
                Log.i(TAG, "bluetooth adapter ${if (state == BluetoothAdapter.STATE_ON) "ON" else "OFF"}")
                if (state == BluetoothAdapter.STATE_OFF) sawOff = true
                // Coalesce. Each settled state cancels the pending apply and
                // re-arms it, so an off/on/off flurry converges on **one**
                // rebuild-or-park decided against whatever the adapter finally
                // settled on — never a stack of bounces racing each other for
                // the core's radio slot. The same delay doubles as the stack's
                // grace period after STATE_ON, before which an L2CAP listener
                // often will not bind.
                handler.removeCallbacks(settleAdapterState)
                handler.postDelayed(settleAdapterState, ADAPTER_SETTLE_MS)
            }
        }
        adapterWatch = receiver
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    private val settleAdapterState = Runnable { applyAdapterState() }

    /**
     * The radio's scanner has gone deaf under an adapter that reports ON (see
     * [BleRadio.onScannerDeaf]): rebuild the lane once, as for a Bluetooth
     * restart. Only once per deaf spell — the radio asks again only after a
     * real advert has been heard — so a place where there is truly nothing
     * to hear, or a scan blocked by location being off, costs one rebuild,
     * not a rebuild every few minutes.
     */
    private val rebuildDeafLane = Runnable {
        if (!running || parked || !adapterOn()) return@Runnable
        rebuilds = 0
        rebuildLane("scanner heard nothing for ${BleRadio.DEAF_WINDOWS} windows")
    }

    /** The core asked for a fresh radio: the node was rebuilt under this one
     *  (see [BleRadio.requestRebuild]). */
    private val rebuildRequested = Runnable {
        if (!running || parked) return@Runnable
        rebuilds = 0
        rebuildLane("the node was rebuilt")
    }

    /**
     * Bring the lane into line with the adapter.
     *
     * Reads the adapter directly rather than the broadcast's `EXTRA_STATE`:
     * after coalescing, the only state that matters is the one it settled on.
     *
     * Recovery is a **full rebuild of the radio**, not a re-issued scan. When
     * Bluetooth was off, the L2CAP listener never opened either, so the radio
     * has no PSM — re-issuing only the scan would leave a node that hears
     * everyone and can be dialled by no one, advertising a PSM nothing listens
     * on (the failure fixed in 86ce34d). A rebuild goes through the same path
     * the mesh toggle uses: `bleBridgeClear` empties the core's radio slot,
     * `bleBridgeNew` installs a fresh one, and the core's `RadioIntent` then
     * re-applies listen → advertise → scan against it *in that order* — so the
     * PSM it advertises is by construction the one `listen()` just bound.
     */
    private fun applyAdapterState() {
        if (!running) return
        if (adapterOn()) {
            val restarted = sawOff
            sawOff = false
            if (!parked && !restarted) {
                Log.i(TAG, "bluetooth on and the lane was never parked — nothing to recover")
                return
            }
            rebuilds = 0
            rebuildLane(if (parked) "bluetooth came back" else "bluetooth restarted under a live radio")
        } else {
            sawOff = false
            handler.removeCallbacks(checkRebuild)
            if (parked && radio == null) return // already parked; nothing to do
            parked = true
            Log.w(TAG, "bluetooth off — parking the BLE lane")
            // Tears the radio down, which pushes scanning=false and
            // advertising=false into the core's atomics.
            teardown()
        }
    }

    /** Rebuild the radio from scratch and check, once, that it actually came up. */
    private fun rebuildLane(why: String) {
        rebuilds++
        Log.i(TAG, "$why — rebuilding the BLE lane (attempt $rebuilds)")
        if (radio != null) teardown()
        // startBle re-reads the adapter and sets `parked`
        // itself, so a rebuild that races Bluetooth going away again lands back
        // in the parked state rather than claiming success.
        startBle()
        handler.removeCallbacks(checkRebuild)
        handler.postDelayed(checkRebuild, REBUILD_CHECK_MS)
    }

    /**
     * Did the rebuild produce a dialable radio?
     *
     * A rebuild issued a moment too early gets a scanner but no listener — the
     * adapter is ON while the stack is still settling — and that is exactly the
     * half-recovered state this whole change exists to avoid, so it is checked
     * rather than assumed. [BleRadio.listenPsm] is non-zero only while a real
     * L2CAP server socket is bound.
     */
    private val checkRebuild = Runnable {
        if (!running) return@Runnable
        val psm = radio?.listenPsm ?: 0
        when {
            !adapterOn() -> Unit // an OFF overtook us; applyAdapterState owns it
            psm != 0 -> {
                Log.i(TAG, "BLE lane recovered: L2CAP listener bound to PSM $psm (advertised by the core)")
                rebuilds = 0
            }
            rebuilds >= MAX_REBUILDS ->
                Log.e(TAG, "BLE lane still has no L2CAP listener after $rebuilds rebuilds — giving up until the adapter changes again")
            else -> rebuildLane("no L2CAP listener after rebuild $rebuilds")
        }
    }

    private fun adapterOn(): Boolean = appContext?.let { adapterOn(it) } == true

    private fun adapterOn(context: Context): Boolean =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true

    private const val TAG = "FipsBleLane"

    /** How long a settled adapter state is left to stand before it is acted
     *  on. Two jobs at once: it collapses an off/on/off flurry into one
     *  decision, and it gives the Bluetooth stack a moment after `STATE_ON`
     *  — the adapter reports enabled before an L2CAP listener will reliably
     *  bind. [checkRebuild] covers the case where it is still too soon. */
    private const val ADAPTER_SETTLE_MS = 1_500L

    /** How long after a rebuild to confirm the listener actually bound. */
    private const val REBUILD_CHECK_MS = 5_000L

    /** Rebuild attempts per adapter change before the lane is left alone.
     *  Bounded so a chipset that will not open a listener at all cannot
     *  turn recovery into an endless radio-churn loop. */
    private const val MAX_REBUILDS = 3
}
