package org.fips.node

import java.text.Normalizer

/** A device's nickname as a name fips can use: the `myiphone` of
 *  `myiphone.fips`. */
object Nickname {
    private const val LONGEST = 40
    private val VALID = Regex("(?!-)[A-Za-z0-9-]{1,63}(?<!-)")

    /**
     * What becomes of [text]: itself when it already is a name, else its
     * letters without accents, numbers and dashes, in lower case ("My iPhone"
     * is `myiphone`). Null when nothing usable is left; a name is never made
     * up. The core numbers one that is taken ([FipsNative.freeName]).
     */
    fun make(text: String): String? {
        val t = text.trim()
        if (valid(t)) return t
        val plain = Normalizer.normalize(t, Normalizer.Form.NFKD).lowercase()
            .filter { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        return plain.trim('-').take(LONGEST).trimEnd('-').takeIf(::valid)
    }

    private fun valid(s: String) = VALID.matches(s) && !s.startsWith("npub1", ignoreCase = true)
}
