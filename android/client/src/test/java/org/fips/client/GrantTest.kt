package org.fips.client

import org.junit.Assert.assertEquals
import org.junit.Test

class GrantTest {
    @Test
    fun readsTheGrantTheNodeSends() {
        // fips_host::share::Grant::to_json
        val g = FipsNodeClient.Grant.fromJson(
            """{"npub":"npub1abc","addr":"fd12::1","block":[16384,16639],"listen":[8080]}""",
        )
        assertEquals("npub1abc", g.npub)
        assertEquals(16384..16639, g.block)
        assertEquals(listOf(8080), g.listen)
    }
}
