package org.fips.node.aware

/**
 * Which of the Aware lane's UDP sockets carries which peer.
 *
 * Every Wi-Fi Aware data path is its own `android.net.Network`, and
 * `Network.bindSocket` marks a socket for exactly one of them, so each peer
 * needs a socket of its own. The node binds `aware0`…`aware3`; this decides
 * which one a peer gets.
 *
 * Lowest free slot, held for as long as the peer's data path is. Asking again
 * for a peer that holds one returns the same slot. `null` means full: the
 * caller must never fall back to another peer's slot, whose socket is marked
 * for somebody else's data path.
 *
 * Thread-safe: NDP callbacks arrive on the framework's threads.
 */
internal class AwareSlotPool(size: Int) {
    /** Slots in use at most: min(node's instances, chipset's data paths).
     *  Set again on each attach, when the chipset can be asked. */
    @Volatile
    var size: Int = size

    private val byNpub = HashMap<String, Int>()

    @Synchronized
    fun acquire(npub: String): Int? {
        byNpub[npub]?.let { return it }
        val taken = byNpub.values.toSet()
        val free = (0 until size).firstOrNull { it !in taken } ?: return null
        byNpub[npub] = free
        return free
    }

    @Synchronized
    fun slotOf(npub: String): Int? = byNpub[npub]

    @Synchronized
    fun release(npub: String) {
        byNpub.remove(npub)
    }

    @Synchronized
    fun clear() {
        byNpub.clear()
    }

    @Synchronized
    fun inUse(): Int = byNpub.size
}
