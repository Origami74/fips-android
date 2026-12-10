package org.fips.node.ble

import org.fips.node.ble.DeafWatch.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeafWatchTest {
    private fun quiet(w: DeafWatch, n: Int, linkLive: Boolean = false) =
        (1..n).map { w.onWindow(0, linkLive) }

    @Test
    fun liveLinkIsNeverDeaf() {
        // The 2026-12-10 Moto<->mini run: a locked iPhone sends no adverts
        // while linked. Twenty silent windows with a link must never rebuild.
        val w = DeafWatch(4)
        val verdicts = quiet(w, 20, linkLive = true)
        assertTrue(verdicts.all { it == Verdict.LINKED })
        assertEquals(0, w.emptyWindows)
    }

    @Test
    fun aLinkResetsTheCount() {
        val w = DeafWatch(4)
        quiet(w, 3)
        assertEquals(Verdict.LINKED, w.onWindow(0, linkLive = true))
        // Three more silent windows after the link went away: still not deaf.
        assertTrue(quiet(w, 3).all { it == Verdict.QUIET })
    }

    @Test
    fun aloneDeafRestartsScannerFirstThenRebuilds() {
        val w = DeafWatch(4)
        assertEquals(listOf(Verdict.QUIET, Verdict.QUIET, Verdict.QUIET, Verdict.RESTART_SCANNER), quiet(w, 4))
        // Asks once per spell, not every window.
        assertEquals(Verdict.QUIET, w.onWindow(0, false))
        w.scannerRestarted()
        assertEquals(listOf(Verdict.QUIET, Verdict.QUIET, Verdict.QUIET, Verdict.REBUILD_LANE), quiet(w, 4))
        assertEquals(Verdict.QUIET, w.onWindow(0, false))
    }

    @Test
    fun anAdvertStartsTheLadderOver() {
        val w = DeafWatch(4)
        quiet(w, 4)
        w.scannerRestarted()
        assertEquals(Verdict.HEARD, w.onWindow(2, false))
        assertEquals(Verdict.RESTART_SCANNER, quiet(w, 4).last())
    }

    @Test
    fun linkLiveSignals() {
        val win = 30_000L
        assertTrue(DeafWatch.linkLive(1, 0, 100_000, win))
        assertTrue(DeafWatch.linkLive(0, 80_000, 100_000, win))
        assertFalse(DeafWatch.linkLive(0, 60_000, 100_000, win))
        assertFalse(DeafWatch.linkLive(0, 0, 100_000, win))
    }
}
