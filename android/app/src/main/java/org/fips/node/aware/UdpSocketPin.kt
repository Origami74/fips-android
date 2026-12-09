package org.fips.node.aware

import android.net.Network
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import java.net.SocketAddress

/**
 * Pins one of the node's UDP sockets (one Aware slot) to one [Network].
 *
 * Android routes by the network a socket is marked with. An Aware data path
 * is a local-only network with its own routing table, so an unmarked socket,
 * or one marked for another network, sends into the void: the send succeeds
 * and nothing arrives. `Network.bindSocket` marks it, and the mark is
 * exclusive, hence one pin (and one socket) per slot.
 *
 * The fd is a borrow: the node owns the socket. Each pin dups it, marks the
 * dup (the mark is on the socket, so it holds for the node's fd too) and
 * closes the dup at once. Holding a dup would keep a stopped node's socket
 * bound, and the next node could not bind its ports.
 *
 * The node withdraws the number (announces -1) before closing the socket. A
 * pin already queued could still reach a reused number, so each pin first
 * checks the fd still has the local address it had when announced.
 *
 * A poll loop, because a node restart replaces the socket; the core versions
 * each announcement, so a radio started after the node still learns it.
 *
 * All mutable state is confined to [handler]'s thread.
 */
internal class UdpSocketPin(
    /** The node's UDP instance name, `"aware0"`…. */
    private val instance: String,
    private val handler: Handler,
    private val tag: String,
) {
    private var fd = -1
    private var localAddr: SocketAddress? = null
    private var target: Network? = null

    @Volatile
    private var running = false

    /** Start watching for this instance's socket. Idempotent. */
    fun start() {
        if (running) return
        running = true
        Thread({
            var version = 0L
            while (running) {
                val packed = try {
                    AwareNative.nextUdpTransportFd(instance, version, POLL_TIMEOUT_MS)
                } catch (e: Throwable) {
                    Log.w(tag, "no fd source for $instance", e)
                    running = false
                    break
                }
                val next = packed ushr 32
                if (next == version) continue // nothing newer within the timeout
                version = next
                // -1 under a new version: the node withdrew it.
                val fd = packed.toInt()
                handler.post { onFd(fd) }
            }
        }, "fips-udpfd-$instance").apply { isDaemon = true; start() }
    }

    /** Stop watching. The node's fd is untouched. Handler thread only. */
    fun stop() {
        running = false
        fd = -1
        localAddr = null
        target = null
    }

    /** Pin to [network], now or as soon as the socket is known. Passing the
     *  same network again re-binds. Handler thread only. */
    fun bindTo(network: Network) {
        target = network
        bind()
    }

    /** Forget the target if it is [network]; there is no unbind, and a stale
     *  mark on a network that is gone is harmless. Handler thread only. */
    fun clearTarget(network: Network): Boolean {
        if (target != network) return false
        target = null
        return true
    }

    private fun onFd(raw: Int) {
        if (!running) return
        fd = raw
        localAddr = null
        if (raw < 0) {
            Log.i(tag, "$instance UDP socket withdrawn")
            return
        }
        localAddr = runCatching {
            ParcelFileDescriptor.fromFd(raw).use { Os.getsockname(it.fileDescriptor) }
        }.getOrElse {
            Log.w(tag, "could not read $instance UDP fd $raw", it)
            fd = -1
            return
        }
        Log.i(tag, "learned $instance UDP fd $raw ($localAddr)")
        bind()
    }

    private fun bind() {
        if (fd < 0) return             // no live socket; onFd binds when one comes
        val network = target ?: return // no network to pin to yet
        runCatching {
            ParcelFileDescriptor.fromFd(fd).use { dup ->
                if (Os.getsockname(dup.fileDescriptor) != localAddr) {
                    Log.w(tag, "$instance UDP fd $fd is no longer our socket; not pinning")
                    return
                }
                network.bindSocket(dup.fileDescriptor)
            }
        }
            .onSuccess { Log.i(tag, "pinned $instance UDP socket to $network") }
            .onFailure { Log.w(tag, "pinning $instance UDP socket to $network failed", it) }
    }

    private companion object {
        /** Short, so a node restart's socket is picked up promptly and [stop]
         *  is honoured within a second. */
        const val POLL_TIMEOUT_MS = 1_000
    }
}
