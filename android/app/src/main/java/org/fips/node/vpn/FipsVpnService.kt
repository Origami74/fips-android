package org.fips.node.vpn

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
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
import org.fips.node.FipsNative
import org.fips.node.MainActivity
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Other apps on the mesh: a [VpnService] that hands its tunnel to the
 * core's native pump ([FipsNative.tunStart]), which moves packets between it
 * and the node. The node runs without it; this only opens the mesh to apps
 * that know nothing of FIPS.
 *
 * From Myco's `MycoVpnService`, without the exit proxy:
 *
 * - **Routes only `fd00::/8`.** Normal internet is untouched. Never `::/0`:
 *   it would capture every app's IPv6 and drop it.
 * - **DNS goes to the `fd00::53` sentinel only**, answered in the core:
 *   `.fips` names by the node, everything else relayed to the resolvers of
 *   the network underneath, which follow network changes ([recheck]).
 * - **Two IPv6 probe /128s on networks without IPv6 internet**, so netd and
 *   Chromium still make AAAA queries and `.fips` names keep resolving.
 * - **A route change rebuilds the tunnel without stopping the node**: the
 *   new tunnel is established first and the pump moved onto it.
 * - **Inbound**, the core's firewall lets through replies to connections
 *   apps made, not new connections to them.
 * - **Not always-on** (`SUPPORTS_ALWAYS_ON=false` in the manifest): a start
 *   with no address, as Android sends for always-on, stops at once.
 */
class FipsVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var curAddr = ""
    @Volatile private var curProbeRoutes = false
    private var lastUpstreamDns: String? = null

    /** Every tunnel change runs on this one thread. */
    private lateinit var netThread: HandlerThread
    private lateinit var net: Handler
    private val netCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private var systemDefault: Network? = null
    private val debounce = Debounce(RECHECK_QUIET_MS, RECHECK_MAX_WAIT_MS)
    private val recheckRun = Runnable { debounce.fired(); recheck() }

    override fun onCreate() {
        super.onCreate()
        netThread = HandlerThread("fips-vpn").also { it.start() }
        net = Handler(netThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            net.post { stopTun(); stopSelf(startId) }
            return START_NOT_STICKY
        }
        val addr = intent?.getStringExtra(EXTRA_ADDR).orEmpty()
        net.post { startTun(addr) }
        return START_NOT_STICKY
    }

    private fun startTun(addr: String) {
        // No address: a bare start (always-on, or a restart) with nothing to
        // serve. Never half-start.
        if (addr.isEmpty()) {
            stopSelf()
            return
        }
        val nets = readNetworks()
        val picked = UnderlyingNetwork.pick(nets, defaultNetwork())
        val probeRoutes = UnderlyingNetwork.wantProbeRoutes(false, picked)
        val previous = tun
        if (previous != null && addr == curAddr && probeRoutes == curProbeRoutes) {
            pushUpstreamDns(nets, picked, probeRoutes)
            return
        }

        val builder = Builder()
            .setSession("FIPS mesh")
            .setMtu(1280)
            .addAddress(addr, 128)
            // A placeholder IPv4 address with no IPv4 route keeps IPv4
            // "configured", so apps' IPv4 bypasses an IPv6-only tunnel.
            .addAddress("10.255.255.254", 32)
            .addRoute("fd00::", 8)
            .setConfigureIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
        if (probeRoutes) PROBE_ROUTES.forEach { builder.addRoute(it, 128) }
        // The only resolver: a real one beside it would answer `.fips`
        // queries with "no such name". Never the tunnel's own address, which
        // the kernel would deliver locally.
        runCatching { builder.addDnsServer(DNS_SENTINEL) }
            .onFailure { Log.w(TAG, "addDnsServer failed", it) }

        val pfd = runCatching { builder.establish() }
            .onFailure { Log.e(TAG, "establish failed", it) }
            .getOrNull()
        if (pfd == null) {
            Log.e(TAG, "establish() gave no tunnel: no consent, or another app's always-on VPN holds the slot")
            if (previous != null) return // keep the working tunnel
            VpnSharing.reportFailure(VpnSharing.Failure.ESTABLISH)
            stopSelf()
            return
        }
        pushUpstreamDns(nets, picked, probeRoutes)
        tun = pfd
        curAddr = addr
        curProbeRoutes = probeRoutes
        val pumping = if (previous != null) handOver(pfd, previous) else startPump(pfd)
        if (!pumping) Log.e(TAG, "native pump not running; other apps get no mesh traffic")
        VpnSharing.reportUp(true)
        watchNetworks()
        Log.i(TAG, "tunnel up at $addr (fd00::/8, dns $DNS_SENTINEL${if (probeRoutes) ", probe routes" else ""})")
    }

    private fun startPump(pfd: ParcelFileDescriptor): Boolean =
        runCatching { FipsNative.tunStart(pfd.dup().detachFd()) }.getOrDefault(false)

    /** Move the pump to [next], then close [previous]: the core never reads a
     *  closed tunnel. If it can't move in time, restart it on [next]. */
    private fun handOver(next: ParcelFileDescriptor, previous: ParcelFileDescriptor): Boolean {
        val swapped = runCatching { FipsNative.tunSwap(next.dup().detachFd()) }.getOrDefault(false)
        if (!swapped) FipsNative.tunStop()
        runCatching { previous.close() }
        return swapped || startPump(next)
    }

    // --- the networks underneath ---

    private fun watchNetworks() {
        if (netCallbacks.isNotEmpty()) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        // NetworkRequest.Builder() asks for NOT_VPN: our tunnel is not reported.
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        val any = ChangeCallback()
        runCatching { cm.registerNetworkCallback(request, any, net) }.onSuccess { netCallbacks += any }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val best = object : ChangeCallback() {
                override fun onAvailable(network: Network) { systemDefault = network; super.onAvailable(network) }
                override fun onLost(network: Network) { if (systemDefault == network) systemDefault = null; super.onLost(network) }
            }
            runCatching { cm.registerBestMatchingNetworkCallback(request, best, net) }.onSuccess { netCallbacks += best }
        }
    }

    private open inner class ChangeCallback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = changed()
    }

    /** A burst of callbacks is judged once, when it settles. */
    private fun changed() {
        net.removeCallbacks(recheckRun)
        net.postDelayed(recheckRun, debounce.delayFor(SystemClock.uptimeMillis()))
    }

    private fun unwatchNetworks() {
        net.removeCallbacks(recheckRun)
        debounce.fired()
        systemDefault = null
        val cm = getSystemService(ConnectivityManager::class.java)
        netCallbacks.forEach { runCatching { cm?.unregisterNetworkCallback(it) } }
        netCallbacks.clear()
    }

    /** DNS follows the network now in use; the tunnel is rebuilt only when
     *  the probe-route decision flips. */
    private fun recheck() {
        val addr = curAddr
        if (tun == null || addr.isEmpty()) return
        val nets = readNetworks()
        val picked = UnderlyingNetwork.pick(nets, defaultNetwork())
        pushUpstreamDns(nets, picked, curProbeRoutes)
        if (UnderlyingNetwork.wantProbeRoutes(false, picked) != curProbeRoutes) startTun(addr)
    }

    private fun defaultNetwork(): Network? = systemDefault ?: runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm?.activeNetwork?.takeIf { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
    }.getOrNull()

    private fun readNetworks(): List<NetSnapshot> {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        return runCatching {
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
                        lp.routes.any { it.destination.prefixLength == 0 && it.destination.address is Inet6Address },
                        lp.linkAddresses.map { it.address },
                    ),
                    dns = lp?.dnsServers.orEmpty(),
                )
            }
        }.getOrElse { Log.w(TAG, "could not read networks", it); emptyList() }
    }

    private fun pushUpstreamDns(nets: List<NetSnapshot>, picked: NetSnapshot?, probeRoutes: Boolean) {
        val servers = UnderlyingNetwork.upstreamDns(nets, picked, false, probeRoutes, PROBE_ADDRESSES)
            .joinToString(",") { it.hostAddress ?: "" }
        if (servers != lastUpstreamDns) {
            Log.i(TAG, "upstream DNS: [$servers]")
            lastUpstreamDns = servers
        }
        FipsNative.setUpstreamDns(servers)
    }

    private fun stopTun() {
        unwatchNetworks()
        FipsNative.tunStop()
        runCatching { tun?.close() }
        tun = null
        curAddr = ""
        curProbeRoutes = false
        lastUpstreamDns = null
        VpnSharing.reportUp(false)
    }

    /** Another VPN took the slot, or the user withdrew consent. */
    override fun onRevoke() {
        Log.w(TAG, "VPN slot revoked")
        VpnSharing.reportFailure(VpnSharing.Failure.REVOKED)
        super.onRevoke()
    }

    override fun onDestroy() {
        net.removeCallbacksAndMessages(null)
        val done = CountDownLatch(1)
        net.post { stopTun(); done.countDown() }
        done.await(3, TimeUnit.SECONDS)
        netThread.quitSafely()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FipsVpn"
        private const val EXTRA_ADDR = "org.fips.node.extra.ADDR"
        private const val ACTION_STOP = "org.fips.node.vpn.STOP"
        /** `fips_host::tun::DNS_SENTINEL`. */
        private const val DNS_SENTINEL = "fd00::53"
        private val PROBE_ROUTES = listOf("2000::", "2001:4860:4860::8888")
        private val PROBE_ADDRESSES: List<InetAddress> by lazy { PROBE_ROUTES.map { InetAddress.getByName(it) } }
        private const val RECHECK_QUIET_MS = 1_500L
        private const val RECHECK_MAX_WAIT_MS = 5_000L

        /** Bring the tunnel up for the node at [addr]. Needs consent first
         *  ([VpnService.prepare]). */
        fun start(context: Context, addr: String) {
            context.startService(Intent(context, FipsVpnService::class.java).putExtra(EXTRA_ADDR, addr))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, FipsVpnService::class.java).setAction(ACTION_STOP))
        }
    }
}
