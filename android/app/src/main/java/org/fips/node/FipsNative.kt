package org.fips.node

/**
 * The native core (`rust/src/jni_abi.rs`). The radios' bridges are in
 * [org.fips.node.core.NativeCore]. One node per process, set up by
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

    /** The network underneath moved: the node checks the path to each
     *  peer now, not at its next poll. Never blocks. */
    external fun networkChanged()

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

    /** Save a peer. With an address it is dialled now; with an empty one the
     *  node looks it up from its next start on ([Node.addPeer] sees to that).
     *  The same goes for [name], its nickname, if not empty. Null, or why it
     *  was refused. */
    external fun addPeer(npub: String, addr: String, name: String): String?

    /** Change a saved peer's nickname; empty takes it away. Null, or why it
     *  was refused. */
    external fun renamePeer(npub: String, name: String): String?

    /** The nickname [npub] would get for [name]: numbered if another has it.
     *  Null when it is no name. */
    external fun freeName(npub: String, name: String): String?

    external fun removePeer(npub: String)

    /** Close every USB link without an unplug (the USB switch went off). */
    external fun dropUsbLinks()

    /** How many concurrent Wi-Fi Aware data paths the chipset carries (see
     *  `aware.AwareCapability`). Kept; the next node start binds that many
     *  sockets. */
    external fun setAwareDataPaths(count: Int)
}
