package org.fips.node.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class DnsOverrideTest {
    private val a = "npub1mqelkzqp4659fws35h2wvr7z9caka5ml8qddj3ssnwaulwpxdd9sdc3esw"
    private val b = "npub10yffd020a4ag8zcy75f9pruq3rnghvvhd5hphl9s62zgp35s560qrksp9u"

    @Test
    fun keepsOrderAndDropsWhatIsNotAnNpub() {
        assertEquals(listOf(b, a), DnsOverride.parse("$b\n fd00::53, nostr:$a npub1short $b"))
    }

    @Test
    fun emptyMeansOff() {
        assertEquals(emptyList<String>(), DnsOverride.parse(""))
        assertEquals(emptyList<String>(), DnsOverride.parse(" ,\n"))
    }
}
