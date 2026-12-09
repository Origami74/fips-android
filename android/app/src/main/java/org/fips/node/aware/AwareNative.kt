package org.fips.node.aware

import org.fips.node.FipsNative

/** The Aware lane's native calls (`rust/src/aware.rs`). */
internal object AwareNative {
    init {
        // The library is loaded by FipsNative's initializer.
        FipsNative.hashCode()
    }

    /**
     * The raw fd of the node's UDP instance [instance] (`"aware0"`…), once
     * newer than [sinceVersion]. Blocks up to [timeoutMs]. Packs
     * `(version shl 32) or fd`: an unchanged version means nothing newer, a
     * new version with fd -1 means the node withdrew the socket. Pass 0 first,
     * then the returned version.
     */
    @JvmStatic
    external fun nextUdpTransportFd(instance: String, sinceVersion: Long, timeoutMs: Int): Long
}
