package org.fips.node.ble

/**
 * Decides, once per scan-summary window, whether the scanner has gone deaf.
 *
 * "Deaf" used to mean only "no adverts for [windows] windows". But a peer we
 * are already linked to often stops advertising: a locked iPhone, or any
 * iPhone once it has a connection, goes quiet. Counting that silence as
 * deafness made the lane rebuild every two minutes and tear down the very
 * link that proved the radio works. So a window with a live link counts as
 * hearing.
 *
 * The answer also says what to do about it: the first deaf spell restarts
 * only the scanner, which keeps the L2CAP listener and its PSM (a peer that
 * cached the PSM can still dial). Only a deaf spell after that asks for a full
 * lane rebuild. Pure, so it is tested on the JVM.
 */
internal class DeafWatch(private val windows: Int) {
    enum class Verdict {
        /** Adverts arrived: the scanner works. */
        HEARD,
        /** No adverts, but a link is live, so the radio is not deaf. */
        LINKED,
        /** No adverts, no link, not yet [windows] in a row (or already asked). */
        QUIET,
        /** Deaf for the first time on this radio: restart the scanner only. */
        RESTART_SCANNER,
        /** Still deaf after a scanner restart: rebuild the lane. */
        REBUILD_LANE,
    }

    var emptyWindows = 0
        private set
    private var reported = false
    private var scannerRestarts = 0

    fun onWindow(adverts: Int, linkLive: Boolean): Verdict {
        if (adverts > 0) {
            reset()
            scannerRestarts = 0
            return Verdict.HEARD
        }
        if (linkLive) {
            reset()
            return Verdict.LINKED
        }
        emptyWindows++
        if (emptyWindows < windows || reported) return Verdict.QUIET
        reported = true
        return if (scannerRestarts == 0) Verdict.RESTART_SCANNER else Verdict.REBUILD_LANE
    }

    /** The scanner was restarted: count afresh, and let one more spell ask. */
    fun scannerRestarted() {
        scannerRestarts++
        reset()
    }

    private fun reset() {
        emptyWindows = 0
        reported = false
    }

    companion object {
        /**
         * A link is live if a channel is open or a channel read landed within
         * the last window.
         */
        fun linkLive(openChannels: Int, lastRxMs: Long, nowMs: Long, windowMs: Long): Boolean =
            openChannels > 0 || (lastRxMs > 0 && nowMs - lastRxMs < windowMs)
    }
}
