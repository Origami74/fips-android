package org.fips.node.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeafWatchTest {
    private val deaf = BleRadio.DEAF_WINDOWS

    /** Runs [n] silent windows the way [BleRadio.logScanSummary] does. */
    private fun run(n: Int, liveLinks: Int, startEmpty: Int = 0, asked: Boolean = false): List<DeafWatch.Silence> {
        var empty = startEmpty
        var askedThisSpell = asked
        return (1..n).map {
            DeafWatch.silentWindow(empty, liveLinks, askedThisSpell, deaf).also { s ->
                empty = s.empty
                if (s.askRebuild) askedThisSpell = true
            }
        }
    }

    @Test
    fun aLiveLinkIsNeverDeaf() {
        // A linked iPhone that stops advertising: twenty silent windows with
        // the channel open must never ask for the rebuild that would close it.
        val windows = run(20, liveLinks = 1)
        assertTrue(windows.none { it.askRebuild })
        assertTrue(windows.all { it.linked && it.empty == 0 })
    }

    @Test
    fun aLiveLinkEndsTheStreak() {
        val s = DeafWatch.silentWindow(emptyBefore = deaf - 1, liveLinks = 2, askedThisSpell = false, deafWindows = deaf)
        assertEquals(0, s.empty)
        assertFalse(s.askRebuild)
        // So the next unlinked silent window starts counting again from one.
        assertFalse(run(deaf - 1, liveLinks = 0, startEmpty = s.empty).any { it.askRebuild })
    }

    @Test
    fun aloneAndSilentStillAsksOncePerSpell() {
        // Unchanged behaviour with no link: ask on window DEAF_WINDOWS, once.
        val windows = run(deaf + 6, liveLinks = 0)
        assertEquals(listOf(deaf - 1), windows.indices.filter { windows[it].askRebuild })
        assertEquals(deaf + 6, windows.last().empty)
    }

    @Test
    fun aLinkDoesNotReArmTheAsk() {
        // Only a real advert clears the radio's once-per-spell flag; a link
        // that comes and goes does not buy another rebuild.
        val linked = DeafWatch.silentWindow(deaf + 3, liveLinks = 1, askedThisSpell = true, deafWindows = deaf)
        assertTrue(linked.linked)
        assertTrue(run(deaf * 2, liveLinks = 0, startEmpty = linked.empty, asked = true).none { it.askRebuild })
    }
}
