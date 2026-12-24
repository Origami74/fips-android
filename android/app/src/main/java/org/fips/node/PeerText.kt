package org.fips.node

import java.net.URLDecoder

/**
 * A device as pasted or scanned: its npub, and the address if the text
 * carries one. Read from:
 *
 * - `npub1…`, as this app and `fipsctl show status` give it;
 * - `nostr:npub1…`, as Nostr apps put it in a QR code;
 * - `fips:npub1…?udp=192.168.1.20:2121`, as the FIPS Node apps show it. The
 *   first `udp` is taken, anything else in the query is left out.
 *
 * Only takes the text apart. The core checks the npub and the address when
 * the device is added.
 */
data class PeerText(val npub: String, val addr: String = "") {
    companion object {
        private val NPUB = Regex("npub1[0-9a-z]{58}")

        /** Null when [text] holds no npub in one of those forms. */
        fun parse(text: String): PeerText? {
            val t = text.trim()
            val scheme = t.substringBefore(':', "").lowercase()
            val rest = when (scheme) {
                "" -> t
                "nostr", "fips" -> t.substringAfter(':').removePrefix("//")
                else -> return null
            }
            val npub = rest.substringBefore('?').trimEnd('/').lowercase()
            if (!NPUB.matches(npub)) return null
            val udp = rest.substringAfter('?', "").split('&')
                .takeIf { scheme == "fips" }
                ?.firstOrNull { it.startsWith("udp=") }?.removePrefix("udp=")
            return PeerText(npub, udp?.let(::decode).orEmpty())
        }

        /** Percent-decoded; a `+` stays one. Empty when it is malformed. */
        private fun decode(s: String): String =
            runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault("").trim()
    }
}
