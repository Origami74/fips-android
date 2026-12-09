package org.fips.node.aware

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.fips.node.FipsNative
import java.net.Inet6Address
import java.util.concurrent.ConcurrentHashMap

/**
 * The Wi-Fi Aware (NAN) radio, ported from Myco's `AwareRadio`.
 *
 * Control plane only: it discovers peers, brings up a data path (NDP) to
 * each, pins one of the node's UDP sockets to it, and hands the peer to the
 * node ([FipsNative.peerFound] as `udp/aware<slot>`). The bytes ride that UDP
 * socket over the `aware_dataN` interface; this class never touches one.
 *
 * Wire-compatible with Myco, so the two apps find each other: same service
 * name, the same open publish/subscribe with no service-specific info, the
 * same identity message, and the same ports.
 *
 * # One socket per peer
 *
 * Each NDP is its own [Network] with its own routing table, and a socket can
 * be marked for one network only. So the node binds `aware0`…`aware3` on
 * 4872–4875, and each peer gets a slot ([slotPool]) whose socket is pinned to
 * its data path ([pins]). The pool is capped at what the chipset says it can
 * carry ([AwareCapability]).
 *
 * # Flow, per peer
 *
 *  1. publish + subscribe [SERVICE_NAME] (symmetric, no group owner).
 *  2. on a subscribe match, exchange identities over `sendMessage`:
 *     `"<npub>|<port>"`, the port being the one *this* side's slot for that
 *     peer listens on. No identity is in the advert itself.
 *  3. the smaller-npub side initiates the NDP on its subscribe session; the
 *     larger responds on its publish session. An NDP needs both.
 *  4. read the peer's scoped link-local IPv6 from [WifiAwareNetworkInfo],
 *     pin the slot's socket, and push `"[fe80::x%ifindex]:port"`.
 *
 * The port is per peer: each side dials the port the *other* named. A peer
 * discovered before its identity is known is told the base port (slot 0), so
 * two phones need no correction; a third learns its port one message later.
 * An identity with no port is a Myco build from before the pool, which listens
 * on [LEGACY_UDP_PORT].
 *
 * The NDP is open (no PSK): fips authenticates with Noise IK.
 */
internal class AwareRadio(
    private val context: Context,
    /** This node's npub: sent in the identity exchange, and the tiebreaker. */
    private val ownNpub: String,
) {
    private val manager: WifiAwareManager? =
        context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
    private val connectivity =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val thread = HandlerThread("fips-aware").apply { start() }
    private val handler = Handler(thread.looper)

    /** One pin per UDP instance the node binds: pin *i* holds `aware<i>`. */
    private val pins: List<UdpSocketPin> = List(INSTANCES) { UdpSocketPin(instanceFor(it), handler, TAG) }

    /** Which socket carries which peer. Sized on each attach. */
    private val slotPool = AwareSlotPool(INSTANCES)

    private var session: WifiAwareSession? = null
    private var publishSession: PublishDiscoverySession? = null
    private var subscribeSession: SubscribeDiscoverySession? = null

    /** Peers we have exchanged identities with, by (session-scoped) handle. */
    private val peerIdentities = ConcurrentHashMap<PeerHandle, AwarePeer>()

    /** Live NDP requests by npub; also the one-outstanding-request lock
     *  ([ConcurrentHashMap.putIfAbsent]). */
    private val ndpCallbacks = ConcurrentHashMap<String, ConnectivityManager.NetworkCallback>()

    /** The discovery handle each outstanding request was made against. A peer
     *  that restarts comes back under a new handle; a request against the old
     *  one can never complete and must not block the new. */
    private val requestedWith = ConcurrentHashMap<String, PeerHandle>()

    /** A queued rediscovery, see [scheduleRediscovery]. */
    private var rediscovery: Runnable? = null

    /** Peers given up on, waiting for rediscovery. */
    private val givenUp: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What a peer's NDP would be re-requested against, kept after the NDP
     *  drops so recovery does not wait for rediscovery. */
    private val ndpTargets = ConcurrentHashMap<String, NdpTarget>()

    /** Peers whose NDP is up right now. */
    private val liveNdps: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Each peer's scoped link-local IPv6, kept so the address can be
     *  re-formatted if the peer later names another port. */
    private val peerAddrs = ConcurrentHashMap<String, Inet6Address>()

    /** The port we last told each peer, and the port each peer last named:
     *  together they decide whether an identity is worth answering. */
    private val announcedPorts = ConcurrentHashMap<String, Int>()
    private val heardPorts = ConcurrentHashMap<String, Int>()

    /** Per-peer NDP retry state. Mutated on [handler] only. */
    private val retries = ConcurrentHashMap<String, NdpRetry>()

    @Volatile
    private var running = false

    private var availabilityReceiver: BroadcastReceiver? = null

    /**
     * Start the lane. Attaches now if Aware is available, otherwise when
     * [WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED] says it is (Wi-Fi
     * turned on, say: an app cannot turn Wi-Fi on itself since API 29).
     */
    fun start() {
        handler.post {
            if (running) return@post
            val mgr = manager ?: run {
                Log.w(TAG, "no Wi-Fi Aware service")
                return@post
            }
            running = true
            pins.forEach { it.start() }
            registerAvailability(mgr)
            if (mgr.isAvailable) {
                attach(mgr)
            } else {
                Log.i(TAG, "Aware not available yet (is Wi-Fi on?); waiting for it")
            }
        }
    }

    /** Consecutive attach failures, for the backoff; reset on attach. */
    private var attachFailures = 0
    private var attachNotBefore = 0L
    private var attachScheduled = false

    /**
     * Attach, unless a recent failure says to wait.
     *
     * A failed attach broadcasts a state change that reads as "available",
     * which used to trigger the next attach at once: eleven thousand in ninety
     * seconds, until system_server ran out of binder proxies and killed the
     * process. Each failure now doubles the wait, from [ATTACH_BACKOFF_MIN_MS]
     * to [ATTACH_BACKOFF_MAX_MS], and a broadcast inside the wait schedules
     * one attach for its end.
     */
    private fun attach(mgr: WifiAwareManager) {
        if (session != null) return
        val now = SystemClock.uptimeMillis()
        if (now < attachNotBefore) {
            if (!attachScheduled) {
                attachScheduled = true
                handler.postDelayed({
                    attachScheduled = false
                    if (running && session == null && mgr.isAvailable) attach(mgr)
                }, attachNotBefore - now)
            }
            return
        }
        try {
            mgr.attach(object : AttachCallback() {
                override fun onAttached(s: WifiAwareSession) {
                    if (!running) { s.close(); return }
                    attachFailures = 0
                    session = s
                    // Readable now that Wi-Fi is on (null before API 33).
                    val paths = AwareCapability.supportedDataPaths(context)
                    slotPool.size = minOf(INSTANCES, paths ?: INSTANCES)
                    startPublish(s)
                    startSubscribe(s)
                    Log.i(TAG, "Aware attached (${slotPool.size} slots)")
                }

                override fun onAttachFailed() {
                    attachFailures++
                    val wait = (ATTACH_BACKOFF_MIN_MS shl (attachFailures - 1).coerceAtMost(6))
                        .coerceAtMost(ATTACH_BACKOFF_MAX_MS)
                    attachNotBefore = SystemClock.uptimeMillis() + wait
                    if (attachFailures <= 3 || wait == ATTACH_BACKOFF_MAX_MS && attachFailures % 10 == 0) {
                        Log.e(TAG, "Aware attach failed (attempt $attachFailures); next in ${wait}ms")
                    }
                }
            }, handler)
        } catch (e: SecurityException) {
            onPermissionDenied("attach", e)
        }
    }

    /**
     * The platform refused an Aware call for lack of NEARBY_WIFI_DEVICES /
     * location, even after our own check passed (GrapheneOS and secondary
     * users enforce differently). Uncaught on this thread it would kill the
     * process; stop the lane instead.
     */
    private fun onPermissionDenied(where: String, e: SecurityException) {
        Log.e(TAG, "Aware $where denied by the platform (nearby/location permission)", e)
        stop()
    }

    private fun registerAvailability(mgr: WifiAwareManager) {
        if (availabilityReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (!running) return
                if (mgr.isAvailable) {
                    if (session == null) {
                        Log.i(TAG, "Aware became available; attaching")
                        attach(mgr)
                    }
                } else if (session != null) {
                    Log.i(TAG, "Aware became unavailable; dropping sessions")
                    closeSessions()
                }
            }
        }
        availabilityReceiver = receiver
        // On the radio's thread, like every other callback.
        context.registerReceiver(
            receiver,
            IntentFilter(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED),
            null,
            handler,
        )
    }

    /** Drop NDPs, discovery and the attach, but keep the availability watch
     *  so the lane re-attaches when Aware comes back. */
    private fun closeSessions() {
        for ((_, cb) in ndpCallbacks) runCatching { connectivity.unregisterNetworkCallback(cb) }
        ndpCallbacks.clear()
        requestedWith.clear()
        rediscovery?.let { handler.removeCallbacks(it) }
        rediscovery = null
        givenUp.clear()
        for ((_, st) in retries) st.pending?.let { handler.removeCallbacks(it) }
        retries.clear()
        liveNdps.clear()
        ndpTargets.clear()
        peerIdentities.clear()
        peerAddrs.clear()
        announcedPorts.clear()
        heardPorts.clear()
        slotPool.clear()
        runCatching { publishSession?.close() }
        runCatching { subscribeSession?.close() }
        runCatching { session?.close() }
        publishSession = null
        subscribeSession = null
        session = null
        // A dropped NDP is not told to the node: the UDP transport is
        // connectionless, and the node's own liveness check ends a dead link
        // (a control-socket disconnect would also drop the peer's other lanes).
    }

    /** Stop the lane and end the radio's thread. Any thread. */
    fun shutdown() {
        handler.post {
            stop()
            thread.quitSafely()
        }
    }

    /** Handler thread only. */
    private fun stop() {
        running = false
        availabilityReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        availabilityReceiver = null
        closeSessions()
        // Releases our hold on the fd numbers only; the node's sockets, and
        // their marks, are untouched. A stale mark is harmless.
        pins.forEach { it.stop() }
    }

    private fun startPublish(s: WifiAwareSession) {
        // No service-specific info: the advert carries no identity.
        val config = PublishConfig.Builder().setServiceName(SERVICE_NAME).build()
        try {
            publish(s, config)
        } catch (e: SecurityException) {
            onPermissionDenied("publish", e)
        }
    }

    private fun publish(s: WifiAwareSession, config: PublishConfig) {
        s.publish(config, object : DiscoverySessionCallback() {
            override fun onPublishStarted(session: PublishDiscoverySession) {
                Log.i(TAG, "publish started")
                publishSession = session
            }

            // A subscriber introduced itself. Give it a slot, tell it the
            // slot's port, and request the data path if we initiate for this
            // pair (on the publish side: we have the larger npub).
            override fun onMessageReceived(peer: PeerHandle, message: ByteArray) {
                val remote = parsePeer(message) ?: return
                Log.i(TAG, "identity from ${short(remote.npub)} (publish side)")
                peerIdentities[peer] = remote
                onPeerIdentity(publishSession, peer, remote, initiate = ownNpub > remote.npub)
            }

            override fun onMessageSendFailed(messageId: Int) {
                Log.w(TAG, "an Aware message to a peer was not delivered (publish side, id $messageId)")
            }
        }, handler)
    }

    private fun startSubscribe(s: WifiAwareSession) {
        val config = SubscribeConfig.Builder().setServiceName(SERVICE_NAME).build()
        try {
            subscribe(s, config)
        } catch (e: SecurityException) {
            onPermissionDenied("subscribe", e)
        }
    }

    private fun subscribe(s: WifiAwareSession, config: SubscribeConfig) {
        s.subscribe(config, object : DiscoverySessionCallback() {
            override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                Log.i(TAG, "subscribe started")
                subscribeSession = session
            }

            // We found a publisher. Introduce ourselves at the base port
            // (slot 0): the match names no one, so no slot yet. Corrected one
            // message later if the peer gets another slot.
            override fun onServiceDiscovered(
                peer: PeerHandle,
                serviceSpecificInfo: ByteArray?,
                matchFilter: MutableList<ByteArray>?,
            ) {
                Log.i(TAG, "discovered a peer; sending our identity")
                subscribeSession?.sendMessage(peer, MSG_ID_NPUB, identityPayload(BASE_PORT))
            }

            // The publisher replied with its identity. Initiate if we have
            // the smaller npub.
            override fun onMessageReceived(peer: PeerHandle, message: ByteArray) {
                val remote = parsePeer(message) ?: return
                Log.i(TAG, "identity from ${short(remote.npub)} (subscribe side)")
                peerIdentities[peer] = remote
                onPeerIdentity(subscribeSession, peer, remote, initiate = ownNpub < remote.npub)
            }

            override fun onMessageSendFailed(messageId: Int) {
                Log.w(TAG, "an Aware message to a peer was not delivered (subscribe side, id $messageId)")
            }
        }, handler)
    }

    /**
     * A peer said who it is on `session`: give it a slot, tell it the slot's
     * port, note the port it named, and request its data path if we are the
     * side that requests. A full pool gets silence, not the base port, whose
     * socket is pinned for somebody else; the peer retries when a slot frees.
     */
    private fun onPeerIdentity(
        session: DiscoverySession?,
        peer: PeerHandle,
        remote: AwarePeer,
        initiate: Boolean,
    ) {
        val slot = slotPool.acquire(remote.npub)
        if (slot == null) {
            Log.i(TAG, "no free Aware slot for ${short(remote.npub)} (${slotPool.inUse()}/${slotPool.size} held); not answering")
            return
        }
        announceSlot(remote.npub, slot, remote.port, session, peer)
        updatePeerPort(remote)
        if (initiate) {
            Log.i(TAG, "initiator for ${short(remote.npub)}; requesting NDP")
            requestDataPath(session, peer, remote)
        }
    }

    /**
     * Tell `npub` the port to dial us on, **only when something changed**:
     * our port (first contact, or a moved slot) or theirs (a peer that
     * restarted and is introducing itself at the base port again). Both sides
     * answer an identity, so an unconditional reply would echo forever.
     * `peerPort` is null when re-announcing outside the exchange.
     */
    private fun announceSlot(
        npub: String,
        slot: Int,
        peerPort: Int?,
        session: DiscoverySession?,
        peer: PeerHandle,
    ) {
        val ours = portForSlot(slot)
        val oursChanged = announcedPorts.put(npub, ours) != ours
        val theirsChanged = peerPort != null && heardPorts.put(npub, peerPort) != peerPort
        if (!oursChanged && !theirsChanged) return
        Log.i(TAG, "telling ${short(npub)} to dial us on $ours (slot $slot)")
        session?.sendMessage(peer, MSG_ID_NPUB, identityPayload(ours))
    }

    /**
     * The peer named another port than the one we dial it at, after its data
     * path came up. Re-announce: the core suppresses repeats by
     * `(npub, address)` only, so a new port gets through and refreshes the
     * peer's path.
     */
    private fun updatePeerPort(remote: AwarePeer) {
        val target = ndpTargets[remote.npub] ?: return // not requested yet; the request will use it
        if (target.port == remote.port) return
        ndpTargets[remote.npub] = NdpTarget(target.session, target.peer, remote.port)
        val slot = slotPool.slotOf(remote.npub) ?: return
        val addr = peerAddrs[remote.npub]?.let { formatPeerAddr(it, remote.port) } ?: return
        Log.i(TAG, "${short(remote.npub)} moved to port ${remote.port}; re-announcing at $addr")
        FipsNative.peerFound(remote.npub, addr, transportFor(slot))
    }

    private fun portForSlot(slot: Int): Int = BASE_PORT + slot

    /** `"<npub>|<port>"`, the port being the one the addressed peer should
     *  dial. Unchanged since before the pool, so older Myco builds parse it. */
    private fun identityPayload(dialPort: Int): ByteArray =
        "$ownNpub$FIELD_SEP$dialPort".toByteArray()

    /**
     * Parse `"<npub>|<port>"` (UTF-8). A bare npub is a Myco build from before
     * the Aware lane had its own socket: dialled at [LEGACY_UDP_PORT].
     * Anything else is ignored rather than dialled at a guess, since an NDP to
     * a peer we cannot reach holds a scarce data path for ~35 s.
     */
    private fun parsePeer(message: ByteArray): AwarePeer? {
        val text = message.toString(Charsets.UTF_8)
        val sep = text.indexOf(FIELD_SEP)
        val npub = if (sep < 0) text else text.substring(0, sep)
        if (!NPUB_RE.matches(npub)) {
            Log.w(TAG, "ignoring malformed identity payload (${message.size} bytes)")
            return null
        }
        if (sep < 0) {
            Log.i(TAG, "${short(npub)} advertised no port (legacy build); dialling $LEGACY_UDP_PORT")
            return AwarePeer(npub, LEGACY_UDP_PORT)
        }
        val peerPort = text.substring(sep + 1).toIntOrNull()
        if (peerPort == null || peerPort !in 1..65535) {
            Log.w(TAG, "ignoring identity from ${short(npub)}: bad port field")
            return null
        }
        return AwarePeer(npub, peerPort)
    }

    /**
     * Request an open NDP toward `peer` on `session`. Both ends request
     * (initiator on subscribe, responder on publish); both then see
     * `onCapabilitiesChanged` and push the peer, and fips's cross-connection
     * resolution keeps one session. Returns whether a request went out.
     */
    private fun requestDataPath(
        session: DiscoverySession?,
        peer: PeerHandle,
        remote: AwarePeer,
        isRetry: Boolean = false,
    ): Boolean {
        val sess = session ?: return false
        val peerNpub = remote.npub
        ndpTargets[peerNpub] = NdpTarget(sess, peer, remote.port)
        givenUp.remove(peerNpub)
        if (isRetry) cancelPendingRetry(peerNpub) else clearRetry(peerNpub)
        // A socket first: a data path with no socket of ours pinned to it
        // carries nothing. Also where a retry gets its slot back.
        val slot = slotPool.acquire(peerNpub)
        if (slot == null) {
            Log.i(TAG, "not requesting NDP to ${short(peerNpub)}: all ${slotPool.size} Aware slots in use (${logResources()})")
            deferNdpRetry(peerNpub)
            return false
        }
        // The slot may differ from the one this peer was told; re-announce
        // before the data path can come up under a stale port.
        announceSlot(peerNpub, slot, peerPort = null, session = sess, peer = peer)
        dataPathBlockedBy()?.let { why ->
            Log.i(TAG, "not requesting NDP to ${short(peerNpub)}: $why (${logResources()})")
            deferNdpRetry(peerNpub)
            return false
        }
        // Open NDP: no security setter. Noise IK is the trust layer.
        val specifier = WifiAwareNetworkSpecifier.Builder(sess, peer).build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(specifier)
            .build()

        // So onUnavailable can tell an instant refusal from a timeout.
        var requestedAt = SystemClock.elapsedRealtime()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
                val ipv6 = info.peerIpv6Addr ?: return
                // The port the peer last named: a corrected identity can
                // overtake the data path it belongs to.
                val dialPort = ndpTargets[peerNpub]?.port ?: remote.port
                val addr = formatPeerAddr(ipv6, dialPort) ?: return
                val held = slotPool.slotOf(peerNpub) ?: run {
                    Log.w(TAG, "NDP up to ${short(peerNpub)} with no slot held; not announcing")
                    return
                }
                Log.i(TAG, "Aware NDP up to ${short(peerNpub)} at $addr (slot $held)")
                liveNdps.add(peerNpub)
                givenUp.remove(peerNpub)
                peerAddrs[peerNpub] = ipv6
                // The link is good: a fresh retry budget.
                if (retries.containsKey(peerNpub)) clearRetry(peerNpub)
                // Pin BEFORE announcing: the node dials as soon as it is told,
                // and a dial from an unpinned socket goes nowhere. Repeats for
                // the life of the NDP; re-pinning is idempotent.
                pins[held].bindTo(network)
                FipsNative.peerFound(peerNpub, addr, transportFor(held))
            }

            // Re-request ourselves rather than wait minutes for rediscovery;
            // see [scheduleNdpRetry].
            override fun onLost(network: Network) {
                Log.i(TAG, "Aware NDP lost to ${short(peerNpub)}")
                slotPool.slotOf(peerNpub)?.let { pins[it].clearTarget(network) }
                releaseNdp(peerNpub)
                scheduleNdpRetry(peerNpub, "NDP lost")
            }

            // Two failures land here. A refusal comes back in milliseconds
            // (no `aware_data` interface free) and says nothing about the
            // peer: deferred, not counted. A negotiation that ran the full
            // [NDP_TIMEOUT_MS] does, and costs a retry.
            override fun onUnavailable() {
                val elapsed = SystemClock.elapsedRealtime() - requestedAt
                releaseNdp(peerNpub)
                if (elapsed < NDP_REFUSAL_MS) {
                    Log.w(TAG, "NDP to ${short(peerNpub)} refused after ${elapsed}ms: no data-path interface free (${logResources()})")
                    deferNdpRetry(peerNpub, refundAttempt = true)
                } else {
                    Log.w(TAG, "Aware NDP request to ${short(peerNpub)} gave up after ${elapsed}ms (${logResources()})")
                    scheduleNdpRetry(peerNpub, "request unavailable")
                }
            }
        }
        // A request still running against the peer's old handle (it
        // restarted) can never complete: drop it rather than wait it out.
        val stale = requestedWith[peerNpub]?.takeIf { it != peer }
        if (stale != null) {
            ndpCallbacks.remove(peerNpub)?.let {
                Log.i(TAG, "${short(peerNpub)} is back under a new handle; dropping the request to the old one")
                runCatching { connectivity.unregisterNetworkCallback(it) }
            }
            // Unregistered, the old callback never sees onLost.
            liveNdps.remove(peerNpub)
        }
        if (ndpCallbacks.putIfAbsent(peerNpub, callback) != null) {
            Log.d(TAG, "NDP request to ${short(peerNpub)} already outstanding; not re-requesting")
            return false
        }
        requestedWith[peerNpub] = peer
        Log.i(TAG, "requesting NDP to ${short(peerNpub)} (dial port ${remote.port}, ${logResources()})")
        requestedAt = SystemClock.elapsedRealtime()
        // Timed: a stuck negotiation calls onUnavailable and releases its
        // data path instead of leaking it. Callbacks on our thread, where the
        // pins and the retry state live.
        try {
            connectivity.requestNetwork(request, callback, handler, NDP_TIMEOUT_MS)
        } catch (e: SecurityException) {
            // A missing permission must not take the whole app down.
            Log.e(TAG, "NDP request to ${short(peerNpub)} refused", e)
            ndpCallbacks.remove(peerNpub)
            requestedWith.remove(peerNpub)
            return false
        }
        return true
    }

    /**
     * Queue a re-request of `peerNpub`'s NDP after a loss or a failed request:
     * backoff from [NDP_RETRY_BASE_MS] doubling to [NDP_RETRY_MAX_MS], give up
     * after [MAX_NDP_RETRIES] and fall back to rediscovery, one outstanding
     * request per peer. Handler thread only.
     */
    private fun scheduleNdpRetry(peerNpub: String, why: String) {
        if (!running) return
        if (ndpTargets[peerNpub] == null) return
        if (ndpCallbacks.containsKey(peerNpub)) return
        val state = retries.getOrPut(peerNpub) { NdpRetry() }
        if (state.pending != null) return
        if (state.attempts >= MAX_NDP_RETRIES) {
            Log.w(TAG, "giving up on ${short(peerNpub)} after $MAX_NDP_RETRIES NDP retries ($why); waiting for rediscovery")
            clearRetry(peerNpub)
            surrenderSlot(peerNpub)
            scheduleRediscovery(peerNpub)
            return
        }
        val delay = backoffMs(state.attempts)
        Log.i(TAG, "re-requesting NDP to ${short(peerNpub)} in ${delay}ms ($why, attempt ${state.attempts + 1}/$MAX_NDP_RETRIES)")
        queueRetry(peerNpub, state, delay)
    }

    /** Fire a queued retry; the attempt counts only if a request went out. */
    private fun attemptNdpRetry(peerNpub: String) {
        val state = retries[peerNpub] ?: return
        state.pending = null
        if (!running) return
        val target = ndpTargets[peerNpub] ?: return
        if (ndpCallbacks.containsKey(peerNpub)) return
        val issued = requestDataPath(target.session, target.peer, AwarePeer(peerNpub, target.port), isRetry = true)
        if (issued) state.attempts += 1
    }

    /**
     * Queue another try without spending a retry, because the last could not
     * have worked (no slot or data-path interface free). Bounded by
     * [MAX_NDP_SLOT_DEFERRALS]. Handler thread only.
     */
    private fun deferNdpRetry(peerNpub: String, refundAttempt: Boolean = false) {
        if (!running) return
        if (ndpTargets[peerNpub] == null) return
        if (ndpCallbacks.containsKey(peerNpub)) return
        val state = retries.getOrPut(peerNpub) { NdpRetry() }
        if (state.pending != null) return
        // A refused request was counted by attemptNdpRetry but never reached
        // the peer: give it back.
        if (refundAttempt) state.attempts = (state.attempts - 1).coerceAtLeast(0)
        state.deferrals += 1
        if (state.deferrals > MAX_NDP_SLOT_DEFERRALS) {
            Log.w(TAG, "still no room after $MAX_NDP_SLOT_DEFERRALS deferrals; leaving ${short(peerNpub)} to rediscovery")
            clearRetry(peerNpub)
            surrenderSlot(peerNpub)
            scheduleRediscovery(peerNpub)
            return
        }
        val delay = backoffMs(state.deferrals - 1)
        Log.i(
            TAG,
            "deferring NDP to ${short(peerNpub)} by ${delay}ms " +
                "(deferral ${state.deferrals}/$MAX_NDP_SLOT_DEFERRALS, retries still ${state.attempts}/$MAX_NDP_RETRIES)",
        )
        queueRetry(peerNpub, state, delay)
    }

    /** Hand back the slot of a peer we stopped trying to reach; it keeps its
     *  [ndpTargets] entry, so rediscovery brings it back. */
    private fun surrenderSlot(peerNpub: String) {
        slotPool.release(peerNpub)
        announcedPorts.remove(peerNpub)
        heardPorts.remove(peerNpub)
    }

    private fun queueRetry(peerNpub: String, state: NdpRetry, delay: Long) {
        val runnable = Runnable { attemptNdpRetry(peerNpub) }
        state.pending = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun backoffMs(attempts: Int): Long =
        (NDP_RETRY_BASE_MS shl attempts.coerceAtMost(8)).coerceAtMost(NDP_RETRY_MAX_MS)

    /** Cancel a queued retry but keep the counters. */
    private fun cancelPendingRetry(peerNpub: String) {
        retries[peerNpub]?.let { st ->
            st.pending?.let { handler.removeCallbacks(it) }
            st.pending = null
        }
    }

    /**
     * Find a given-up peer again by restarting the discovery session it was
     * matched on: the framework reports a match once per session, so waiting
     * alone waits forever. A session is restarted only once no live data
     * path, request or queued retry of another peer rides on it; otherwise it
     * waits [REDISCOVER_AFTER_MS] and looks again. Handler thread only.
     */
    private fun scheduleRediscovery(peerNpub: String) {
        if (!running) return
        givenUp.add(peerNpub)
        if (rediscovery != null) return
        val run = object : Runnable {
            override fun run() {
                rediscovery = null
                if (!running || givenUp.isEmpty()) return
                val s = session ?: return
                val busy = HashSet<String>().apply {
                    addAll(liveNdps)
                    addAll(ndpCallbacks.keys)
                    retries.forEach { (npub, st) -> if (st.pending != null) add(npub) }
                    removeAll(givenUp)
                }
                fun carries(sess: DiscoverySession?): Boolean =
                    sess != null && busy.any { ndpTargets[it]?.session === sess }
                val wanted = HashSet<DiscoverySession?>()
                for (npub in givenUp) {
                    val on = ndpTargets[npub]?.session
                    if (on === publishSession || on === subscribeSession) {
                        wanted.add(on)
                    } else {
                        wanted.add(publishSession)
                        wanted.add(subscribeSession)
                    }
                }
                val pub = publishSession?.takeIf { it in wanted && !carries(it) }
                val sub = subscribeSession?.takeIf { it in wanted && !carries(it) }
                if (pub != null || sub != null) {
                    val closed = listOfNotNull(pub, sub)
                    // Whatever pointed at a closed session can never complete.
                    val stale = ndpTargets.filterValues { t -> closed.any { it === t.session } }.keys
                    for (npub in stale) {
                        ndpTargets.remove(npub)
                        clearRetry(npub)
                    }
                    peerIdentities.entries.removeAll { it.value.npub in stale }
                    givenUp.removeAll { npub -> npub in stale || ndpTargets[npub] == null }
                    if (pub != null) {
                        Log.i(TAG, "restarting publish so given-up peers are found again")
                        runCatching { pub.close() }
                        publishSession = null
                        startPublish(s)
                    }
                    if (sub != null) {
                        Log.i(TAG, "restarting subscribe so given-up peers are found again")
                        runCatching { sub.close() }
                        subscribeSession = null
                        startSubscribe(s)
                    }
                }
                if (givenUp.isNotEmpty()) {
                    rediscovery = this
                    handler.postDelayed(this, REDISCOVER_AFTER_MS)
                }
            }
        }
        rediscovery = run
        handler.postDelayed(run, REDISCOVER_AFTER_MS)
    }

    private fun clearRetry(peerNpub: String) {
        retries.remove(peerNpub)?.pending?.let { handler.removeCallbacks(it) }
    }

    /**
     * Why the framework would refuse a request out of hand, or null. A
     * backstop only: `AwareResources` has reported free data paths through a
     * run of instant refusals.
     */
    private fun dataPathBlockedBy(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val r = manager?.availableAwareResources
            if (r != null && r.availableDataPathsCount <= 0) return "no data paths free"
        }
        return null
    }

    /** Unregister and forget a peer's NDP request, freeing its slot. */
    private fun releaseNdp(peerNpub: String) {
        liveNdps.remove(peerNpub)
        requestedWith.remove(peerNpub)
        ndpCallbacks.remove(peerNpub)?.let {
            runCatching { connectivity.unregisterNetworkCallback(it) }
        }
        // The announced port goes with the slot: a re-established data path
        // may land on another one, and requestDataPath re-announces.
        surrenderSlot(peerNpub)
        peerAddrs.remove(peerNpub)
    }

    /** Our pool next to the framework's count: which one refuses is the
     *  thing worth knowing. */
    private fun logResources(): String {
        val ours = "slots=${slotPool.inUse()}/${slotPool.size}"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "$ours resources n/a"
        val r = manager?.availableAwareResources ?: return "$ours resources unknown"
        return "$ours dataPaths=${r.availableDataPathsCount} pub=${r.availablePublishSessionsCount} sub=${r.availableSubscribeSessionsCount}"
    }

    /**
     * `"[fe80::x%ifindex]:peerPort"`: the port the peer named, and a numeric
     * scope, the only form fips's address parser takes. The address from
     * [WifiAwareNetworkInfo] is already scoped to our `aware_dataN`.
     */
    private fun formatPeerAddr(ipv6: Inet6Address?, peerPort: Int): String? {
        if (ipv6 == null) return null
        val scopeId = ipv6.scopeId
        if (scopeId == 0) {
            Log.w(TAG, "peer IPv6 has no scope id; cannot dial")
            return null
        }
        val bare = ipv6.hostAddress?.substringBefore('%') ?: return null
        return "[$bare%$scopeId]:$peerPort"
    }

    private fun short(npub: String): String =
        if (npub.length > 12) npub.substring(0, 12) + "…" else npub

    companion object {
        private const val TAG = "FipsAware"

        /** Myco's Wi-Fi Aware service name. Shared, so Myco and this app
         *  find each other. */
        private const val SERVICE_NAME = "myco.fips.v1"

        /** The node's Aware UDP instances (`config::AWARE_INSTANCES`). */
        private const val INSTANCES = 4

        /** `config::AWARE_BASE_PORT`: slot *i* listens on `BASE_PORT + i`. */
        private const val BASE_PORT = 4872

        private fun instanceFor(slot: Int): String = "aware$slot"

        /** The fips transport a slot's peer is dialled on. */
        private fun transportFor(slot: Int): String = "udp/${instanceFor(slot)}"

        private const val MSG_ID_NPUB = 1

        /** Not in the bech32 alphabet, so never inside an npub. */
        private const val FIELD_SEP = '|'

        private val NPUB_RE = Regex("^npub1[023456789acdefghjklmnpqrstuvwxyz]{58}$")

        /** Where a peer advertising no port listens: Myco builds from before
         *  the Aware lane had its own socket shared the LAN port. */
        private const val LEGACY_UDP_PORT = 4871

        private const val ATTACH_BACKOFF_MIN_MS = 1_000L
        private const val ATTACH_BACKOFF_MAX_MS = 60_000L

        /** Unprovisioned within this, onUnavailable fires and the request
         *  (and its data path) is released. */
        private const val NDP_TIMEOUT_MS = 20_000

        private const val NDP_RETRY_BASE_MS = 2_000L
        private const val NDP_RETRY_MAX_MS = 30_000L

        /** 2+4+8+16+30 s, about a minute of trying. */
        private const val MAX_NDP_RETRIES = 5

        private const val REDISCOVER_AFTER_MS = 60_000L

        /** An onUnavailable faster than this is a refusal, not a timeout. */
        private const val NDP_REFUSAL_MS = 2_000L

        /** ~2.5 minutes of deferrals: outlasts the ~40 s Android takes to
         *  reclaim the interface behind a dropped NDP. */
        private const val MAX_NDP_SLOT_DEFERRALS = 8
    }
}

/** A peer's identity as it came over Aware: who, and the port to dial. */
private data class AwarePeer(val npub: String, val port: Int)

/** What a peer's NDP is re-requested against. */
private class NdpTarget(
    val session: DiscoverySession,
    val peer: PeerHandle,
    val port: Int,
)

/** A peer's NDP retry budget. Handler thread only. */
private class NdpRetry {
    /** Retries issued since the last good NDP. */
    var attempts: Int = 0

    /** Tries skipped for want of a slot or interface; bounded separately so
     *  they do not eat the retry budget. */
    var deferrals: Int = 0

    @Volatile
    var pending: Runnable? = null
}
