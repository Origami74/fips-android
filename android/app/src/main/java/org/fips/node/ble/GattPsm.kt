package org.fips.node.ble

import java.util.UUID

/**
 * The GATT PSM fallback: when a FIPS advert carries no PSM service data, read
 * the listener PSM from a GATT characteristic instead.
 *
 * Apple's CoreBluetooth cannot put service data in an advert (a peripheral
 * advertises a local name and service UUIDs, nothing else), so an iPhone or
 * Mac listener advertises the legacy UUID-only form and serves its PSM over
 * GATT (fips `transport/ble/psm.rs`, "GATT PSM characteristic"):
 *
 * - service: the FIPS service UUID (the one the advert carries),
 * - characteristic: Apple's L2CAP PSM characteristic [CHARACTERISTIC_UUID],
 *   readable without encryption,
 * - value: the PSM as two bytes little-endian; trailing bytes are ignored.
 *
 * fips reads this at dial time. Here the core only dials a peer the radio has
 * reported with a real PSM, so the read happens when the scan first sees the
 * peer, the peer's next sighting carries the read PSM through the usual scan
 * path, and the answer is kept for [FRESH_MS] only: a restarted listener is
 * assigned a new PSM, and a failed dial at the kept PSM drops it at once.
 *
 * This class is the policy (what to read, when, what to keep). [BleRadio]
 * owns the GATT calls. Pure and clock-injected so it is unit-testable;
 * callers hold no lock, so every method is synchronized.
 */
class GattPsm(private val now: () -> Long) {
    private class Kept(val psm: Int, val atMs: Long)

    /** No read before [untilMs]; [failures] in a row so far, which the
     *  next transient backoff doubles from. */
    private class Retry(val untilMs: Long, val failures: Int)

    private val kept = HashMap<String, Kept>()
    private val inFlight = HashSet<String>()
    private val retryAfter = HashMap<String, Retry>()

    /** Peers last seen advertising the FIPS UUID with no PSM (Apple), and
     *  when: their listener is only known from a GATT read. */
    private val noAdvertPsm = HashMap<String, Long>()

    /** [addr] was just seen; [advertPsm] is the PSM its advert carried, or 0. */
    @Synchronized
    fun sighted(addr: String, advertPsm: Int) {
        if (advertPsm > 0) {
            noAdvertPsm.remove(addr)
            return
        }
        if (noAdvertPsm.size >= MAX_ENTRIES && addr !in noAdvertPsm) {
            noAdvertPsm.entries.minByOrNull { it.value }?.let { noAdvertPsm.remove(it.key) }
        }
        noAdvertPsm[addr] = now()
    }

    /**
     * Whether a dial of [addr] at [psm] should be held back: the peer
     * advertises no PSM, and [psm] is not the one read from it. The core
     * dials such a peer at its configured fallback (it learned the address
     * from an inbound link, not an advert), which can never be the port an
     * Apple listener was given, and each of those dials takes an LE
     * connection attempt away from the read that would find the real one.
     */
    @Synchronized
    fun holdDial(addr: String, psm: Int): Boolean =
        addr in noAdvertPsm && keptPsm(addr) != psm

    /** The PSM read for [addr] within [FRESH_MS], else 0. */
    @Synchronized
    fun keptPsm(addr: String): Int {
        val k = kept[addr] ?: return 0
        if (now() - k.atMs >= FRESH_MS) {
            kept.remove(addr)
            return 0
        }
        return k.psm
    }

    /**
     * Claim a GATT read of [addr] if one is due: not [linked] (it already
     * has an open channel, so there is nothing to dial), nothing fresh kept,
     * no read of it in flight, not inside a failure backoff, and fewer than
     * [MAX_IN_FLIGHT] reads running (each holds an LE connection slot).
     * A true return must be answered by [succeeded] or [failed].
     */
    @Synchronized
    fun claim(addr: String, linked: Boolean = false): Boolean {
        val t = now()
        if (linked) return false
        if (keptPsm(addr) > 0) return false
        if (addr in inFlight || inFlight.size >= MAX_IN_FLIGHT) return false
        // The entry stays after it expires: it carries the failure count.
        retryAfter[addr]?.let { if (t < it.untilMs) return false }
        prune(t)
        inFlight.add(addr)
        return true
    }

    /** A read of [addr] returned [psm] (already parsed; > 0). */
    @Synchronized
    fun succeeded(addr: String, psm: Int) {
        inFlight.remove(addr)
        if (psm <= 0) {
            backOff(addr, NO_PSM_BACKOFF_MS)
            return
        }
        retryAfter.remove(addr)
        kept[addr] = Kept(psm, now())
    }

    /**
     * A read of [addr] gave no PSM. [served] says whether the peer had the
     * FIPS service at all: a peer that has it but failed (busy, GATT 133) is
     * retried after [RETRY_BACKOFF_MS], doubled after each failure in a row
     * up to [NO_PSM_BACKOFF_MS]; one with no PSM characteristic (an old
     * UUID-only fips node) waits [NO_PSM_BACKOFF_MS] straight away.
     */
    @Synchronized
    fun failed(addr: String, served: Boolean) {
        inFlight.remove(addr)
        if (!served) return backOff(addr, NO_PSM_BACKOFF_MS)
        val n = (retryAfter[addr]?.failures ?: 0) + 1
        // 15 s, 30 s, 1 min, 2 min, 4 min, then 5 min; shl capped so it can't overflow.
        val ms = (RETRY_BACKOFF_MS shl (n - 1).coerceAtMost(16)).coerceAtMost(NO_PSM_BACKOFF_MS)
        backOff(addr, ms, n)
    }

    /** A dial of [addr] at [psm] failed: forget a kept PSM that matches it,
     *  so the next scan reads again instead of re-reporting a dead port. */
    @Synchronized
    fun dialFailed(addr: String, psm: Int) {
        if (kept[addr]?.psm == psm) kept.remove(addr)
    }

    @Synchronized
    fun clear() {
        kept.clear()
        inFlight.clear()
        retryAfter.clear()
        noAdvertPsm.clear()
    }

    private fun backOff(addr: String, ms: Long, failures: Int = retryAfter[addr]?.failures ?: 0) {
        retryAfter[addr] = Retry(now() + ms, failures)
    }

    /** Bound the maps: a busy place shows many rotating addresses. */
    private fun prune(t: Long) {
        if (kept.size >= MAX_ENTRIES) kept.entries.removeIf { t - it.value.atMs >= FRESH_MS }
        if (retryAfter.size >= MAX_ENTRIES) retryAfter.entries.removeIf { t >= it.value.untilMs }
        if (kept.size >= MAX_ENTRIES) kept.entries.minByOrNull { it.value.atMs }?.let { kept.remove(it.key) }
        if (retryAfter.size >= MAX_ENTRIES) retryAfter.entries.minByOrNull { it.value.untilMs }?.let { retryAfter.remove(it.key) }
    }

    companion object {
        /** Apple's L2CAP PSM characteristic (CBUUIDL2CAPPSMCharacteristicString). */
        val CHARACTERISTIC_UUID: UUID = UUID.fromString("ABDD3056-28FA-441D-A470-55A75A52553A")

        /** How long a read PSM is reported without asking again. Short: the
         *  scan keeps seeing the peer, and a restarted listener moves port. */
        const val FRESH_MS = 60_000L

        /** After the first failed read of a peer that serves the FIPS
         *  service; doubled after each further failure in a row. */
        const val RETRY_BACKOFF_MS = 15_000L

        /** After a peer with no PSM characteristic (or a zero PSM). */
        const val NO_PSM_BACKOFF_MS = 5 * 60_000L

        /** Concurrent reads; each holds an LE connection slot. */
        const val MAX_IN_FLIGHT = 2

        const val MAX_ENTRIES = 256

        /** Give up on a read that has not answered by now. */
        const val READ_TIMEOUT_MS = 8_000L

        /** The PSM in a characteristic value: two bytes little-endian,
         *  trailing bytes ignored; 0 when absent, short or zero. */
        fun parse(value: ByteArray?): Int {
            if (value == null || value.size < 2) return 0
            return (value[0].toInt() and 0xFF) or ((value[1].toInt() and 0xFF) shl 8)
        }
    }
}
