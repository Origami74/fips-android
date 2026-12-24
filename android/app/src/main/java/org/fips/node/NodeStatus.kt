package org.fips.node

import org.json.JSONObject

/** The node as the UI shows it: parsed from [FipsNative.status]. */
data class NodeStatus(
    val phase: Phase = Phase.OFF,
    val npub: String? = null,
    val address: String? = null,
    val uptimeS: Long? = null,
    val linked: Int = 0,
    val peers: List<Peer> = emptyList(),
    val peersError: String? = null,
    val savedPeers: List<SavedPeer> = emptyList(),
    /** The public nodes this phone links to by default (name, npub). */
    val bootstrap: List<Pair<String, String>> = emptyList(),
    val sharing: Boolean = true,
    /** The Wi-Fi Aware lane's sockets: slot *i* is at `awarePort + i`. */
    val awarePort: Int = 4872,
    val awareSlots: Int = 4,
    val apps: List<App> = emptyList(),
    val error: String? = null,
) {
    enum class Phase { OFF, STARTING, ON, STOPPING }

    data class Peer(
        val npub: String,
        val connected: Boolean,
        val transport: String,
        val address: String,
        val srttMs: Double?,
        /** fips's own label for the peer (often a shortened npub). */
        val name: String = "",
        /** Epoch ms; 0 when never. */
        val lastSeenMs: Long = 0,
        val authenticatedAtMs: Long = 0,
        /** Every path fips holds to the peer. Empty until probed. */
        val paths: List<Path> = emptyList(),
    )

    /** One transport fips holds to a peer, with its link numbers. */
    data class Path(
        /** "udp", "tcp", "ble", "usb". */
        val transport: String,
        /** The transport instance: "lan", "public", "aware0"…, or empty. */
        val instance: String,
        /** "probing", "live", "suspect", "dead". */
        val state: String,
        val active: Boolean,
        /** "normal" or "backup". */
        val role: String,
        val minRttMs: Long?,
        val rttSamples: Int,
        val etx: Double,
        /** Lower is better; null until measured. */
        val score: Double?,
    ) {
        /** The lane as the app names it: "lan", "aware", "ble", "usb", "internet". */
        val lane: String get() = when {
            transport == "ble" -> "ble"
            transport == "usb" -> "usb"
            instance.startsWith("aware") -> "aware"
            transport == "udp" && instance == "lan" -> "lan"
            else -> "internet"
        }
    }

    /** A device the user added. [addr] is null when they gave only its npub.
     *  [device] is false for one that may not open connections to this phone:
     *  a public node, or one saved before adding meant that. [alias] is its
     *  nickname. */
    data class SavedPeer(val npub: String, val addr: String?, val device: Boolean, val alias: String? = null)

    data class App(val uid: Int, val sinceS: Long)

    val on: Boolean get() = phase == Phase.ON
    val changing: Boolean get() = phase == Phase.STARTING || phase == Phase.STOPPING

    /** The fastest connected peer, by round trip. */
    val bestPeer: Peer? get() = peers.filter { it.connected && it.srttMs != null }.minByOrNull { it.srttMs!! }

    /** What to call a linked peer: the nickname the user gave it, a public
     *  node's name, or fips's own label. Null when that is only its npub. */
    fun nameOf(p: Peer): String? = savedPeers.firstOrNull { it.npub == p.npub }?.alias
        ?: bootstrap.firstOrNull { it.second == p.npub }?.first
        ?: p.name.takeIf { it.isNotEmpty() && !it.startsWith("npub") }

    companion object {
        fun parse(json: String): NodeStatus = runCatching {
            val o = JSONObject(json)
            NodeStatus(
                phase = when (o.optString("phase")) {
                    "on" -> Phase.ON
                    "starting" -> Phase.STARTING
                    "stopping" -> Phase.STOPPING
                    else -> Phase.OFF
                },
                npub = o.optStringOrNull("npub"),
                address = o.optStringOrNull("address"),
                uptimeS = if (o.isNull("uptime_s")) null else o.optLong("uptime_s"),
                linked = o.optInt("linked"),
                peers = o.optJSONArray("peers")?.let { a ->
                    List(a.length()) { i ->
                        val p = a.getJSONObject(i)
                        Peer(
                            npub = p.optString("npub"),
                            connected = p.optBoolean("connected"),
                            transport = p.optString("transport"),
                            address = p.optString("address"),
                            srttMs = if (p.isNull("srtt_ms")) null else p.optDouble("srtt_ms"),
                            name = p.optString("name"),
                            lastSeenMs = p.optLong("last_seen_ms"),
                            authenticatedAtMs = p.optLong("authenticated_at_ms"),
                            paths = p.optJSONArray("paths")?.let { pa ->
                                List(pa.length()) { j ->
                                    val x = pa.getJSONObject(j)
                                    Path(
                                        transport = x.optString("transport"),
                                        instance = x.optString("instance"),
                                        state = x.optString("state"),
                                        active = x.optBoolean("active"),
                                        role = x.optString("role"),
                                        minRttMs = if (x.isNull("min_rtt_ms")) null else x.optLong("min_rtt_ms"),
                                        rttSamples = x.optInt("rtt_samples"),
                                        etx = x.optDouble("etx", 0.0),
                                        score = if (x.isNull("score")) null else x.optDouble("score"),
                                    )
                                }
                            } ?: emptyList(),
                        )
                    }
                } ?: emptyList(),
                peersError = o.optStringOrNull("peers_error"),
                savedPeers = o.optJSONArray("saved_peers")?.let { a ->
                    List(a.length()) { i ->
                        val p = a.getJSONObject(i)
                        SavedPeer(p.optString("npub"), p.optStringOrNull("addr"), p.optBoolean("device"), p.optStringOrNull("alias"))
                    }
                } ?: emptyList(),
                bootstrap = o.optJSONArray("bootstrap")?.let { a ->
                    List(a.length()) { i ->
                        val p = a.getJSONObject(i)
                        p.optString("name") to p.optString("npub")
                    }
                } ?: emptyList(),
                sharing = o.optBoolean("sharing", true),
                awarePort = o.optInt("aware_port", 4872),
                awareSlots = o.optInt("aware_slots", 4),
                apps = o.optJSONArray("apps")?.let { a ->
                    List(a.length()) { i ->
                        val p = a.getJSONObject(i)
                        App(p.optInt("uid"), p.optLong("since_s"))
                    }
                } ?: emptyList(),
                error = o.optStringOrNull("error"),
            )
        }.getOrElse { NodeStatus(error = "unreadable status: ${it.message}") }

        /** `npub1abcd…wxyz`. */
        fun short(npub: String): String =
            if (npub.length > 20) npub.take(10) + "…" + npub.takeLast(6) else npub

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    }
}
