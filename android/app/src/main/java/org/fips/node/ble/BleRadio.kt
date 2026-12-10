package org.fips.node.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Android BLE radio. Kotlin owns the radio; the native core (fips's
 * Android BLE backend) drives it through the byte bridge:
 *
 * - The core calls the control methods here (listen/connect/advertise/scan/
 *   close) over JNI — see `rust/src/ble.rs`.
 * - This class pushes inbound bytes and events to the core and pulls outbound
 *   bytes through [BleNative].
 *
 * L2CAP CoC over Android's [BluetoothSocket] is a byte **stream** with no
 * relation to FIPS packet boundaries. This radio is a transparent byte pipe:
 * it forwards the exact socket bytes to and from the core, in order and
 * losslessly. The core recovers packet boundaries itself from the 4-byte FMP
 * length-prefixed header.
 *
 * The contract: the ordered concatenation of every chunk passed to
 * `channelDeliverRecv` must exactly equal the byte stream the peer sent.
 * Chunking is free; losslessness and order are mandatory.
 *
 * Ported from Myco's `BleRadio`, without its Myco layers (the nearby secret,
 * advertised names, the Wi-Fi Aware dial gate, the UI health flags).
 */
@SuppressLint("MissingPermission")
class BleRadio(context: Context) {
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val appContext = context.applicationContext
    @Volatile private var bridgeHandle: Long = 0
    private val io = Executors.newCachedThreadPool()
    private val channels = ConcurrentHashMap<Long, BluetoothSocket>()

    // Dials parked inside BluetoothSocket.connect(), by device MAC. Android's
    // connect blocks well past the core's probe timeout, so without this the
    // core's re-dials stack up: several sockets per device, each holding an LE
    // connect slot, none of them closed. See [connect].
    private val dialing = ConcurrentHashMap<String, BluetoothSocket>()

    // A parallel GATT per channel, used only to request a low connection
    // interval (L2CAP CoC exposes no priority API). Bumps throughput ~2-4x.
    private val gatts = ConcurrentHashMap<Long, GattPrio>()

    /**
     * Per-channel GATT + connection-priority state. HIGH priority pins the LE
     * connection interval at ~11-15ms, which is great for throughput but costs
     * real battery if held for the life of the link — so it is granted on
     * connect (the noise handshake is many small round-trips) and on bulk
     * traffic, then demoted to BALANCED after [IDLE_DEMOTE_MS] without a
     * bulk-sized packet.
     */
    private class GattPrio {
        @Volatile var gatt: BluetoothGatt? = null
        @Volatile var connected = false
        @Volatile var high = false
        @Volatile var lastBulkMs = 0L
        @Volatile var demotePending = false
    }

    @Volatile
    private var stopped = false

    private var serverSocket: BluetoothServerSocket? = null

    /**
     * The PSM this radio's L2CAP listener is bound to, or 0 if it has none.
     * Written only by [listen] and cleared by [shutdown], so it never names a
     * socket that is gone. Read by [BleLane] to tell a recovered lane from one
     * that came back scanning but undialable.
     */
    @Volatile
    var listenPsm: Int = 0
        private set

    // Said once per radio: with the adapter off, the scanner and advertiser
    // are null and the L2CAP listener throws — three ways of saying one thing.
    private val adapterOffLogged = AtomicBoolean(false)
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null

    // When the OS refuses the advert because every advertising slot is taken
    // (TOO_MANY_ADVERTISERS, typically Play Services' Nearby Share/Fast Pair),
    // keep retrying on a backoff until a slot frees.
    private val retryExec = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var advertisePsm = 0
    private var advertiseRetries = 0

    // A failed scan (Android throttles ~5 startScan/30s →
    // SCAN_FAILED_SCANNING_TOO_FREQUENTLY) is re-armed, not abandoned.
    private var scanRetries = 0

    // Scan-report accounting, summarised on a timer instead of logged per
    // result. The timer fires whether or not anything was seen: a scanner
    // producing nothing is as much of a symptom as adverts with no PSM.
    private val scanWithPsm = AtomicInteger()
    private val scanWithoutPsm = AtomicInteger()
    private val scanPsmAddrs = ConcurrentHashMap.newKeySet<String>()
    private val scanNoPsmAddrs = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var scanSummaryTask: ScheduledFuture<*>? = null

    /** Empty scan windows vs. a live link; see [DeafWatch]. Touched only
     *  from the summary task and [restartScanner]. */
    private val deafWatch = DeafWatch(DEAF_WINDOWS)

    /** Last time any channel read returned data (elapsedRealtime). A live
     *  link counts as hearing even when the peer sends no adverts. */
    @Volatile private var lastRxMs = 0L

    /** Re-arms a foreground scan every [SCAN_REFRESH_MINS]: Android quietly
     *  downgrades a scan left running past 30 min. */
    @Volatile private var scanRefreshTask: ScheduledFuture<*>? = null

    // While the app is not visible, discovery drops from LOW_LATENCY to
    // LOW_POWER with batched delivery. Established connections are unaffected.
    @Volatile
    private var backgroundMode = false

    /** The [BluetoothDevice] each address last came back as from a scan, so a
     *  dial keeps the address type (random, for phones) the scanner saw.
     *  Pruned by [pruneScannedDevices]. */
    private val scannedDevices = ConcurrentHashMap<String, ScannedDevice>()

    private class ScannedDevice(val device: BluetoothDevice, @Volatile var seenMs: Long)

    /** Called (on the retry thread) when this radio's scanner has been deaf
     *  for [DEAF_WINDOWS] windows AGAIN after a scanner-only restart, with no
     *  live link. [BleLane] rebuilds the lane. The first deaf spell restarts
     *  just the scanner, which keeps the listener and its PSM. */
    @Volatile
    var onScannerDeaf: (() -> Unit)? = null

    /** Called (on a node thread) when the core asks for a fresh radio. */
    @Volatile
    var onRebuildRequested: (() -> Unit)? = null

    private fun pruneScannedDevices(now: Long) {
        if (scannedDevices.size < MAX_SCANNED_DEVICES) return
        scannedDevices.entries.removeIf { now - it.value.seenMs > SCANNED_DEVICE_TTL_MS }
        if (scannedDevices.size >= MAX_SCANNED_DEVICES) {
            scannedDevices.entries.minByOrNull { it.value.seenMs }?.let { scannedDevices.remove(it.key) }
        }
    }

    /** The device to dial for [mac]: as the scanner returned it, else typed
     *  RANDOM where the API allows (phones advertise from a resolvable private
     *  address), else the legacy PUBLIC-typed lookup. */
    @SuppressLint("NewApi")
    private fun deviceFor(mac: String): BluetoothDevice? {
        scannedDevices[mac]?.let { return it.device }
        val a = adapter ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            a.getRemoteLeDevice(mac, BluetoothDevice.ADDRESS_TYPE_RANDOM)
        } else {
            a.getRemoteDevice(mac)
        }
    }

    /** Flip fore/background discovery intensity; restarts the scan if live. */
    fun setBackgroundMode(bg: Boolean) {
        if (backgroundMode == bg) return
        backgroundMode = bg
        Log.i(TAG, "background mode: $bg")
        if (scanCallback != null) startScanning()
    }

    fun bindBridge(handle: Long) {
        bridgeHandle = handle
    }

    // ---- control methods, invoked by the core over JNI ----

    /** The core wants a fresh radio (this one served a node that drained). */
    fun requestRebuild() {
        if (!stopped) onRebuildRequested?.invoke()
    }

    /** Open an insecure L2CAP listener; return the OS-assigned PSM (0 on failure). */
    fun listen(): Int {
        if (stopped) return 0
        val a = adapter ?: run {
            Log.e(TAG, "listen: no Bluetooth adapter on this device")
            return 0
        }
        if (!a.isEnabled) {
            reportAdapterOff("listen")
            return 0
        }
        return try {
            val ss = a.listenUsingInsecureL2capChannel()
            serverSocket = ss
            val psm = ss.psm
            listenPsm = psm
            io.execute { acceptLoop(ss) }
            Log.i(TAG, "L2CAP listening on PSM $psm")
            psm
        } catch (e: Exception) {
            Log.e(TAG, "listen failed", e)
            0
        }
    }

    /** Say, once per radio, that Bluetooth itself is off. Recovery is
     *  [BleLane]'s job (it watches the adapter); this only makes it audible. */
    private fun reportAdapterOff(op: String) {
        if (adapterOffLogged.compareAndSet(false, true)) {
            Log.w(
                TAG,
                "$op: Bluetooth is off — no listener, no advert and no scan; " +
                    "the lane rebuilds when the adapter comes back",
            )
        }
    }

    /**
     * Dial a peer; deliver the result (and, on success, start the channel).
     *
     * Every exit closes the socket unless the core adopted it: a
     * [BluetoothSocket] whose `connect()` threw is not self-closing, and an
     * abandoned one keeps its slot in the BT stack's LE connect table. The
     * dial is also bounded twice over: one in-flight dial per device
     * ([dialing]) and [DIAL_WATCHDOG_MS] as a backstop. The core is answered
     * on every exit.
     */
    fun connect(connectId: Long, addr: String, psm: Int) {
        if (stopped) {
            failDial(connectId, addr)
            return
        }
        val submitted = runCatching { io.execute { dial(connectId, addr, psm) } }
        if (submitted.isFailure) failDial(connectId, addr)
    }

    /** Tell the core a dial did not produce a channel. Safe at any point: a
     *  released handle is ignored by the core. */
    private fun failDial(connectId: Long, addr: String) {
        runCatching { BleNative.deliverConnectResult(bridgeHandle, connectId, false, addr, 0, 0) }
    }

    /** The dial itself, on an [io] thread. See [connect] for why it is bounded. */
    private fun dial(connectId: Long, addr: String, psm: Int) {
        val mac = addr.substringAfter('/', addr)
        var sock: BluetoothSocket? = null
        var adopted = false
        var watchdog: ScheduledFuture<*>? = null
        try {
            val device = deviceFor(mac) ?: throw IOException("no adapter / bad addr $addr")
            val s = device.createInsecureL2capChannel(psm)
            sock = s
            // Supersede any dial to this device still parked in connect().
            dialing.put(mac, s)?.let { closeQuietly(it) }
            // Registered before checking `stopped`, in this order: [shutdown]
            // sets `stopped` and then drains [dialing], so either the drain
            // sees this socket or this sees `stopped`.
            if (stopped) throw IOException("radio stopped")
            watchdog = armDialWatchdog(mac, s)
            s.connect()
            val chId = BleNative.deliverConnectResult(
                bridgeHandle, connectId, true, addr, sendMtu(s), recvMtu(s),
            )
            // Adopted before the channel starts: from here the socket belongs
            // to [channels].
            if (chId > 0) {
                adopted = true
                startChannel(chId, s)
            }
        } catch (e: Exception) {
            Log.w(TAG, "connect $addr psm $psm failed: ${e.message}")
            if (!adopted) failDial(connectId, addr)
        } finally {
            watchdog?.cancel(false)
            // Only clear the entry if it is still ours.
            sock?.let { dialing.remove(mac, it) }
            if (!adopted) sock?.let { closeQuietly(it) }
        }
    }

    /** Close a dial still unresolved after [DIAL_WATCHDOG_MS]. */
    private fun armDialWatchdog(mac: String, sock: BluetoothSocket): ScheduledFuture<*>? =
        runCatching {
            retryExec.schedule({
                if (dialing.remove(mac, sock)) {
                    Log.w(TAG, "dial $mac still unresolved after ${DIAL_WATCHDOG_MS}ms — closing")
                    closeQuietly(sock)
                }
            }, DIAL_WATCHDOG_MS, TimeUnit.MILLISECONDS)
        }.getOrNull()

    fun startAdvertising(psm: Int) {
        if (stopped) return
        advertisePsm = psm
        // Never orphan a prior advertiser set on a re-advertise.
        stopAdvertising()
        val adv = adapter?.bluetoothLeAdvertiser ?: run {
            reportAdapterOff("startAdvertising")
            return
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // The PSM rides in the PRIMARY advert (received passively every
        // interval), not the scan response, which needs an active-scan
        // round-trip that drops asymmetrically across chipsets. To fit one
        // 31-byte legacy PDU the 2-byte PSM service data is keyed on a 16-bit
        // UUID beside the full 128-bit FIPS service UUID (the scan filter):
        // flags 3 + UUID list 18 + service data 6 = 27 bytes. fips nodes on
        // Linux/macOS read the PSM from the same entry.
        val psmLe = byteArrayOf((psm and 0xFF).toByte(), ((psm shr 8) and 0xFF).toByte())
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(FIPS_PARCEL_UUID)
            .addServiceData(PSM_SD_PARCEL_UUID, psmLe)
            .build()
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                advertiseRetries = 0
                Log.i(TAG, "advertising PSM $psm")
            }

            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "advertise failed: $errorCode (1=DATA_TOO_LARGE, 2=TOO_MANY_ADVERTISERS)")
                if (errorCode == ADVERTISE_FAILED_TOO_MANY_ADVERTISERS) scheduleAdvertiseRetry()
            }
        }
        advertiseCallback = cb
        try {
            adv.startAdvertising(settings, advData, cb)
        } catch (e: Exception) {
            Log.e(TAG, "startAdvertising failed", e)
            scheduleAdvertiseRetry()
        }
    }

    /** Re-attempt advertising on a backoff (5→10→20→40s, capped 60s) until a
     *  slot frees up. Cleared on the next success. */
    private fun scheduleAdvertiseRetry() {
        if (stopped) return
        val delay = minOf(60L, 5L shl minOf(advertiseRetries, 3))
        advertiseRetries++
        Log.i(TAG, "advertise retry in ${delay}s")
        runCatching {
            retryExec.schedule({ if (!stopped) startAdvertising(advertisePsm) }, delay, TimeUnit.SECONDS)
        }
    }

    fun stopAdvertising() {
        advertiseCallback?.let { runCatching { advertiser?.stopAdvertising(it) } }
        advertiseCallback = null
    }

    fun startScanning() {
        if (stopped) return
        stopScanning()
        val sc = adapter?.bluetoothLeScanner ?: run {
            reportAdapterOff("startScanning")
            return
        }
        scanner = sc
        val filters = listOf(ScanFilter.Builder().setServiceUuid(FIPS_PARCEL_UUID).build())
        val settings = ScanSettings.Builder()
            .apply {
                if (backgroundMode) {
                    setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    // Batch in the controller so the host CPU sleeps between
                    // batches — only when the chipset can offload it.
                    if (adapter?.isOffloadedScanBatchingSupported == true) setReportDelay(BACKGROUND_BATCH_MS)
                } else {
                    setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                }
            }
            .build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(result)
            }

            override fun onBatchScanResults(results: List<ScanResult>) {
                val delivery = ScanBatchDelivery { addr, psm, rssi ->
                    BleNative.deliverScan(bridgeHandle, addr, psm, rssi)
                }
                try {
                    results.forEach { handleScanResult(it, delivery) }
                } finally {
                    delivery.flush()
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "scan failed: $errorCode (2=APP_REGISTRATION_FAILED, 6=TOO_FREQUENT)")
                scheduleScanRetry(errorCode)
            }
        }
        scanCallback = cb
        try {
            sc.startScan(filters, settings, cb)
            Log.i(TAG, "scanning for FIPS peers (${if (backgroundMode) "low-power" else "low-latency"})")
            scanSummaryTask = runCatching {
                retryExec.scheduleWithFixedDelay(
                    { if (!stopped) runCatching { logScanSummary() } },
                    SCAN_SUMMARY_SECS,
                    SCAN_SUMMARY_SECS,
                    TimeUnit.SECONDS,
                )
            }.getOrNull()
            if (!backgroundMode) {
                scanRefreshTask = runCatching {
                    retryExec.schedule(
                        { if (!stopped && scanCallback != null && !backgroundMode) startScanning() },
                        SCAN_REFRESH_MINS,
                        TimeUnit.MINUTES,
                    )
                }.getOrNull()
            }
        } catch (e: Exception) {
            Log.e(TAG, "startScanning failed", e)
            scheduleScanRetry(-1)
        }
    }

    private fun handleScanResult(result: ScanResult, delivery: ScanBatchDelivery? = null) {
        scanRetries = 0 // a result proves scanning is live
        val addr = "$ADAPTER/${result.device.address}"
        SystemClock.elapsedRealtime().let { now ->
            if (scannedDevices.put(result.device.address, ScannedDevice(result.device, now)) == null) {
                pruneScannedDevices(now)
            }
        }
        // PSM under the compact 16-bit UUID; fall back to the legacy
        // 128-bit-keyed service data.
        val sd = result.scanRecord?.getServiceData(PSM_SD_PARCEL_UUID)
            ?: result.scanRecord?.getServiceData(FIPS_PARCEL_UUID)
        val psm = if (sd != null && sd.size >= 2) {
            (sd[0].toInt() and 0xFF) or ((sd[1].toInt() and 0xFF) shl 8)
        } else {
            0
        }
        // Only report a peer once its real PSM is known: a psm=0 report makes
        // the core fall back to the default PSM and dial the wrong port.
        if (psm > 0) {
            scanWithPsm.incrementAndGet()
            scanPsmAddrs.add(addr)
            if (delivery == null) {
                BleNative.deliverScan(bridgeHandle, addr, psm, result.rssi)
            } else {
                delivery.offer(addr, psm, result.rssi)
            }
        } else {
            scanWithoutPsm.incrementAndGet()
            scanNoPsmAddrs.add(addr)
        }
    }

    /** Summarise the last window of scan reports; scheduled from [startScanning]. */
    private fun logScanSummary() {
        val withPsm = scanWithPsm.getAndSet(0)
        val withoutPsm = scanWithoutPsm.getAndSet(0)
        val silent = scanNoPsmAddrs.minus(scanPsmAddrs)
        scanPsmAddrs.clear()
        scanNoPsmAddrs.clear()
        val adverts = withPsm + withoutPsm
        val live = adverts == 0 && hasLiveLink()
        val empty = deafWatch.emptyWindows + 1
        when (deafWatch.onWindow(adverts, live)) {
            DeafWatch.Verdict.HEARD -> Unit
            DeafWatch.Verdict.LINKED -> {
                // A linked peer (a locked iPhone, or any iPhone once connected)
                // stops advertising. The link proves the radio works.
                Log.i(TAG, "scan summary: 0 adverts in ${SCAN_SUMMARY_SECS}s, link live (${channels.size} ch) — not deaf")
                return
            }
            DeafWatch.Verdict.QUIET -> {
                // A radio that advertises and listens but scans nothing is
                // inbound-only: it never learns a peer's PSM, so never dials.
                Log.w(TAG, "scan summary: 0 adverts in ${SCAN_SUMMARY_SECS}s (window $empty)")
                return
            }
            DeafWatch.Verdict.RESTART_SCANNER -> {
                Log.w(TAG, "scanner deaf for $empty windows, no live link — restarting the scanner only (listener stays on PSM $listenPsm)")
                restartScanner()
                return
            }
            DeafWatch.Verdict.REBUILD_LANE -> {
                Log.w(TAG, "scanner still deaf for $empty windows after a scanner restart — asking for a lane rebuild")
                onScannerDeaf?.invoke()
                return
            }
        }
        val tail = if (silent.isEmpty()) "" else ", no PSM from ${silent.size}: ${silent.joinToString(" ")}"
        Log.i(
            TAG,
            "scan summary: ${withPsm + withoutPsm} adverts in ${SCAN_SUMMARY_SECS}s " +
                "($withPsm with psm, $withoutPsm without$tail)",
        )
    }

    /** Re-arm scanning after a failure. The throttle case gets a 30s floor;
     *  others the advertiser's backoff. Reset once a result comes in. */
    private fun scheduleScanRetry(errorCode: Int) {
        if (stopped) return
        val backoff = minOf(60L, 5L shl minOf(scanRetries, 3))
        val delay = if (errorCode == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY) maxOf(30L, backoff) else backoff
        scanRetries++
        Log.i(TAG, "scan retry in ${delay}s (error $errorCode)")
        runCatching {
            retryExec.schedule({ if (!stopped) startScanning() }, delay, TimeUnit.SECONDS)
        }
    }

    fun stopScanning() {
        scanCallback?.let { runCatching { scanner?.stopScan(it) } }
        scanCallback = null
        scanSummaryTask?.cancel(false)
        scanSummaryTask = null
        scanRefreshTask?.cancel(false)
        scanRefreshTask = null
    }

    /** Any live link: an open channel, or a channel read in the last
     *  summary window. */
    fun hasLiveLink(): Boolean = DeafWatch.linkLive(
        openChannels = channels.size,
        lastRxMs = lastRxMs,
        nowMs = SystemClock.elapsedRealtime(),
        windowMs = SCAN_SUMMARY_SECS * 1000,
    )

    /** Stop and re-start only the scan. The L2CAP listener, its PSM, the
     *  advert and every open channel stay as they are. */
    fun restartScanner() {
        if (stopped) return
        deafWatch.scannerRestarted()
        stopScanning()
        startScanning()
    }

    fun closeChannel(chId: Long) {
        channels.remove(chId)?.let { closeQuietly(it) }
        dropGatt(chId)
    }

    /** Tear everything down. */
    fun shutdown() {
        stopped = true
        stopScanning()
        stopAdvertising()
        runCatching { serverSocket?.close() }
        serverSocket = null
        listenPsm = 0
        // shutdownNow cannot interrupt a thread blocked in the BT stack;
        // closing the socket is what releases it.
        dialing.values.toList().forEach { closeQuietly(it) }
        dialing.clear()
        scannedDevices.clear()
        channels.keys.toList().forEach { closeChannel(it) }
        gatts.keys.toList().forEach { dropGatt(it) }
        io.shutdownNow()
        retryExec.shutdownNow()
    }

    // ---- internals ----

    private fun acceptLoop(ss: BluetoothServerSocket) {
        while (true) {
            val sock = try {
                ss.accept()
            } catch (e: IOException) {
                break // listener closed
            }
            val chId = runCatching {
                BleNative.deliverInbound(
                    bridgeHandle, "$ADAPTER/${sock.remoteDevice.address}", sendMtu(sock), recvMtu(sock),
                )
            }.getOrDefault(0L)
            if (chId > 0) {
                runCatching { startChannel(chId, sock) }.onFailure { onChannelGone(chId) }
            } else {
                closeQuietly(sock)
            }
        }
    }

    private fun startChannel(chId: Long, sock: BluetoothSocket) {
        channels[chId] = sock
        boostPriority(chId, sock.remoteDevice)
        io.execute { readerLoop(chId, sock) }
        io.execute { writerLoop(chId, sock) }
    }

    /**
     * Request a high-priority (low-interval) LE connection for throughput.
     * L2CAP CoC has no connection-parameter API, so a parallel GATT to the
     * same device carries [BluetoothGatt.requestConnectionPriority]; it shares
     * the ACL link, so the faster interval applies to the CoC channel too.
     */
    private fun boostPriority(chId: Long, device: BluetoothDevice) {
        runCatching {
            val prio = GattPrio()
            // TRANSPORT_LE is mandatory: TRANSPORT_AUTO can bring up a classic
            // BR/EDR link to a dual-mode peer, which makes Android negotiate
            // MAP/PBAP and pop a "wants to access your messages" dialog.
            val gatt = device.connectGatt(appContext, false, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        prio.connected = true
                        boostNow(prio, g)
                        // 2M PHY ~doubles the raw rate over 1M.
                        runCatching {
                            g.setPreferredPhy(
                                BluetoothDevice.PHY_LE_2M_MASK,
                                BluetoothDevice.PHY_LE_2M_MASK,
                                BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                            )
                        }
                        Log.i(TAG, "GATT up: requested HIGH priority + 2M PHY")
                    }
                }

                override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
                    Log.i(TAG, "PHY now tx=$txPhy rx=$rxPhy (2=2M) status=$status")
                }
            }, BluetoothDevice.TRANSPORT_LE)
            if (gatt != null) {
                prio.gatt = gatt
                gatts[chId] = prio
            }
        }.onFailure { Log.w(TAG, "boostPriority failed: ${it.message}") }
    }

    /** Grant HIGH priority and arm the idle-demotion check. */
    private fun boostNow(prio: GattPrio, gatt: BluetoothGatt) {
        prio.lastBulkMs = SystemClock.elapsedRealtime()
        synchronized(prio) {
            if (!prio.high) {
                prio.high = true
                runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            }
            if (!prio.demotePending) {
                prio.demotePending = true
                scheduleDemoteCheck(prio, gatt, IDLE_DEMOTE_MS)
            }
        }
    }

    /** After [delayMs], demote to BALANCED if no bulk packet moved in the
     *  window; otherwise re-check when the current window would expire. */
    private fun scheduleDemoteCheck(prio: GattPrio, gatt: BluetoothGatt, delayMs: Long) {
        runCatching {
            retryExec.schedule({
                val idle = SystemClock.elapsedRealtime() - prio.lastBulkMs
                synchronized(prio) {
                    when {
                        !prio.connected || stopped -> prio.demotePending = false
                        idle >= IDLE_DEMOTE_MS -> {
                            prio.demotePending = false
                            prio.high = false
                            runCatching {
                                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
                            }
                            Log.i(TAG, "GATT idle ${idle}ms: demoted to BALANCED priority")
                        }
                        else -> scheduleDemoteCheck(prio, gatt, IDLE_DEMOTE_MS - idle)
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /** Bulk-sized packets re-grant HIGH priority; control chatter never does. */
    private fun noteBulk(chId: Long, n: Int) {
        if (n < BULK_BOOST_BYTES) return
        val prio = gatts[chId] ?: return
        prio.lastBulkMs = SystemClock.elapsedRealtime()
        if (prio.connected && !prio.high) {
            prio.gatt?.let { boostNow(prio, it) }
        }
    }

    private fun dropGatt(chId: Long) {
        gatts.remove(chId)?.let { prio ->
            prio.connected = false
            prio.gatt?.let { runCatching { it.disconnect(); it.close() } }
        }
    }

    private fun readerLoop(chId: Long, sock: BluetoothSocket) {
        // One reusable buffer is safe: channelDeliverRecv copies buf[0 until n]
        // into the core before it returns.
        val buf = ByteArray(MAX_PACKET)
        try {
            val ins = sock.inputStream
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break // EOF
                if (n == 0) continue
                lastRxMs = SystemClock.elapsedRealtime()
                noteBulk(chId, n)
                // Waits while the core's queue is full; false means the
                // channel is gone.
                if (!BleNative.channelDeliverRecv(bridgeHandle, chId, buf, n)) break
            }
        } catch (_: IOException) {
        } finally {
            onChannelGone(chId)
        }
    }

    private fun writerLoop(chId: Long, sock: BluetoothSocket) {
        // Each channelNextSend returns one full FMP-framed packet; written
        // verbatim. One writer per channel keeps packets in order.
        val buf = ByteArray(MAX_PACKET)
        try {
            val outs = sock.outputStream
            while (true) {
                val n = BleNative.channelNextSend(bridgeHandle, chId, buf, SEND_TIMEOUT_MS)
                when {
                    n < 0 -> break // channel closed
                    n == 0 -> continue // timeout, poll again
                    else -> {
                        noteBulk(chId, n)
                        outs.write(buf, 0, n)
                        outs.flush()
                    }
                }
            }
        } catch (_: IOException) {
        } finally {
            onChannelGone(chId)
        }
    }

    private fun onChannelGone(chId: Long) {
        channels.remove(chId)?.let { closeQuietly(it) }
        dropGatt(chId)
        runCatching { BleNative.channelClosed(bridgeHandle, chId) }
    }

    // L2CAP CoC negotiates up to 64 KB, but BLE moves ~251-byte link-layer
    // packets, so a huge frame fragments into hundreds of LE packets. Capped.
    private fun sendMtu(sock: BluetoothSocket): Int =
        sock.maxTransmitPacketSize.coerceIn(20, MESH_MTU_CAP)

    // The real negotiated receive MTU (capped): the core's framer uses it as
    // the largest packet allowed. Never 0, which would force its default.
    private fun recvMtu(sock: BluetoothSocket): Int =
        sock.maxReceivePacketSize.coerceIn(20, MESH_MTU_CAP)

    private fun closeQuietly(sock: BluetoothSocket) {
        runCatching { sock.close() }
    }

    companion object {
        private const val TAG = "FipsBleRadio"
        private const val ADAPTER = "ble0" // matches the core's adapter tag

        // Larger than any single SDU (MTU capped at MESH_MTU_CAP), so a read
        // fits one SDU and next_send never overflows.
        private const val MAX_PACKET = 8192
        private const val SEND_TIMEOUT_MS = 1000

        /** Backstop for a dial Android never resolves: above the core's 10 s
         *  probe timeout, below the ~30 s+ connect() has been seen to block. */
        private const val DIAL_WATCHDOG_MS = 15_000L

        private const val SCAN_SUMMARY_SECS = 30L
        private const val SCAN_REFRESH_MINS = 20L
        private const val MAX_SCANNED_DEVICES = 256
        private const val SCANNED_DEVICE_TTL_MS = 10 * 60 * 1000L

        /** Consecutive empty windows before the radio asks to be rebuilt:
         *  two minutes of hearing nothing. A scanner left registered with a
         *  Bluetooth process that has since restarted reports success and
         *  delivers nothing, forever. */
        const val DEAF_WINDOWS = 4

        /** Background scan: batched delivery window (controller-offloaded). */
        private const val BACKGROUND_BATCH_MS = 5000L

        /** A packet at least this big is bulk and re-grants HIGH priority. */
        private const val BULK_BOOST_BYTES = 512

        /** Demote HIGH → BALANCED after this long without a bulk packet. */
        private const val IDLE_DEMOTE_MS = 30_000L

        /** One full IPv6 packet (≤1280 + FSP overhead) per L2CAP SDU. */
        private const val MESH_MTU_CAP = 1500

        /** FIPS service UUID — must match fips. */
        val FIPS_UUID: UUID = UUID.fromString("9c90b790-2cc5-42c0-9f87-c9cc40648f4c")
        val FIPS_PARCEL_UUID = ParcelUuid(FIPS_UUID)

        /** 16-bit service-data UUID carrying the 2-byte LE listener PSM in the
         *  primary advert (0x9C90, the FIPS UUID's leading 16 bits). */
        val PSM_SD_PARCEL_UUID: ParcelUuid = ParcelUuid.fromString("00009c90-0000-1000-8000-00805f9b34fb")
    }
}
