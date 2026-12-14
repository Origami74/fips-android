package org.fips.node.ap

import org.fips.node.ap.NearbyLimits.MAX_FOLLOWED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyLimitsTest {
    /** How ApRadio fills `found`: admit, drop what it says, then mark seen. */
    private fun find(found: LinkedHashMap<String, Unit>, name: String, live: Set<String>): Boolean {
        when (val a = NearbyLimits.admit(found.keys, name) { it in live }) {
            is NearbyLimits.Admission.Evict -> found.remove(a.name)
            NearbyLimits.Admission.Full -> return false
            NearbyLimits.Admission.Room -> Unit
        }
        NearbyLimits.seen(found, name, Unit)
        return true
    }

    @Test
    fun fullListNewNameGetsInConnectedPeerStays() {
        val found = LinkedHashMap<String, Unit>()
        repeat(MAX_FOLLOWED) { i -> find(found, "old-$i", emptySet()) }
        val live = setOf("old-0") // seen longest ago, but connected
        assertTrue(find(found, "new", live))
        assertEquals(MAX_FOLLOWED, found.size)
        assertTrue("new" in found)
        assertTrue("old-0" in found)
        assertFalse("old-1" in found)
    }

    @Test
    fun namesAllClaimingOneConnectedNpubCannotFillTheList() {
        val found = LinkedHashMap<String, Unit>()
        val npubOf = HashMap<String, String>()
        repeat(MAX_FOLLOWED) { i ->
            find(found, "spoof-$i", emptySet())
            npubOf["spoof-$i"] = "npub1connected"
        }
        val kept = NearbyLimits.protectedNames(found.keys, npubOf::get, setOf("npub1connected"))
        assertEquals(setOf("spoof-${MAX_FOLLOWED - 1}"), kept) // the newest only
        assertTrue(find(found, "neighbour", kept))
        assertTrue("neighbour" in found)
        assertTrue("spoof-${MAX_FOLLOWED - 1}" in found)
        assertFalse("spoof-0" in found)
    }

    @Test
    fun eachConnectedNpubKeepsOneName() {
        val followed = listOf("a-old", "b", "a-new", "c")
        val npubOf = mapOf("a-old" to "npub1a", "b" to "npub1b", "a-new" to "npub1a", "c" to "npub1c")
        val kept = NearbyLimits.protectedNames(followed, npubOf::get, setOf("npub1a", "npub1b"))
        assertEquals(setOf("a-new", "b"), kept)
    }

    @Test
    fun aNameFoundAgainIsDroppedLast() {
        val found = LinkedHashMap<String, Unit>()
        repeat(MAX_FOLLOWED) { i -> find(found, "n-$i", emptySet()) }
        find(found, "n-0", emptySet()) // re-announced: now the newest
        find(found, "new", emptySet())
        assertTrue("n-0" in found)
        assertFalse("n-1" in found)
    }

    @Test
    fun aFloodOfNamesIsCappedAndCannotLockOutNeighbours() {
        val found = LinkedHashMap<String, Unit>()
        repeat(MAX_FOLLOWED * 10) { i -> find(found, "flood-$i", emptySet()) }
        assertEquals(MAX_FOLLOWED, found.size)
        assertTrue(find(found, "neighbour", emptySet()))
        // Only when every name has a session is a new one ignored.
        assertFalse(find(found, "one-more", found.keys.toSet()))
        assertEquals(MAX_FOLLOWED, found.size)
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
