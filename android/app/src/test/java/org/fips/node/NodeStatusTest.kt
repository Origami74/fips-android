package org.fips.node

import org.fips.node.ui.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeStatusTest {

    @Test
    fun parsesWhatTheCoreSends() {
        val s = NodeStatus.parse(
            """
            {"phase":"on","npub":"npub1abc","address":"fd12::1","uptime_s":75,"linked":1,
             "peers":[{"npub":"npub1peer","connected":true,"transport":"udp","address":"[fe80::1%3]:4871","srtt_ms":12.5},
                      {"npub":"npub1slow","connected":true,"transport":"udp","address":"","srtt_ms":40.0},
                      {"npub":"npub1new","connected":false,"transport":"udp","address":"","srtt_ms":null}],
             "peers_error":null,"saved_peers":[{"npub":"npub1saved","addr":"203.0.113.7:2121"},{"npub":"npub1alone","addr":null,"device":true,"alias":null}],
             "sharing":true,"apps":[{"uid":10123,"since_s":4,"grant":null}],"error":null}
            """,
        )
        assertEquals(NodeStatus.Phase.ON, s.phase)
        assertEquals(75L, s.uptimeS)
        assertEquals(3, s.peers.size)
        assertNull(s.peers[2].srttMs)
        assertEquals("npub1peer", s.bestPeer?.npub)
        assertEquals("203.0.113.7:2121", s.savedPeers[0].addr)
        assertNull(s.savedPeers[1].addr)
        assertEquals(listOf(false, true), s.savedPeers.map { it.device })
        assertEquals(10123, s.apps.single().uid)
        assertNull(s.error)
        assertNull(s.peersError)
    }

    /** fips relabels a peer it dialled with a short npub, so the nickname
     *  comes from the saved peer. */
    @Test
    fun aPeerGoesByItsNickname() {
        fun peer(npub: String, name: String) = NodeStatus.Peer(npub, true, "udp", "", null, name)
        val s = NodeStatus(
            savedPeers = listOf(NodeStatus.SavedPeer("npub1a", null, true, "homelab")),
            bootstrap = listOf("test-us01" to "npub1b"),
        )
        assertEquals("homelab", s.nameOf(peer("npub1a", "npub1a…")))
        assertEquals("test-us01", s.nameOf(peer("npub1b", "")))
        assertEquals("other", s.nameOf(peer("npub1c", "other")))
        assertNull(s.nameOf(peer("npub1c", "npub1c…")))
    }

    @Test
    fun anOffNodeHasNoUptime() {
        val s = NodeStatus.parse("""{"phase":"off","npub":"npub1abc","uptime_s":null,"linked":0,"sharing":false}""")
        assertEquals(NodeStatus.Phase.OFF, s.phase)
        assertNull(s.uptimeS)
        assertTrue(!s.sharing)
    }

    @Test
    fun badJsonIsAnErrorNotACrash() {
        assertNotNull(NodeStatus.parse("not json").error)
    }

    @Test
    fun formatsDurationsAndRoundTrips() {
        assertEquals("42s", Format.duration(42))
        assertEquals("3m", Format.duration(200))
        assertEquals("2h 5m", Format.duration(7_500))
        assertEquals("1d 1h", Format.duration(90_000))
        assertEquals("120 ms", Format.ms(120.4))
    }
}
