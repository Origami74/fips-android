package org.fips.node.ap

/**
 * The Wi-Fi's on-link subnets, for the core's LAN address gate. Taken from
 * the network's routes, not its addresses: on a Wi-Fi without RA guard any
 * neighbour can send a Router Advertisement for a /64 of its choosing with
 * the autonomous flag on and the on-link flag off. The phone then holds an
 * address in that /64, but has no on-link route for it, so packets to it go
 * out through the router to the internet. A connected route (unicast, no
 * gateway) is what makes a prefix really on the link. Pure, so it is
 * JVM-tested.
 */
internal object OnLinkSubnets {
    /** One route of the network's `LinkProperties`. */
    data class Route(val destination: String, val prefixLength: Int, val unicast: Boolean, val hasGateway: Boolean)

    /** Connected routes as `addr/prefix`, deduplicated. The core drops ones
     *  wider than its floor, which also drops a gateway-less default route. */
    fun of(routes: List<Route>): List<String> =
        routes.asSequence()
            .filter { it.unicast && !it.hasGateway }
            .map { "${it.destination.substringBefore('%')}/${it.prefixLength}" }
            .distinct()
            .toList()
}
