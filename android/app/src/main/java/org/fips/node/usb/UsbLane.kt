package org.fips.node.usb

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.fips.node.FipsNative
import org.fips.node.Node
import org.fips.node.NodeStatus
import org.fips.node.core.NativeCore
import org.fips.node.lanes.Lane
import org.fips.node.lanes.Lanes
import org.fips.node.service.NodeService

/**
 * The USB lane: a cable to a computer running fips, or to another phone,
 * over Android Open Accessory. The link itself lives in the core; this side
 * opens what is plugged in and hands its descriptor over.
 *
 * - [UsbAccessoryActivity]: a host switched this phone into accessory mode.
 * - [UsbDeviceActivity] and [UsbHostWatcher]: this phone is host and another
 *   phone was plugged in.
 *
 * The activities are in the manifest and run whatever the switch says; with
 * the lane off (or the node off) they finish without touching the cable.
 * While the lane runs it also relinks an accessory whose link ended with the
 * cable still in (see [relink]). No runtime permissions: being started by
 * the attach intent, or the system's USB dialog, is the permission.
 */
object UsbLane : Lane {
    private const val TAG = "FipsUsb"
    override val key = "usb"
    override val title = "USB"
    override val hint = "A computer or phone on a cable."

    override fun supported(context: Context): Boolean {
        val pm = context.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_USB_ACCESSORY) ||
            pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
    }

    private val handler = Handler(Looper.getMainLooper())

    /** Touched on the main thread only. */
    private var running = false

    override fun start(context: Context) {
        val app = context.applicationContext
        handler.post {
            if (running) return@post
            running = true
            if (app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
                UsbHostWatcher.start(app)
            }
            relink.reset(app)
            handler.postDelayed(relink, RELINK_INTERVAL_MS)
            // A cable already in brings no attach intent, and a node that
            // restarted closed its link with the cable still in.
            UsbAccessoryActivity.reattachAttached(app)
            Log.i(TAG, "USB lane on")
        }
    }

    override fun stop(context: Context) {
        val app = context.applicationContext
        handler.post {
            handler.removeCallbacks(relink)
            UsbHostWatcher.stop(app)
            if (running) Log.i(TAG, "USB lane off")
            running = false
        }
        // Descriptors no node took yet would block the cable's next
        // accessory session.
        runCatching { NativeCore.usbDropPending() }
    }

    /**
     * The attach activities are enabled only while the switch is on, so with
     * it off Android doesn't offer "Open FIPS?" when a cable goes in.
     */
    override fun applySwitch(context: Context, on: Boolean) {
        val pm = context.packageManager
        val state = if (on) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        for (cls in listOf(UsbAccessoryActivity::class.java, UsbDeviceActivity::class.java)) {
            val component = android.content.ComponentName(context, cls)
            if (pm.getComponentEnabledSetting(component) != state) {
                pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
        }
    }

    /** Switched off: close the USB links now, without an unplug. One that
     *  survives shows on the switch, with a restart to drop it. */
    override fun turnedOff(context: Context) {
        runCatching { FipsNative.dropUsbLinks() }
    }

    /** Whether a cable may be handed to the core now: the user wants the
     *  node on and the lane on. Read by the attach activities, which run
     *  even when the app was not running. */
    fun wanted(context: Context): Boolean =
        Node.wantedOn(context) && Lanes.enabled(context, this) && supported(context)

    /** Bring the node up if a cable is what started the app: the descriptor
     *  just handed over waits in the core until a node takes it. */
    fun ensureNode(context: Context) {
        val phase = runCatching { NodeStatus.parse(FipsNative.status()).phase }.getOrNull()
        if (phase == NodeStatus.Phase.ON || phase == NodeStatus.Phase.STARTING) return
        Log.i(TAG, "USB cable with the node down; starting it")
        runCatching {
            context.startForegroundService(
                Intent(context, NodeService::class.java).setAction(NodeService.ACTION_START),
            )
        }.onFailure { Log.w(TAG, "could not start the node", it) }
    }

    /**
     * While the lane runs, relink an accessory whose link ended — the host
     * restarted, or the node closed it — with the phone still in accessory
     * mode. Nothing on the bus changes then, so no attach intent comes;
     * without this the link stays down until a replug.
     *
     * Not on the tick that first sees the accessory released: a pulled
     * cable ends the link at once, but Android lists the accessory for a few
     * seconds more while it leaves accessory mode, and opening it then gets
     * a session that is already over. Holding that descriptor is what made
     * a quick replug fail, because Android must open the same device to
     * start the next session. A tick later the cable's accessory is gone,
     * and one still listed really is attached.
     */
    private val relink = object : Runnable {
        private var held = false
        private var context: Context? = null

        fun reset(app: Context) {
            context = app
            held = false
        }

        override fun run() {
            val app = context ?: return
            if (!running) return
            val holds = UsbAccessoryActivity.holdsAccessory()
            if (!holds && !held) UsbAccessoryActivity.reattachAttached(app)
            held = holds
            handler.postDelayed(this, RELINK_INTERVAL_MS)
        }
    }

    private const val RELINK_INTERVAL_MS = 5_000L
}
