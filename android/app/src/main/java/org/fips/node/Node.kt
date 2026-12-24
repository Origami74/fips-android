package org.fips.node

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.fips.node.service.NodeService

/**
 * The app's view of the node: the switch and the status.
 *
 * The switch is remembered, so the node comes back after the app process is
 * restarted. The status is read from the core every second while anything
 * collects [status]; reading never waits on the node.
 */
object Node {
    private const val PREFS = "fips"
    private const val KEY_ON = "node_on"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _status = MutableStateFlow(NodeStatus())
    val status: StateFlow<NodeStatus> = _status.asStateFlow()

    /** Set when the core could not be set up; the UI shows it. */
    @Volatile
    var setupError: String? = null

    init {
        scope.launch {
            while (isActive) {
                if (_status.subscriptionCount.value > 0) refresh()
                delay(1_000)
            }
        }
    }

    /** Read the status now. */
    fun refresh() {
        if (setupError != null) {
            _status.value = NodeStatus(error = setupError)
            return
        }
        _status.value = NodeStatus.parse(FipsNative.status())
    }

    fun wantedOn(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    /** Turn the node on or off: the foreground service runs it. */
    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        val intent = Intent(context, NodeService::class.java)
        if (on) {
            context.startForegroundService(intent.setAction(NodeService.ACTION_START))
        } else {
            context.startService(intent.setAction(NodeService.ACTION_STOP))
        }
        refresh()
    }

    /**
     * Bring the node up for the process, if it is switched on, whatever
     * started the process: the app, another app binding the node, a reboot, an
     * update (Myco's `MeshStart`). Android refuses a foreground service from
     * some background starts; then the next start of the app tries again.
     */
    fun ensure(context: Context) {
        if (setupError != null || !wantedOn(context)) return
        runCatching {
            context.startForegroundService(Intent(context, NodeService::class.java).setAction(NodeService.ACTION_START))
        }.onFailure { Log.w("FipsNode", "node not started", it) }
    }

    /**
     * Add a device by its npub, and its address and nickname if they are not
     * blank. Null, or why it was refused. A running node only learns of an
     * npub without an address, and of a nickname, when it starts, so those
     * restart it.
     */
    fun addPeer(context: Context, npub: String, addr: String, name: String): String? {
        val refused = FipsNative.addPeer(npub, addr, name)
        if (refused == null && (addr.isBlank() || name.isNotBlank())) restart(context)
        refresh()
        return refused
    }

    /** Give a device another nickname, or none if [name] is blank. Null, or
     *  why it was refused. */
    fun renamePeer(context: Context, npub: String, name: String): String? {
        val refused = FipsNative.renamePeer(npub, name)
        if (refused == null) restart(context)
        refresh()
        return refused
    }

    /** Stop and start the node again (it must be wanted on). */
    fun restart(context: Context) {
        if (!wantedOn(context)) return
        context.startForegroundService(
            Intent(context, NodeService::class.java).setAction(NodeService.ACTION_RESTART),
        )
        refresh()
    }
}
