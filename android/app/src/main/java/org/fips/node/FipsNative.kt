package org.fips.node

/**
 * The native core (`rust/src/jni_abi.rs`). One node per process, set up by
 * [init]. Every call returns at once except [request], which waits on the
 * node: call that only from a Binder thread.
 */
object FipsNative {
    init {
        System.loadLibrary("fips_android")
    }

    /** Set up on the app's no-backup dir. Null, or why it failed. */
    external fun init(dataDir: String): String?

    external fun start()

    external fun stop()

    /** Everything the UI shows, as JSON: see [NodeStatus.parse]. */
    external fun status(): String

    /** Whether other apps may attach. Off lets every attached app go. */
    external fun setSharing(on: Boolean)

    /** `{"fd": n, "grant": {...}}` or `{"error": "..."}`. */
    external fun attach(uid: Int): String

    /** A `fips_host::share::Request` as JSON from the `uid` app; the
     *  `Response` as JSON. Blocks. */
    external fun request(uid: Int, json: String): String

    external fun detach(uid: Int)

    /** Save and dial a peer. Null, or why it was refused. */
    external fun addPeer(npub: String, addr: String): String?

    external fun removePeer(npub: String)

    /** Close every USB link without an unplug (the USB switch went off). */
    external fun dropUsbLinks()

    /** Pump the VPN tunnel's fd (a detached dup; ownership passes). */
    external fun tunStart(fd: Int): Boolean

    /** Move the pump onto a re-established tunnel's fd. False: it stopped,
     *  start it afresh. Blocks up to 2 s. */
    external fun tunSwap(fd: Int): Boolean

    external fun tunStop()

    /** Resolvers for other apps' non-`.fips` DNS, comma-separated. */
    external fun setUpstreamDns(servers: String)

    /** A peer the LAN browser found. Never blocks. */
    external fun peerFound(npub: String, address: String, transport: String): Boolean
}
