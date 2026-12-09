package org.fips.node.ble

import org.fips.node.FipsNative

/**
 * The BLE lane's half of the native core (`rust/src/ble.rs`). A handle names
 * one radio's bridge; once [release]d, calls with it do nothing (reads and
 * writes report the channel gone), so a late call from a winding-down thread
 * is harmless.
 */
internal object BleNative {
    init {
        // Loads libfips_android (FipsNative's initialiser does that).
        FipsNative.hashCode()
        init()
    }

    /** Capture the JavaVM, for the node's upcalls into [BleRadio]. */
    private external fun init()

    /** A bridge over [radio], installed in the node's radio slot. 0 on failure. */
    external fun bridgeNew(radio: BleRadio): Long

    /** The radio behind [handle] shut down: out of the node, handle gone. */
    external fun release(handle: Long)

    /** An accepted inbound L2CAP channel. Its channel id, or 0: close it. */
    external fun deliverInbound(handle: Long, addr: String, sendMtu: Int, recvMtu: Int): Long

    /** A dial's outcome. On success the channel id, or 0: close the socket. */
    external fun deliverConnectResult(
        handle: Long,
        connectId: Long,
        ok: Boolean,
        addr: String,
        sendMtu: Int,
        recvMtu: Int,
    ): Long

    /** A FIPS advert carrying [psm]. [rssi] 127 is unknown. */
    external fun deliverScan(handle: Long, addr: String, psm: Int, rssi: Int)

    /** [len] bytes read off [chId]. Blocks while the core's queue is full.
     *  False: the channel is gone. */
    external fun channelDeliverRecv(handle: Long, chId: Long, buf: ByteArray, len: Int): Boolean

    external fun channelClosed(handle: Long, chId: Long)

    /** The next packet for [chId] into [out]: its length, 0 on timeout, -1
     *  once the channel is closed. */
    external fun channelNextSend(handle: Long, chId: Long, out: ByteArray, timeoutMs: Int): Int
}
