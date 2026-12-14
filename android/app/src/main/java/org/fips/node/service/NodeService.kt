package org.fips.node.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import org.fips.node.FipsNative
import org.fips.node.MainActivity
import org.fips.node.Node
import org.fips.node.R
import org.fips.node.NodeStatus
import org.fips.node.aware.AwareCapability
import org.fips.node.core.NetworkWatch
import org.fips.node.core.PublicNodesLane
import org.fips.node.lanes.Lanes
import org.fips.node.vpn.VpnSharing

/**
 * Runs the node in the foreground, so it keeps running (and keeps serving
 * attached apps) with the app in the background.
 *
 * Start and stop return at once: the core starts the node on its own
 * runtime, and a stop drains in the background. A start during a drain is
 * queued by the core.
 */
class NodeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopNode()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> restartNode()
            // ACTION_START, or a restart after the process died (null intent).
            else -> {
                if (intent == null && !Node.wantedOn(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startNode()
            }
        }
        return START_STICKY
    }

    private fun startNode() {
        startForeground(
            NOTIFICATION_ID,
            notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        // What this chipset's Wi-Fi Aware can carry, before the node binds its
        // sockets (null leaves the last known answer).
        AwareCapability.supportedDataPaths(this)?.let { FipsNative.setAwareDataPaths(it) }
        FipsNative.start()
        PublicNodesLane.start(this)
        NetworkWatch.start(this)
        Lanes.startAll(this)
        VpnSharing.startIfWanted(this, NodeStatus.parse(FipsNative.status()).address)
        startTicker()
        Log.i(TAG, "node on")
    }

    /** Stop and start again, keeping the service (and the VPN) up: drops
     *  every link, such as a USB one whose switch went off. The start queues
     *  behind the drain in the core. */
    private fun restartNode() {
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        Lanes.stopAll(this)
        FipsNative.stop()
        FipsNative.start()
        Lanes.startAll(this)
        startTicker()
        Log.i(TAG, "node restarted")
    }

    private fun stopNode() {
        stopTicker()
        VpnSharing.stop(this)
        Lanes.stopAll(this)
        FipsNative.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.i(TAG, "node off")
    }

    override fun onDestroy() {
        stopTicker()
        // The system ending the service ends the node too, so it is never
        // left running with no notification.
        if (!Node.wantedOn(this)) {
            VpnSharing.stop(this)
            Lanes.stopAll(this)
            FipsNative.stop()
        }
        super.onDestroy()
    }

    private fun notification(text: String = "Starting…"): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_node), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mesh)
            .setContentTitle("FIPS is on")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    // ---- the notification follows the node: peers and best ping ----

    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private var shown: String? = null

    private val tick = object : Runnable {
        override fun run() {
            val s = runCatching { NodeStatus.parse(FipsNative.status()) }.getOrNull()
            val text = s?.let { summary(it) }
            if (text != null && text != shown) {
                shown = text
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
            }
            ticker.postDelayed(this, TICK_MS)
        }
    }

    /** "3 peers · ping 71 ms", or what the node is doing. */
    private fun summary(s: NodeStatus): String = when {
        s.phase == NodeStatus.Phase.STARTING -> "Starting…"
        s.phase == NodeStatus.Phase.STOPPING -> "Restarting…"
        s.linked == 0 -> "Looking for peers"
        else -> buildString {
            append(if (s.linked == 1) "1 peer" else "${s.linked} peers")
            s.bestPeer?.srttMs?.let { append(" · ping ${org.fips.node.ui.Format.ms(it)}") }
        }
    }

    private fun startTicker() {
        ticker.removeCallbacks(tick)
        shown = null
        ticker.post(tick)
    }

    private fun stopTicker() {
        ticker.removeCallbacks(tick)
    }

    companion object {
        private const val TAG = "NodeService"
        private const val CHANNEL = "node"
        private const val NOTIFICATION_ID = 1
        const val ACTION_START = "org.fips.node.START"
        const val ACTION_STOP = "org.fips.node.STOP"
        const val ACTION_RESTART = "org.fips.node.RESTART"
        private const val TICK_MS = 5_000L
    }
}
