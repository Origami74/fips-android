package org.fips.node.ap

/**
 * Limits on what [ApRadio] keeps, so a LAN flood of `_fips._udp` names cannot
 * grow its maps and resolve queue without bound. mDNS adverts are
 * unauthenticated: anyone on the Wi-Fi can announce as many names, and name
 * as many npubs, as they like. The core's own queue is capped; these are the
 * Kotlin maps in front of it. Pure, so it is JVM-tested.
 */
internal object NearbyLimits {
    /** Service names followed at once. Everything keyed by service name or by
     *  the npub a service names is bounded by this. */
    const val MAX_FOLLOWED = 16

    /** npubs whose last working address is remembered ([ApRadio]'s
     *  `lastGood`). Only a real session adds one, so this is generous. */
    const val MAX_REMEMBERED = 64

    /**
     * Whether [name] may be followed: it already is, or fewer than
     * [MAX_FOLLOWED] are. A full list ignores new names until one is lost.
     */
    fun roomFor(followed: Set<String>, name: String): Boolean =
        name in followed || followed.size < MAX_FOLLOWED

    /**
     * [service] now names [npub]. Returns the npub it named before when no
     * other service still names that one, so its dial state can go: a name
     * re-announced under a new npub each time would otherwise leave a
     * candidate list behind per npub. Null when nothing is orphaned.
     */
    fun rename(service: String, npub: String, npubByService: MutableMap<String, String>): String? {
        val old = npubByService.put(service, npub) ?: return null
        return old.takeIf { it != npub && it !in npubByService.values }
    }

    /** Put [key] in [map] as its newest entry, dropping the oldest past [cap].
     *  [map] must keep insertion order (a [LinkedHashMap]). */
    fun <V> remember(map: LinkedHashMap<String, V>, key: String, value: V, cap: Int = MAX_REMEMBERED) {
        map.remove(key)
        map[key] = value
        val it = map.keys.iterator()
        while (map.size > cap && it.hasNext()) {
            it.next()
            it.remove()
        }
    }

    /** Drop push times older than [windowMs]: past the window they no longer
     *  hold a push back, so keeping them only grows the map. */
    fun pruneOld(pushTimes: MutableMap<String, Long>, nowMs: Long, windowMs: Long) {
        pushTimes.values.removeAll { nowMs - it >= windowMs }
    }
}
