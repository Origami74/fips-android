package org.fips.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PeerTextTest {
    private val npub = "npub1qmc3cvfz0yu2hx96nq3gp55zdan2qclealn7xshgr448d3nh6lks7zel98"

    @Test
    fun readsAnNpubAlone() {
        assertEquals(PeerText(npub), PeerText.parse(npub))
        assertEquals(PeerText(npub), PeerText.parse("  $npub\n"))
        assertEquals(PeerText(npub), PeerText.parse(npub.uppercase()))
        assertEquals(PeerText(npub), PeerText.parse("nostr:$npub"))
        assertEquals(PeerText(npub), PeerText.parse("fips://$npub/"))
    }

    @Test
    fun takesTheFirstAddressOfAFipsLink() {
        assertEquals(
            PeerText(npub, "192.168.1.20:2121"),
            PeerText.parse("fips:$npub?name=Home%20Mac&udp=192.168.1.20:2121&udp=10.0.0.4:2121"),
        )
        assertEquals(PeerText(npub, "[fd12::1]:2121"), PeerText.parse("fips:$npub?udp=%5Bfd12%3A%3A1%5D%3A2121"))
        assertEquals(PeerText(npub), PeerText.parse("fips:$npub?name=Mac"))
        assertEquals(PeerText(npub), PeerText.parse("fips:$npub?udp=%zz"))
        assertEquals("only a FIPS link carries one", PeerText(npub), PeerText.parse("nostr:$npub?udp=192.168.1.20:2121"))
    }

    @Test
    fun anythingElseIsNoDevice() {
        listOf(
            "", "hello", "npub1", npub.dropLast(1), "$npub $npub", "https://example.org/$npub",
            "nsec1qmc3cvfz0yu2hx96nq3gp55zdan2qclealn7xshgr448d3nh6lks7zel98",
        ).forEach { assertNull(it, PeerText.parse(it)) }
    }
}
