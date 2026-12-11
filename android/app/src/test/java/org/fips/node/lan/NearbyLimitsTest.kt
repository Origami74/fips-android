package org.fips.node.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyLimitsTest {

    /** What LanDiscovery does on each found name: follow it if there is room. */
    private fun follow(followed: MutableSet<String>, name: String) {
        if (NearbyLimits.roomFor(followed, name)) followed.add(name)
    }

    @Test
    fun aFloodOfNamesFollowsAtMostTheCap() {
        val followed = mutableSetOf<String>()
        repeat(10_000) { follow(followed, "fips-flood$it") }
        assertEquals(NearbyLimits.MAX_FOLLOWED, followed.size)
    }

    @Test
    fun aFollowedNameIsStillTakenWhenFull() {
        val followed = (0 until NearbyLimits.MAX_FOLLOWED).map { "fips-$it" }.toMutableSet()
        assertTrue("a re-report of a followed name", NearbyLimits.roomFor(followed, "fips-3"))
        assertFalse("a new name while full", NearbyLimits.roomFor(followed, "fips-new"))
        followed.remove("fips-3")
        assertTrue("a lost name makes room", NearbyLimits.roomFor(followed, "fips-new"))
    }

    @Test
    fun aLostServiceTakesItsNpubOnlyWhenNoOtherNamesIt() {
        val npubByService = mutableMapOf("fips-a" to "npub1x", "fips-b" to "npub1x", "fips-c" to "npub1y")
        assertNull("npub1x is still named by fips-b", NearbyLimits.forget("fips-a", npubByService))
        assertEquals("npub1x", NearbyLimits.forget("fips-b", npubByService))
        assertEquals(mapOf("fips-c" to "npub1y"), npubByService)
        assertNull("an unknown service", NearbyLimits.forget("fips-zz", npubByService))
    }
}
