package org.fips.node.vpn

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import org.fips.node.MainActivity
import org.fips.node.core.NativeCore
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The **app-owned TUN**: a [VpnService] that owns the TUN fd and hands a duplicate
 * of it to the core's native pump ([NativeCore.tunStartPump]), which moves IPv6
 * packets between it and the FIPS node. It routes **only `fd00::/8`** (the mesh
 * ULA), plus two IPv6 probe /128s on networks without IPv6 internet, so normal
 * internet traffic is untouched — this is not a full-tunnel VPN. Inbound, the
 * core's firewall (`fips_host::tun`) lets through replies to connections apps
 * made, not new connections to them.
 *
 * The node installs the bridge channels when it starts; this service just
 * moves bytes. The node runs without it: this only opens the mesh to apps that
 * know nothing of FIPS ([VpnSharing]).
 *
 * It also advertises the in-mesh sentinel resolver `fd00::53` as the VPN's DNS
 * server and leaves every app on the tunnel (no [Builder.addAllowedApplication]
 * restriction), so **any app** — not just this one — can resolve `<npub>.fips` names
 * and reach mesh addresses directly. The native TUN pump answers those DNS
 * queries through the node's resolver (see `fips_host::tun`); everything
 * else stays off this route, so normal internet is untouched.
 *
 * Myco's `MycoVpnService` without its exits (HTTP and SOCKS), and without a
 * notification of its own: [org.fips.node.service.NodeService] shows one.
 *
 * Not always-on (`SUPPORTS_ALWAYS_ON=false` in the manifest): a start with no
 * address, as Android sends for always-on, stops at once.
 */
class FipsVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)

    // Live config; a start intent carrying a different one re-establishes.
    @Volatile private var curUla: String = ""
    /** Whether the live tunnel carries the IPv6 probe routes (see the route
     *  block in startTun). */
    @Volatile private var curProbeRoutes: Boolean = false

    /** Watch the networks underneath while the TUN is up: their changes move
     *  the upstream resolvers and can flip the probe-route decision. */
    private val netCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()

    /** The network the system would give a non-VPN app (Android 12+'s
     *  best-matching callback); null below 12, or with none. */
    private var systemDefault: Network? = null

    /**
     * The one thread every tunnel change runs on: start intents, the network
     * callbacks, the debounced recheck and teardown. Callbacks used to run on
     * ConnectivityThread while start intents ran on main, with `tun`
     * and the `cur*` fields shared unlocked — two overlapping reconfigs could
     * both establish(), or close the tunnel the pump was just handed.
     */
    private lateinit var netThread: HandlerThread
    private lateinit var net: Handler

    /** Coalesces a burst of network callbacks into one [recheck]. */
    private val debounce = Debounce(RECHECK_QUIET_MS, RECHECK_MAX_WAIT_MS)
    private val recheckRun = Runnable {
        debounce.fired()
        recheck()
    }

    /** The upstream list last handed to the core, to log only changes. */
    private var lastUpstreamDns: String? = null

    override fun onCreate() {
        super.onCreate()
        netThread = HandlerThread("fips-vpn-net").also { it.start() }
        net = Handler(netThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            net.post {
                stopTun()
                // Only if no start arrived after this stop.
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        val ula = intent?.getStringExtra(EXTRA_ULA).orEmpty()
        net.post { startTun(ula) }
        return START_NOT_STICKY // NodeService starts it again, with the address
    }

    private fun startTun(ula: String) {
        if (ula.isEmpty()) {
            stopSelf()
            return
        }
        DnsOverride.push(this)
        // See the route block below; computed up front so a change in the
        // underlying network's IPv6 also counts as a config change.
        val nets = readNetworks()
        val picked = UnderlyingNetwork.pick(nets, defaultNetwork())
        val probeRoutes = UnderlyingNetwork.wantProbeRoutes(false, picked)

        // Already up on this exact config — nothing to do. A changed one
        // (IPv6 appeared or vanished underneath)
        // re-establishes: Android fixes a tunnel's routes at establish(), so a
        // new tunnel is built *first* and the native pump moved onto it, then
        // the old one closed (see handOver). The node, the core's queue and
        // the firewall's flows carry on; apps see no gap.
        val reconfig = running.get()
        if (reconfig) {
            if (ula == curUla && probeRoutes == curProbeRoutes) {
                pushUpstreamDns(nets, picked, probeRoutes)
                return
            }
            Log.i(TAG, "reconfiguring TUN (probeRoutes=$probeRoutes)")
        }

        // The TUN MTU must be >= the IPv6 minimum (1280); FIPS's effective MTU
        // (transport_mtu - 77) is usually below that, so the real fit is the MSS
        // clamp (effective - 60) applied in the native bridge.
        val mtu = 1280

        // The fd stays non-blocking (establish()'s default): the native pump waits
        // on it with poll(). See fips_host::tun's pump for why neither a spin
        // nor a blocking read will do.
        val builder = Builder()
            .setSession("FIPS mesh")
            .setMtu(mtu)
            .addAddress(ula, 128) // this node's IPv6 ULA
            // A dummy IPv4 address (no IPv4 route) keeps the IPv4 family
            // "configured" so apps' IPv4 bypasses the
            // VPN instead of being blacked out by an IPv6-only tunnel.
            .addAddress("10.255.255.254", 32)
            .addRoute("fd00::", 8) // the mesh ULA range — the only traffic we carry
            .setConfigureIntent(configIntent())

        // On a network with no IPv6 internet, two host routes keep `.fips`
        // names resolving. `.fips` names are AAAA-only, and two probes decide
        // whether an AAAA query is made at all: netd's (a UDP connect() to
        // `2000::`, emulating AI_ADDRCONFIG) and Chromium's own, so WebView and
        // most browsers (a UDP connect() to Google's DNS
        // `2001:4860:4860::8888`, cached 60 s). A tunnel offering only
        // `fd00::/8` fails both: no AAAA query, no `.fips` name — or, with
        // netd's alone, one that dies a minute into a browser session. A /128
        // to each probe address passes them while claiming no real destination
        // — connect() sends nothing — so apps' real IPv6 connects still fail
        // fast and fall back to IPv4. (From fips2go's FipsVpnService.)
        //
        // On a network with IPv6 internet the probes pass on their own, and the
        // routes stay off: they would capture real traffic to those addresses,
        // which the tunnel drops. Never `::/0`: it would
        // capture every app's IPv6, our own included, and drop it. When this
        // decision flips, the tunnel is re-established and the pump moved onto
        // it (handOver).
        if (probeRoutes) IPV6_PROBE_ROUTES.forEach { builder.addRoute(it, 128) }
        // Advertise the in-mesh sentinel resolver so every app on the VPN can
        // resolve `<npub>.fips` names system-wide. The native TUN pump answers
        // queries to this address (see fips_host::tun); it never leaves the
        // device. Never the tunnel's own address: the kernel would deliver
        // queries to it locally, where nothing answers. No addAllowedApplication
        // restriction — leaving every app on the VPN is what lets e.g. a
        // browser reach a resolved fd00:: address, not just apps that
        // speak FIPS. Only fd00::/8 (and the probe /128s) is
        // captured, so normal internet is unaffected for all apps.
        try {
            builder.addDnsServer(DNS_SENTINEL)
        } catch (e: Exception) {
            Log.w(TAG, "addDnsServer($DNS_SENTINEL) failed", e)
        }
        val pfd = try {
            builder.establish()
        } catch (t: Throwable) {
            Log.e(TAG, "establish failed", t)
            null
        }
        if (pfd == null) {
            Log.e(TAG, "establish() returned null — VPN not consented or Builder rejected (ula=$ula)")
            if (reconfig) {
                // The live tunnel is untouched; keep it rather than lose the mesh.
                Log.e(TAG, "keeping the current tunnel")
                return
            }
            VpnSharing.reportFailure(VpnSharing.Failure.ESTABLISH)
            stopSelf()
            return
        }
        // The sentinel is the *only* resolver we advertise. Listing the real
        // ones alongside it does not work: the OS is free to send a `.fips`
        // query to any server in the list, and a real resolver denies it
        // authoritatively — so mesh names resolve or not depending on which
        // server was picked. Instead the core relays every non-`.fips` query to
        // these itself (see fips_host::tun), keeping one answer for one question.
        // They follow the network underneath: see recheck.
        pushUpstreamDns(nets, picked, probeRoutes)
        val previous = tun
        tun = pfd
        curUla = ula
        curProbeRoutes = probeRoutes
        running.set(true)
        VpnSharing.reportUp(true)
        watchUnderlyingNetworks()
        // The core pumps a duplicate; `tun` stays ours, and closing it is what
        // takes the interface down.
        val pumping = if (previous != null) handOver(pfd, previous) else startPump(pfd)
        if (!pumping) Log.e(TAG, "native TUN pump not running; mesh traffic will not flow")
        Log.i(
            TAG,
            "mesh TUN up at $ula (route fd00::/8, dns $DNS_SENTINEL" +
                "${if (probeRoutes) ", IPv6 probe routes" else ""})",
        )
    }

    /** Start the native pump on a duplicate of [pfd]. */
    private fun startPump(pfd: ParcelFileDescriptor): Boolean =
        runCatching { NativeCore.tunStartPump(pfd.dup().detachFd()) }
            .onFailure { Log.e(TAG, "could not start the native TUN pump", it) }
            .getOrDefault(false)

    /**
     * Move the native pump from [previous] onto [next], a tunnel just
     * established to replace it, then close [previous] — in that order, so the
     * core never reads a closed tunnel and the mesh never goes down. If the
     * core cannot move it (its old threads did not stop in time), fall back to
     * what a reconfig used to do: stop the pump, close the old tunnel, start
     * the pump on the new one.
     */
    private fun handOver(next: ParcelFileDescriptor, previous: ParcelFileDescriptor): Boolean {
        val swapped = runCatching { NativeCore.tunSwapPump(next.dup().detachFd()) }
            .onFailure { Log.w(TAG, "could not move the native TUN pump", it) }
            .getOrDefault(false)
        if (!swapped) {
            Log.w(TAG, "TUN swap failed; restarting the native pump")
            NativeCore.tunStopPump()
        }
        try {
            previous.close()
        } catch (_: Exception) {
        }
        return swapped || startPump(next)
    }

    /**
     * Follow the networks underneath (Wi-Fi comes or goes, cellular hands
     * over, a network validates): every non-VPN network with internet, and on
     * Android 12+ the one the system would pick. Each change schedules a
     * debounced [recheck] on [net]. Idempotent.
     */
    private fun watchUnderlyingNetworks() {
        if (netCallbacks.isNotEmpty()) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        // NetworkRequest.Builder() asks for NOT_VPN by default, so our own
        // tunnel is never reported.
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val any = ChangeCallback()
        runCatching { cm.registerNetworkCallback(request, any, net) }
            .onSuccess { netCallbacks += any }
            .onFailure { Log.w(TAG, "registerNetworkCallback failed", it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val best = object : ChangeCallback() {
                override fun onAvailable(network: Network) {
                    systemDefault = network
                    super.onAvailable(network)
                }

                override fun onLost(network: Network) {
                    if (systemDefault == network) systemDefault = null
                    super.onLost(network)
                }
            }
            runCatching { cm.registerBestMatchingNetworkCallback(request, best, net) }
                .onSuccess { netCallbacks += best }
                .onFailure { Log.w(TAG, "registerBestMatchingNetworkCallback failed", it) }
        }
    }

    /** Any change to a network underneath schedules a [recheck]. */
    private open inner class ChangeCallback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = networksChanged()
        override fun onLost(network: Network) = networksChanged()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            networksChanged()
        override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) =
            networksChanged()
    }

    /** On [net]: (re)schedule the one pending [recheck], so a burst of
     *  callbacks is judged once, on the state it settles in. */
    private fun networksChanged() {
        net.removeCallbacks(recheckRun)
        net.postDelayed(recheckRun, debounce.delayFor(SystemClock.uptimeMillis()))
    }

    private fun unwatchUnderlyingNetworks() {
        net.removeCallbacks(recheckRun)
        debounce.fired()
        systemDefault = null
        val cm = getSystemService(ConnectivityManager::class.java)
        netCallbacks.forEach { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        netCallbacks.clear()
    }

    /**
     * On [net], once the networks underneath have settled: hand the core the
     * resolvers of the network traffic now leaves by, and re-establish the
     * tunnel if the probe-route decision flipped. The resolvers move on every
     * change — cheap, no rebuild — or the core keeps relaying every app's DNS
     * to the previous network's (home Wi-Fi's router, from LTE) and nothing
     * but `.fips` resolves until the VPN restarts.
     */
    private fun recheck() {
        if (!running.get()) return
        // A callback landing while the tunnel is being torn down must
        // not drive startTun with an empty ULA, which would take the
        // "nothing to serve" branch and stopSelf() the whole tunnel.
        val ula = curUla
        if (ula.isEmpty()) return
        val nets = readNetworks()
        val picked = UnderlyingNetwork.pick(nets, defaultNetwork())
        // For the live tunnel first, so DNS follows even if a rebuild fails.
        pushUpstreamDns(nets, picked, curProbeRoutes)
        if (UnderlyingNetwork.wantProbeRoutes(false, picked) != curProbeRoutes) {
            startTun(ula)
        }
    }

    /** The system's default network underneath us, if known. The app is on its
     *  own VPN, so `activeNetwork` counts only when it is not a VPN. */
    private fun defaultNetwork(): Network? = systemDefault ?: runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm?.activeNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false
        }
    }.getOrNull()

    /** Every network the device is on, as [UnderlyingNetwork] judges them. */
    private fun readNetworks(): List<NetSnapshot> {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        return try {
            cm.allNetworks.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                val lp = cm.getLinkProperties(n)
                NetSnapshot(
                    id = n,
                    vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    foreground = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND),
                    transportRank = when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 0
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                        else -> 3
                    },
                    ipv6Internet = lp != null && UnderlyingNetwork.hasIpv6Internet(
                        lp.routes.any { r ->
                            r.destination.prefixLength == 0 && r.destination.address is Inet6Address
                        },
                        lp.linkAddresses.map { it.address },
                    ),
                    dns = lp?.dnsServers.orEmpty(),
                )
            }
        } catch (t: Throwable) {
            // Fails safe: no networks means probe routes on (`.fips` keeps
            // resolving) and no upstream resolvers until the next change.
            Log.w(TAG, "could not inspect underlying networks", t)
            emptyList()
        }
    }

    /** Hand the core the resolvers to relay non-`.fips` queries to (see the
     *  comment where [startTun] first does). Cheap: it replaces a list. */
    private fun pushUpstreamDns(
        nets: List<NetSnapshot>,
        picked: NetSnapshot?,
        probeRoutes: Boolean,
    ) {
        val servers = UnderlyingNetwork.upstreamDns(nets, picked, false, probeRoutes, PROBE_ADDRESSES)
            .joinToString(",") { it.hostAddress ?: "" }
        if (servers != lastUpstreamDns) {
            Log.i(TAG, "upstream DNS: [$servers] (via ${picked?.id ?: "no network"})")
            lastUpstreamDns = servers
        }
        NativeCore.setUpstreamDns(servers)
    }

    /** Tear the tun down without stopping the service. */
    private fun teardown() {
        running.set(false)
        NativeCore.tunStopPump()
        try {
            tun?.close()
        } catch (_: Exception) {
        }
        tun = null
        VpnSharing.reportUp(false)
        curUla = ""
        curProbeRoutes = false
        lastUpstreamDns = null
    }

    private fun stopTun() {
        val wasRunning = running.get()
        // Only here, not in teardown(): a reconfig runs from recheck, and
        // the tunnel it builds must stay watched.
        unwatchUnderlyingNetworks()
        teardown()
        if (wasRunning) Log.i(TAG, "mesh TUN down")
    }

    /** Another VPN app took the slot (or the user revoked ours). The system
     *  is about to close our interface; the default implementation stops the
     *  service, which tears the tunnel down through [onDestroy]. Logged, so a
     *  mesh that goes quiet has its cause in the log, and reported, so the Apps
     *  page says so. */
    override fun onRevoke() {
        Log.w(TAG, "VPN slot revoked — another VPN app took it, or consent was withdrawn")
        VpnSharing.reportFailure(VpnSharing.Failure.REVOKED)
        super.onRevoke()
    }

    override fun onDestroy() {
        // Tear down on [net] like every other change, and wait for it: a new
        // instance could otherwise start its pump before this one stops the
        // (process-wide) native pump. Pending start intents are moot now.
        net.removeCallbacksAndMessages(null)
        val done = CountDownLatch(1)
        net.post {
            stopTun()
            done.countDown()
        }
        if (!done.await(TEARDOWN_WAIT_S, TimeUnit.SECONDS)) {
            Log.w(TAG, "teardown did not finish in ${TEARDOWN_WAIT_S}s")
        }
        netThread.quitSafely()
        super.onDestroy()
    }

    private fun configIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )

    companion object {
        private const val EXTRA_ULA = "org.fips.node.extra.ULA"
        // In-mesh sentinel DNS resolver (matches fips_host::tun::DNS_SENTINEL). Inside
        // the routed fd00::/8 range but never a node's own address, so query
        // packets reach the app-owned-TUN pump instead of being delivered locally.
        private const val DNS_SENTINEL = "fd00::53"

        /** The addresses of the two IPv6 reachability probes (netd's, and
         *  Chromium's), routed as /128s on networks with no IPv6 internet. */
        private val IPV6_PROBE_ROUTES = listOf("2000::", "2001:4860:4860::8888")
        private val PROBE_ADDRESSES: List<InetAddress> by lazy {
            IPV6_PROBE_ROUTES.map { InetAddress.getByName(it) }
        }

        /** Network-change debounce: judge a burst once it has been quiet this
         *  long, and never later than the ceiling after its first change. */
        private const val RECHECK_QUIET_MS = 1_500L
        private const val RECHECK_MAX_WAIT_MS = 5_000L
        private const val TEARDOWN_WAIT_S = 3L
        private const val ACTION_STOP = "org.fips.node.vpn.STOP"
        private const val TAG = "FipsVpn"

        /** Bring the tunnel up for the node at [ula]. Needs consent first
         *  ([VpnService.prepare]). */
        fun start(context: Context, ula: String) {
            context.startService(
                Intent(context, FipsVpnService::class.java)
                    .putExtra(EXTRA_ULA, ula),
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, FipsVpnService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
