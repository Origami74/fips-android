package org.fips.node.vpn

import android.content.Context
import org.fips.node.core.NativeCore

/**
 * "DNS override": resolvers on the mesh, picked by npub, that take the VPN's
 * non-`.fips` DNS instead of the network's resolvers. Off (empty) by default.
 *
 * With any set, a query no server answers is dropped, never sent to the
 * network: the core does that (`rust/src/dns_override.rs`). Only apps on the
 * VPN are covered, so it matters only while the VPN is up.
 */
object DnsOverride {
    private const val PREFS = "fips"
    private const val KEY = "dns_override"

    fun get(context: Context): List<String> =
        parse(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "").orEmpty())

    /** Keep [npubs] and hand them to the core now. */
    fun set(context: Context, npubs: List<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, npubs.joinToString(",")).apply()
        push(context)
    }

    /** Hand the kept servers to the core: at tunnel start, and on change. */
    fun push(context: Context) {
        runCatching { NativeCore.setDnsOverride(get(context).joinToString(",")) }
    }

    /**
     * The npubs in [text], in order, once each: split on commas, spaces or
     * new lines, anything not shaped like an npub left out. The core checks
     * each key again.
     */
    fun parse(text: String): List<String> =
        text.split(',', ' ', '\n', '\t')
            .map { it.trim().removePrefix("nostr:") }
            .filter { it.length == 63 && it.startsWith("npub1") }
            .distinct()
}
