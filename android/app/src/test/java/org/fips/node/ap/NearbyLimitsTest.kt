package org.fips.node.ap

import org.fips.node.ap.NearbyLimits.MAX_FOLLOWED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyLimitsTest {
    @Test
    fun aFloodOfNamesIsCapped() {
        // How ApRadio fills `found`: one name per browse hit, if there is room.
        val found = HashSet<String>()
        repeat(MAX_FOLLOWED * 10) { i -> if (NearbyLimits.roomFor(found, "flood-$i")) found.add("flood-$i") }
        assertEquals(MAX_FOLLOWED, found.size)
        // A name already followed is still let through (re-found, re-resolved).
        assertTrue(NearbyLimits.roomFor(found, "flood-0"))
        assertFalse(NearbyLimits.roomFor(found, "one-more"))
        // A lost name makes room again.
        found.remove("flood-0")
        assertTrue(NearbyLimits.roomFor(found, "one-more"))
    }

    @Test
    fun aNameReAnnouncedUnderNewNpubsLeavesNothingBehind() {
        val npubByService = HashMap<String, String>()
        val candidates = HashMap<String, List<String>>()
        repeat(100) { i ->
            val npub = "npub1spoof$i"
            NearbyLimits.rename("same-name", npub, npubByService)?.let { candidates.remove(it) }
            candidates[npub] = listOf("addr")
        }
        assertEquals(1, candidates.size)
        assertEquals(setOf("npub1spoof99"), candidates.keys)
    }

    @Test
    fun anNpubStillNamedElsewhereIsKept() {
        val npubByService = hashMapOf("a" to "npub1x", "b" to "npub1x")
        assertNull(NearbyLimits.rename("a", "npub1y", npubByService))
        assertEquals("npub1x", NearbyLimits.rename("b", "npub1z", npubByService))
        assertNull(NearbyLimits.rename("b", "npub1z", npubByService))
    }

    @Test
    fun rememberedAddressesAreCapped() {
        val lastGood = LinkedHashMap<String, String>()
        repeat(200) { i -> NearbyLimits.remember(lastGood, "npub1p$i", "addr$i", cap = 64) }
        assertEquals(64, lastGood.size)
        assertEquals("npub1p136", lastGood.keys.first())
        // Seen again: it becomes the newest, so it outlives the others.
        NearbyLimits.remember(lastGood, "npub1p136", "addr", cap = 64)
        NearbyLimits.remember(lastGood, "npub1new", "addr", cap = 64)
        assertTrue("npub1p136" in lastGood)
        assertFalse("npub1p137" in lastGood)
    }

    @Test
    fun oldPushTimesArePruned() {
        val lastPushMs = HashMap<String, Long>()
        repeat(500) { i -> lastPushMs["npub1old$i"] = 1_000L }
        lastPushMs["npub1recent"] = 9_500L
        NearbyLimits.pruneOld(lastPushMs, nowMs = 10_000L, windowMs = 5_000L)
        assertEquals(setOf("npub1recent"), lastPushMs.keys)
    }
}
