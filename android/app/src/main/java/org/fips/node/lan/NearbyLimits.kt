package org.fips.node.lan

/**
 * Limits on what [LanDiscovery] keeps, so a LAN flood of `_fips._udp` names
 * cannot grow its maps and resolve queue without bound. mDNS adverts are
 * unauthenticated: anyone on the Wi-Fi can announce as many names as they
 * like. Pure, so it is JVM-tested.
 */
internal object NearbyLimits {
    /** Service names followed at once. */
    const val MAX_FOLLOWED = 16

    /**
     * Whether [name] may be followed: it already is, or fewer than
     * [MAX_FOLLOWED] are. A full list ignores new names until one is lost.
     */
    fun roomFor(followed: Set<String>, name: String): Boolean =
        name in followed || followed.size < MAX_FOLLOWED

    /**
     * [service] was lost: drop its npub from [npubByService]. Returns that npub
     * when no other followed service still names it, so its dial state can
     * go too; null otherwise.
     */
    fun forget(service: String, npubByService: MutableMap<String, String>): String? {
        val npub = npubByService.remove(service) ?: return null
        return npub.takeIf { it !in npubByService.values }
    }
}
