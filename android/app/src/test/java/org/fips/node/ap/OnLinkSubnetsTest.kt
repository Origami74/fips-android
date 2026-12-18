package org.fips.node.ap

import org.fips.node.ap.OnLinkSubnets.Route
import org.junit.Assert.assertEquals
import org.junit.Test

class OnLinkSubnetsTest {
    @Test
    fun connectedRoutesAreTheSubnets() {
        val routes = listOf(
            Route("192.168.1.0", 24, unicast = true, hasGateway = false),
            Route("2001:db8:1::", 64, unicast = true, hasGateway = false),
            Route("fe80::", 64, unicast = true, hasGateway = false),
        )
        assertEquals(listOf("192.168.1.0/24", "2001:db8:1::/64", "fe80::/64"), OnLinkSubnets.of(routes))
    }

    @Test
    fun routesThroughAGatewayAreNotOnLink() {
        val routes = listOf(
            Route("0.0.0.0", 0, unicast = true, hasGateway = true),
            Route("::", 0, unicast = true, hasGateway = true),
            Route("10.8.0.0", 16, unicast = true, hasGateway = true),
        )
        assertEquals(emptyList<String>(), OnLinkSubnets.of(routes))
    }

    /** A rogue Router Advertisement with A=1, L=0 gives the phone an address
     *  in the attacker's /64 but no connected route for it: not a subnet. */
    @Test
    fun anAddressWithoutAConnectedRouteIsNotASubnet() {
        val routes = listOf(
            Route("192.168.1.0", 24, unicast = true, hasGateway = false),
            Route("::", 0, unicast = true, hasGateway = true), // the default route only
        )
        assertEquals(listOf("192.168.1.0/24"), OnLinkSubnets.of(routes))
    }

    @Test
    fun unreachableAndThrowRoutesAreSkipped() {
        val routes = listOf(Route("203.0.113.0", 24, unicast = false, hasGateway = false))
        assertEquals(emptyList<String>(), OnLinkSubnets.of(routes))
    }

    @Test
    fun aScopeIsDroppedAndDuplicatesGo() {
        val routes = listOf(
            Route("fe80::%wlan0", 64, unicast = true, hasGateway = false),
            Route("fe80::", 64, unicast = true, hasGateway = false),
        )
        assertEquals(listOf("fe80::/64"), OnLinkSubnets.of(routes))
    }
}
