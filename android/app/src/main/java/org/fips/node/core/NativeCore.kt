package org.fips.node.core

import org.fips.node.FipsNative

/**
 * The bridges between the phone's radios and the node (the `_jni.rs` files in `rust/src`):
 * the node-facing half of Myco's `NativeCore`, same names, so the radios here
 * are Myco's files. The app's own calls (start, stop, status, sharing) are in
 * [FipsNative].
 */
internal object NativeCore {
    init {
        // Loads libfips_android (FipsNative's initialiser does that).
        FipsNative.hashCode()
    }

    // --- BLE byte-bridge ---
    // The Kotlin radio (BleRadio) calls these to push inbound bytes/events and
    // pull outbound bytes. The Rust core calls back into the BleRadio object for
    // control (listen/connect/advertise/scan/close).

    /** Create the bridge over a BleRadio, inject it into the core, return a handle. */
    external fun bleBridgeNew(radio: Any): Long

    /** Retract a shut-down radio from the core's slot, and release the handle:
     *  calls with it from then on find no bridge. The core then parks until a
     *  live radio is injected, rather than driving one whose sockets are
     *  already closed. */
    external fun bleBridgeClear(bridgeHandle: Long)

    /** Kotlin → Rust pushes (non-blocking). */
    external fun bleDeliverInbound(bridgeHandle: Long, addr: String, sendMtu: Int, recvMtu: Int): Long
    external fun bleDeliverConnectResult(
        bridgeHandle: Long, connectId: Long, ok: Boolean, addr: String, sendMtu: Int, recvMtu: Int,
    ): Long
    external fun bleDeliverScan(bridgeHandle: Long, addr: String, psm: Int, rssi: Int)

    external fun bleChannelDeliverRecv(bridgeHandle: Long, chId: Long, data: ByteArray, len: Int): Boolean
    external fun bleChannelClosed(bridgeHandle: Long, chId: Long)

    /** Whether the scan loop is live right now, pushed from the scan
     *  callback's own start/stop/retry-failure sites. Observed radio state for
     *  the developer diagnostics UI only. */
    external fun bleDeliverScanningState(bridgeHandle: Long, on: Boolean)

    /** Whether the advertiser is live right now, pushed from the advertise
     *  callback's own install/clear sites. Observed radio state for the
     *  developer diagnostics UI only. */
    external fun bleDeliverAdvertisingState(bridgeHandle: Long, on: Boolean)

    /** Rust → Kotlin pull (blocks up to timeoutMs): >0 len, 0 timeout, -1 closed. */
    external fun bleChannelNextSend(bridgeHandle: Long, chId: Long, out: ByteArray, timeoutMs: Int): Int

    // --- Wi-Fi Aware control bridge ---
    // Control-plane only: no byte bridge. The AwareRadio drives discovery
    // itself and pushes peer reachability into the core's platform peer queue;
    // the bytes ride the ordinary UDP transport over the Aware data-path
    // interface.

    /** Aware data path up: peer `npub` reachable at `addr` ("[fe80::x%ifindex]:port"),
     *  observed on `lane` ("aware0"… for the Wi-Fi Aware radio's slots, "udp"
     *  for the LAN radio), which names the UDP instance the node dials it
     *  from. */
    external fun awarePeerFound(npub: String, addr: String, lane: String)

    /** The Wi-Fi's on-link subnets, comma-separated `addr/prefix` from the
     *  connected routes in its LinkProperties, or empty when Wi-Fi is down. The core dials a LAN
     *  peer at an address that is not private only if it sits inside one. */
    external fun setLanSubnets(subnets: String)

    /** Aware data path to `npub` lost. Only logged: see the Rust side for why
     *  the node is not told. */
    external fun awarePeerLost(npub: String, lane: String)

    /** Whether the Aware publish/subscribe session pair is live right now —
     *  the Aware analogue of a BLE scan. Observed radio state for the
     *  developer diagnostics UI only. */
    external fun awareSetDiscovering(on: Boolean)

    /** The underlying network's real DNS servers, comma-separated. The mesh
     *  tunnel advertises only its own sentinel resolver, so these are where the
     *  core relays every non-`.fips` query — without them the device resolves
     *  nothing but mesh names. */
    external fun setUpstreamDns(servers: String)

    /** Raw fd of the UDP transport socket carrying `lane` (`"aware0"`…,
     *  `"udp"` or `"public"`), if the core has announced one newer than `sinceVersion`.
     *  Blocks up to `timeoutMs`.
     *
     *  The node binds **one socket per lane** and the core labels each fd with
     *  the lane it belongs to, so a radio can only ever receive its own — never
     *  the other lane's, which it would then pin to the wrong [android.net.Network]
     *  and black-hole. Bind what comes back with `Network.bindSocket`: a
     *  local-only network (a Wi-Fi Aware NDP, the `!FIPS` AP) otherwise loses
     *  handshake replies to a competing validated default network (e.g.
     *  cellular), and a socket marked with one network cannot reach the other
     *  lane's peers at all.
     *
     *  Returns `(version shl 32) or fd` — JNI has no tuple, and two calls could
     *  not be made atomic. An unchanged version means nothing newer arrived;
     *  a new version with `fd` -1 means the node stopped and withdrew the
     *  socket, so forget the old number. Pass the returned version back next
     *  time. Poll in a slow loop: the latest socket per lane is retained, so a
     *  radio started after the node still learns it, and a node restart bumps
     *  the version even if the kernel reuses the fd number. */
    external fun nextUdpTransportFd(lane: String, sinceVersion: Long, timeoutMs: Int): Long

    // --- USB accessory bridge ---
    /** Hand an opened Android Open Accessory to the node's USB transport. `fd`
     *  is a descriptor from `ParcelFileDescriptor.detachFd()`: ownership passes
     *  to the core, which closes it when the link ends — never close it here.
     *  Accessories opened before the node runs are held until it does. */
    external fun usbAttachAccessory(fd: Int): Boolean

    /** Hand a USB device this phone is host of to the node: `fd` is a detached
     *  duplicate of `UsbDeviceConnection.getFileDescriptor()`, owned by the core
     *  from here. The node switches it into accessory mode — it then comes back
     *  as a new device, handed over again — or links with it if it already is
     *  an accessory. */
    external fun usbAttachHostDevice(fd: Int): Boolean

    /** The USB lane stopped: close the descriptors no node has taken. While one
     *  is held, Android cannot start the next accessory session on that cable. */
    external fun usbDropPending()

    // --- TUN packet bridge (the app-owned TUN; the VpnService pumps these) ---
    /** Hand the native pump a TUN descriptor (`ParcelFileDescriptor.dup().detachFd()`):
     *  ownership passes to the core, which moves every packet between it and the
     *  mesh itself. Replaces any pump already running. */
    external fun tunStartPump(fd: Int): Boolean

    /** Move the running pump onto a re-established tunnel's descriptor (same
     *  ownership rule as [tunStartPump]), keeping the core's queue and the
     *  firewall's flows. True once the old descriptor is no longer used, so the
     *  old tunnel may be closed; false means the pump is stopped and must be
     *  started afresh with [tunStartPump]. Blocks for at most two seconds. */
    external fun tunSwapPump(fd: Int): Boolean

    /** Stop the native TUN pump; it closes its descriptor within a quarter second. */
    external fun tunStopPump()
}
