package org.fips.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NicknameTest {

    @Test
    fun aNameThatWorksIsKeptAsTyped() {
        assertEquals("HomeLab-2", Nickname.make(" HomeLab-2 "))
        assertEquals("a", Nickname.make("a"))
        assertEquals("a".repeat(63), Nickname.make("a".repeat(63)))
    }

    @Test
    fun aNameIsMadeOfWhatIsUsable() {
        assertEquals("myiphone", Nickname.make("My iPhone"))
        assertEquals("cafelaptop", Nickname.make("Café laptop"))
        assertEquals("fipsnode", Nickname.make("fips.node"))
        assertEquals("tv", Nickname.make("- TV -"))
        assertEquals("a".repeat(40), Nickname.make("a".repeat(70)))
        assertEquals("a".repeat(39), Nickname.make("a".repeat(39) + "- b"))
    }

    @Test
    fun noNameIsMadeUp() {
        assertNull(Nickname.make(""))
        assertNull(Nickname.make("  "))
        assertNull(Nickname.make("—!—"))
        assertNull(Nickname.make("電話"))
        // fips reads these as a key, not a name.
        assertNull(Nickname.make("npub1abc"))
        assertNull(Nickname.make("NPUB1 abc"))
    }
}
