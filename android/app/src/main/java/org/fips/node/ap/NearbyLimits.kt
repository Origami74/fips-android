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

    /** What to do with a browse hit for a name not yet followed. */
    sealed interface Admission {
        /** There is room, or the name is already followed. */
        object Room : Admission

        /** Drop [name] (through `serviceLost`) to make room. */
        class Evict(val name: String) : Admission

        /** Every followed name has a live session: ignore the new one. */
        object Full : Admission
    }

    /**
     * Whether [name] may be followed, given [followed] oldest-seen first. A
     * full list drops the name seen longest ago that has no live session,
     * so names that outlive their device, or a flood of fake ones, cannot
     * lock a real neighbour out. A connected peer is never dropped. [live]
     * is only asked when the list is full; build it with [protectedNames].
     *
     * Before a name resolves, a real neighbour looks the same as a fake one.
     * So a steady stream of fresh names can still push out a neighbour that
     * has not connected yet: browse hits are reported once per discovery
     * session, and resolves run one at a time. A bounded list fed by
     * unauthenticated adverts cannot prevent that; once the stream stops,
     * the neighbour is found again on the next rediscover.
     */
    fun admit(followed: Collection<String>, name: String, live: (String) -> Boolean): Admission {
        if (name in followed || followed.size < MAX_FOLLOWED) return Admission.Room
        val oldest = followed.firstOrNull { !live(it) } ?: return Admission.Full
        return Admission.Evict(oldest)
    }

    /**
     * The names [admit] must keep: for each npub with a live session, the
     * name naming it that was seen most recently. Only one per npub, because
     * the npub comes from the advert's TXT: 16 adverts naming a peer we are
     * already connected to must not all count as live and fill the list.
     * [followed] is oldest-seen first.
     */
    fun protectedNames(followed: Collection<String>, npubOf: (String) -> String?, live: Set<String>): Set<String> =
        followed.reversed()
            .mapNotNull { name -> npubOf(name)?.takeIf { it in live }?.let { name to it } }
            .distinctBy { it.second }
            .map { it.first }
            .toSet()

    /** Record [name] as just seen: it moves to the end of [found], so names
     *  still announcing are the last to be dropped. [found] must keep
     *  insertion order (a [LinkedHashMap]). */
    fun <V> seen(found: LinkedHashMap<String, V>, name: String, value: V) {
        found.remove(name)
        found[name] = value
    }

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
