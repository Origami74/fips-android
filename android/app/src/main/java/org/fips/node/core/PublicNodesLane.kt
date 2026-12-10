package org.fips.node.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * The Android half of the internet lane (public nodes and peers the user
 * added), from Myco's file of this name:
 *
 * - **Pins the lane's socket to the default internet network.** The core binds
 *   an outbound-only UDP socket for it (instance `public`). The app
 *   is subject to VPNs on the phone, and one that claims all public IPv4 would
 *   carry the mesh's own traffic if the socket were unpinned. Pinning it to the network the system picks
 *   for an internet, non-VPN request (`VALIDATED` cannot be requested, only
 *   listened for) keeps it on the real uplink, and follows that uplink from
 *   Wi-Fi to cellular and back.
 *
 * Only the UDP lane: the node does not hand out its TCP sockets, so the TCP
 * fallback goes wherever Android sends it.
 *
 * Runs for the life of the process once a node has started. With the node off
 * there is no socket to pin; a request for an *existing*
 * network brings no radio up.
 */
object PublicNodesLane {
    private const val TAG = "fips-public-nodes"

    /** Matches `PUBLIC_UDP_INSTANCE` in the core. */
    private const val LANE = "public"

    @Volatile
    private var started = false

    fun start(context: Context) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val thread = HandlerThread("fips-public-nodes").apply { start() }
        val handler = Handler(thread.looper)
        val pin = UdpSocketPin(LANE, handler, TAG)
        handler.post { pin.start() }

        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        // A *request*, not a listen: the system answers with the one network
        // it would use for this, and moves it as the uplink changes.
        runCatching {
            connectivity?.requestNetwork(
                request,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        Log.i(TAG, "internet uplink is $network")
                        pin.bindTo(network)
                    }

                    override fun onLost(network: Network) {
                        pin.clearTarget(network)
                    }
                },
                handler,
            )
        }.onFailure { Log.w(TAG, "could not track the internet uplink", it) }
    }
}
