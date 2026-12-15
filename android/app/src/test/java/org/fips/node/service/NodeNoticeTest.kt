package org.fips.node.service

import org.fips.node.NodeStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class NodeNoticeTest {

    @Test
    fun aNodeStoppedWithAnErrorSaysSoAndWhy() {
        val s = NodeStatus.parse(
            """{"phase":"off","npub":"npub1abc","uptime_s":null,"linked":0,"sharing":true,
               "error":"Something went wrong, the node was stopped"}""",
        )
        val c = NodeNotice.of(s)
        assertEquals(NodeNotice.STOPPED, c.title)
        assertEquals("Something went wrong, the node was stopped", c.text)
    }

    @Test
    fun aRunningNodeWithNoPeersIsLooking() {
        val s = NodeStatus.parse("""{"phase":"on","npub":"npub1abc","uptime_s":3,"linked":0,"sharing":true}""")
        assertEquals(NodeNotice.Content(NodeNotice.ON, "Looking for peers"), NodeNotice.of(s))
    }

    @Test
    fun anOffNodeIsNeverOn() {
        val s = NodeStatus.parse("""{"phase":"off","npub":"npub1abc","uptime_s":null,"linked":0,"sharing":true}""")
        assertEquals(NodeNotice.STOPPED, NodeNotice.of(s).title)
    }
}
