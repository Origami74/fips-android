package org.fips.node.ble

/**
 * What one scan-summary window that heard **no adverts** means for the
 * deaf-scanner check in [BleRadio.logScanSummary].
 *
 * A peer we are already linked to often stops advertising: an iPhone goes
 * quiet once it has a connection, and a locked one stays quiet. Without a
 * live-link check, four such windows asked [BleLane] for a rebuild, and the
 * rebuild closed the very L2CAP channel that proved the radio works (and its
 * listener PSM with it). So a window with a live link counts as hearing: it
 * ends the empty streak, and nothing is asked.
 *
 * It does not re-arm the ask, though. As before, only a real advert clears
 * [BleRadio]'s once-per-spell flag, so a place with nothing to hear still
 * costs one rebuild, not one per link that comes and goes.
 *
 * Pure, so it is tested on the JVM.
 */
internal object DeafWatch {
    /**
     * @param emptyBefore the empty-window streak before this window
     * @param liveLinks L2CAP channels open right now
     * @param askedThisSpell the radio already asked for a rebuild this spell
     * @param deafWindows empty windows in a row that make the scanner deaf
     */
    fun silentWindow(emptyBefore: Int, liveLinks: Int, askedThisSpell: Boolean, deafWindows: Int): Silence {
        if (liveLinks > 0) return Silence(empty = 0, linked = true, askRebuild = false)
        val empty = emptyBefore + 1
        return Silence(empty = empty, linked = false, askRebuild = empty >= deafWindows && !askedThisSpell)
    }

    /**
     * @property empty the streak after this window
     * @property linked a live link made this window count as hearing
     * @property askRebuild ask [BleLane] for a lane rebuild now
     */
    data class Silence(val empty: Int, val linked: Boolean, val askRebuild: Boolean)
}
