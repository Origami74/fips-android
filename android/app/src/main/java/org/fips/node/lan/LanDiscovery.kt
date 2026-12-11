package org.fips.node.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import org.fips.node.FipsNative
import org.fips.node.NodeStatus
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Finds other FIPS nodes on the same Wi-Fi, and lets them find this one.
 *
 * Advertises `_fips._udp` on the LAN lane's port with this node's npub, and
 * browses for the same. Each node found is handed to the core as a `udp/lan`
 * peer ([FipsNative.peerFound]), which dials it on the LAN lane's own socket.
 *
 * A slimmed port of Myco's `ApRadio`, keeping what it learned on devices:
 *
 * - The advert's TXT carries `npub`, `v=1` and `scope=fips-overlay-v1`, so a
 *   desktop fips daemon with LAN discovery on sees it too.
 * - Resolves run one at a time (NsdManager allows one), each with a timeout:
 *   a resolve of a service that left never calls back on Android 14+.
 * - IPv4 first (as `[::ffff:a.b.c.d]`), then link-locals with a numeric
 *   scope: the advert lists one link-local per interface of the peer, most
 *   not on our link.
 * - An unconnected peer moves to its next address every [REPUSH_MS], longer
 *   than the node's handshake timeout, so only one dial is in flight. A
 *   connected peer is left alone.
 * - Discovery restarts every [REDISCOVER_MS]: NsdManager drops services and
 *   never re-reports them.
 * - A lapsed advert never tells the node a peer is gone; its own liveness
 *   check does that.
 * - At most [NearbyLimits.MAX_FOLLOWED] service names are followed at once,
 *   and a lost name takes its state with it, so a flood of adverts cannot
 *   grow memory or the resolve queue without bound.
 *
 * Runs on its own thread; [start] and [stop] can be called from any thread.
 */
class LanDiscovery private constructor(private val context: Context) {
    private val thread = HandlerThread("fips-lan").apply { start() }
    private val handler = Handler(thread.looper)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var multicast: WifiManager.MulticastLock? = null

    private var wifi = false
    private var browse: NsdManager.DiscoveryListener? = null
    private var advert: NsdManager.RegistrationListener? = null

    private val found = HashMap<String, NsdServiceInfo>()
    private val npubByService = HashMap<String, String>()
    private val candidates = HashMap<String, List<String>>()
    private val candidateIdx = HashMap<String, Int>()
    private val pushed = HashMap<String, String>()

    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving: String? = null
    private var resolveGen = 0

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post { wifi = true; up() }
        }

        override fun onLost(network: Network) {
            handler.post {
                val stillWifi = connectivity.allNetworks.any {
                    connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                if (!stillWifi) { wifi = false; down() }
            }
        }
    }

    private fun arm() {
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            wifiCallback,
            handler,
        )
    }

    private fun disarm() {
        runCatching { connectivity.unregisterNetworkCallback(wifiCallback) }
        wifi = false
        down()
    }

    private fun up() {
        if (multicast == null) {
            multicast = context.getSystemService(WifiManager::class.java)
                ?.createMulticastLock("fips-lan")?.apply { setReferenceCounted(false); acquire() }
        }
        startAdvert()
        startBrowse()
        handler.removeCallbacks(repush)
        handler.postDelayed(repush, REPUSH_MS)
        handler.removeCallbacks(rediscover)
        handler.postDelayed(rediscover, REDISCOVER_MS)
    }

    private fun down() {
        handler.removeCallbacks(repush)
        handler.removeCallbacks(rediscover)
        handler.removeCallbacks(advertRetry)
        advert?.let { runCatching { nsd.unregisterService(it) } }
        advert = null
        browse?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        browse = null
        resolveQueue.clear()
        resolveGen++
        resolving = null
        found.clear(); npubByService.clear(); candidates.clear(); candidateIdx.clear(); pushed.clear()
        multicast?.let { runCatching { it.release() } }
        multicast = null
    }

    // --- advert ---

    private fun ownNpub(): String? = NodeStatus.parse(FipsNative.status()).npub

    private val advertRetry = Runnable { startAdvert() }

    private fun startAdvert() {
        if (!wifi || advert != null) return
        val npub = ownNpub() ?: return run { handler.postDelayed(advertRetry, ADVERT_RETRY_MS) }
        val info = NsdServiceInfo().apply {
            serviceName = "fips-" + npub.takeLast(8)
            serviceType = SERVICE_TYPE
            port = LAN_PORT
            setAttribute("npub", npub)
            setAttribute("v", "1")
            setAttribute("scope", LAN_SCOPE)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "advert up: ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                handler.post {
                    if (advert !== this) return@post
                    Log.w(TAG, "advert failed ($errorCode); retrying")
                    advert = null
                    handler.postDelayed(advertRetry, ADVERT_RETRY_MS)
                }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        advert = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure {
            advert = null
            handler.postDelayed(advertRetry, ADVERT_RETRY_MS)
        }
    }

    // --- browse ---

    private fun startBrowse() {
        if (!wifi || browse != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                handler.post { if (browse === this) browse = null }
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                handler.post {
                    if (browse !== this) return@post
                    if (!NearbyLimits.roomFor(found.keys, info.serviceName)) return@post
                    found[info.serviceName] = info
                    queueResolve(info)
                    pumpResolve()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                // Not told to the node: NSD drops live services routinely, and
                // the node's own liveness check ends a dead link. Only our own
                // state goes; rediscovery finds a live one again.
                handler.post { lost(info.serviceName) }
            }

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        browse = listener
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { browse = null }
    }

    private val rediscover = object : Runnable {
        override fun run() {
            browse?.let { runCatching { nsd.stopServiceDiscovery(it) } }
            browse = null
            startBrowse()
            handler.postDelayed(this, REDISCOVER_MS)
        }
    }

    // --- resolve, one at a time ---

    private fun queueResolve(info: NsdServiceInfo) {
        if (info.serviceName == resolving) return
        val i = resolveQueue.indexOfFirst { it.serviceName == info.serviceName }
        if (i >= 0) resolveQueue[i] = info else resolveQueue.addLast(info)
    }

    private val resolveTimeout = Runnable {
        Log.w(TAG, "resolve of $resolving timed out")
        resolveGen++
        resolving = null
        pumpResolve()
    }

    private fun pumpResolve() {
        if (resolving != null) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolving = next.serviceName
        val gen = ++resolveGen
        handler.postDelayed(resolveTimeout, RESOLVE_TIMEOUT_MS)
        @Suppress("DEPRECATION") // registerServiceInfoCallback is API 34+
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) {
                handler.post {
                    if (gen != resolveGen) return@post
                    handler.removeCallbacks(resolveTimeout)
                    resolving = null
                    resolved(next.serviceName, info)
                    pumpResolve()
                }
            }

            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                handler.post {
                    if (gen != resolveGen) return@post
                    handler.removeCallbacks(resolveTimeout)
                    resolving = null
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                        resolveQueue.addLast(info)
                        handler.postDelayed({ pumpResolve() }, 1_000)
                    } else {
                        pumpResolve()
                    }
                }
            }
        })
    }

    private fun lost(service: String) {
        found.remove(service)
        resolveQueue.removeAll { it.serviceName == service }
        NearbyLimits.forget(service, npubByService)?.let(::dropDialState)
    }

    private fun dropDialState(npub: String) {
        candidates.remove(npub)
        candidateIdx.remove(npub)
        pushed.remove(npub)
    }

    private fun resolved(service: String, info: NsdServiceInfo) {
        // Lost while it was resolving: following it again waits for rediscovery.
        if (service !in found) return
        val npub = info.attributes["npub"]?.toString(Charsets.UTF_8)?.takeIf { it.startsWith("npub1") } ?: return
        if (npub == ownNpub()) return
        val addrs = dialable(info)
        if (addrs.isEmpty()) return
        // A name that now carries another npub: the old one's state goes, so
        // one name re-announced with new npubs cannot grow the maps either.
        if (npubByService[service].let { it != null && it != npub }) {
            NearbyLimits.forget(service, npubByService)?.let(::dropDialState)
        }
        npubByService[service] = npub
        if (candidates.put(npub, addrs) != addrs) candidateIdx[npub] = 0
        push(npub)
    }

    private fun push(npub: String) {
        val addrs = candidates[npub] ?: return
        val addr = addrs[(candidateIdx[npub] ?: 0) % addrs.size]
        if (pushed[npub] == addr) return
        Log.i(TAG, "found ${NodeStatus.short(npub)} at $addr")
        FipsNative.peerFound(npub, addr, LANE)
        pushed[npub] = addr
    }

    private val repush = object : Runnable {
        override fun run() {
            val connected = NodeStatus.parse(FipsNative.status()).peers
                .filter { it.connected }.map { it.npub }.toSet()
            for (npub in candidates.keys.toList()) {
                if (npub in connected) continue
                val n = candidates[npub]?.size ?: continue
                if (n > 1) candidateIdx[npub] = ((candidateIdx[npub] ?: 0) + 1) % n
                pushed.remove(npub)
                push(npub)
            }
            handler.postDelayed(this, REPUSH_MS)
        }
    }

    /** Every address the advert carries that the LAN lane can dial, best first. */
    private fun dialable(info: NsdServiceInfo): List<String> {
        val hosts: List<InetAddress> = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        val port = info.port.takeIf { it > 0 } ?: return emptyList()
        fun bare(a: InetAddress) = a.hostAddress?.substringBefore('%') ?: ""
        val v6 = hosts.filterIsInstance<Inet6Address>()
        return buildList {
            hosts.filterIsInstance<Inet4Address>().forEach { add("[::ffff:${it.hostAddress}]:$port") }
            v6.filter { it.isLinkLocalAddress && it.scopeId != 0 }.forEach { add("[${bare(it)}%${it.scopeId}]:$port") }
            // fd00::/8 is a mesh address, never a LAN one.
            v6.filter { !it.isLinkLocalAddress && it.address[0] != 0xfd.toByte() }.forEach { add("[${bare(it)}]:$port") }
        }
    }

    companion object {
        private const val TAG = "FipsLan"
        private const val SERVICE_TYPE = "_fips._udp"
        private const val LAN_SCOPE = "fips-overlay-v1"
        private const val LANE = "udp/lan"
        /** `config::LAN_PORT` in the core. */
        private const val LAN_PORT = 4871
        private const val REPUSH_MS = 35_000L
        private const val REDISCOVER_MS = 60_000L
        private const val RESOLVE_TIMEOUT_MS = 10_000L
        private const val ADVERT_RETRY_MS = 5_000L

        @Volatile
        private var instance: LanDiscovery? = null

        fun start(context: Context) {
            synchronized(this) {
                if (instance != null) return
                val d = LanDiscovery(context.applicationContext)
                instance = d
                d.handler.post { d.arm() }
            }
        }

        fun stop() {
            synchronized(this) {
                val d = instance ?: return
                instance = null
                d.handler.post {
                    d.disarm()
                    d.thread.quitSafely()
                }
            }
        }
    }
}
