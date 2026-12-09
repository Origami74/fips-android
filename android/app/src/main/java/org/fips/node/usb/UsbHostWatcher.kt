package org.fips.node.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Catches phones plugged in while this phone holds the USB host role, for
 * the case the manifest route cannot cover.
 *
 * Android offers an attached device to the apps whose filter matches it
 * ([UsbDeviceActivity]), with one exception: a device exposing MTP — which
 * every Android phone does, in every USB mode — gets the system's own "USB
 * device connected" notification instead, unless the user has already made
 * an app its default. Stock Android (a Pixel) does this; Samsung's build
 * offers the apps. So on a Pixel holding the host role, another phone would
 * never reach this app at all.
 *
 * The `USB_DEVICE_ATTACHED` broadcast still goes to receivers registered at
 * runtime before the system decides what to show, so with the USB lane
 * running this hears it: a phone-like device is handed to the core if the
 * app may already use it, and otherwise, unless the manifest route took it
 * within a couple of seconds, the app asks for permission (one system dialog
 * per plug: Android remembers that grant only until the device detaches) and
 * hands it over once granted. A phone already in accessory mode is left to
 * the manifest route, which always gets it. The core switches it into
 * accessory mode; it comes back as an accessory device, which exposes no
 * MTP, and the manifest route takes it from there.
 *
 * Started and stopped by [UsbLane], on the main thread.
 */
object UsbHostWatcher {
    private const val TAG = "FipsUsb"
    private const val ACTION_PERMISSION = "org.fips.node.usb.HOST_PERMISSION"

    private var receiver: BroadcastReceiver? = null

    fun start(context: Context) {
        if (receiver != null) return
        val app = context.applicationContext
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
            addAction(ACTION_PERMISSION)
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) = onBroadcast(ctx, intent)
        }
        // Not exported: the system's attach broadcast and this app's own
        // permission PendingIntent still arrive, and no other app can send
        // the permission action with a device of its choosing.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(r, filter)
        }
        receiver = r
        Log.i(TAG, "watching for USB devices while host")
    }

    fun stop(context: Context) {
        val r = receiver ?: return
        receiver = null
        handler.removeCallbacksAndMessages(null)
        runCatching { context.applicationContext.unregisterReceiver(r) }
        Log.i(TAG, "stopped watching for USB devices")
    }

    private fun onBroadcast(context: Context, intent: Intent) {
        if (receiver == null || !UsbLane.wanted(context)) return
        val device = deviceOf(intent) ?: return
        when (intent.action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                // A phone already in accessory mode exposes no MTP, so the
                // manifest's [UsbDeviceActivity] always gets it.
                if (isAccessory(device) || !looksLikePhone(device)) return
                val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
                if (usb.hasPermission(device)) {
                    handOver(context, device)
                } else {
                    // Where Android offers the phone to this app itself
                    // (Samsung does, stock Android does not), the manifest
                    // route takes it with no dialog once "Always" is set, and
                    // the switch takes it off the bus. Ask only if neither
                    // has happened shortly after: the permission this asks
                    // for lasts one attachment and cannot be remembered.
                    handler.postDelayed({ askIfUnclaimed(context, device) }, ASK_DELAY_MS)
                }
            }
            ACTION_PERMISSION -> {
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    handOver(context, device)
                } else {
                    Log.i(TAG, "permission for ${device.deviceName} declined")
                }
            }
        }
    }

    private fun askIfUnclaimed(context: Context, device: UsbDevice) {
        if (receiver == null || !UsbLane.wanted(context)) return
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val attached = usb.deviceList.values.any { it.deviceName == device.deviceName }
        if (!attached || UsbHandoff.claimed(device)) return
        if (usb.hasPermission(device)) {
            handOver(context, device)
            return
        }
        Log.i(TAG, "asking to use ${device.deviceName} as USB host")
        val pending = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_PERMISSION).setPackage(context.packageName),
            // The system adds the device and the answer as extras.
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        usb.requestPermission(device, pending)
    }

    private fun handOver(context: Context, device: UsbDevice) {
        UsbDeviceActivity.attach(context, device)
    }

    private fun deviceOf(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    /** The same rule as res/xml/usb_device_filter.xml: an MTP/PTP or adb
     *  interface, or a phone already in accessory mode. */
    private fun looksLikePhone(device: UsbDevice): Boolean {
        if (isAccessory(device)) return true
        return (0 until device.interfaceCount).any { i ->
            val itf = device.getInterface(i)
            itf.interfaceClass == 6 ||
                (itf.interfaceClass == 255 && itf.interfaceSubclass == 66) ||
                (itf.interfaceClass == 255 && itf.interfaceSubclass == 255 && itf.interfaceProtocol == 0)
        }
    }

    private fun isAccessory(device: UsbDevice): Boolean =
        device.vendorId == AOA_VID && device.productId in AOA_PIDS

    private const val AOA_VID = 0x18d1
    private val AOA_PIDS = 0x2d00..0x2d05

    /** How long after a phone attaches the manifest route has to take it
     *  before the app asks for permission itself. */
    private const val ASK_DELAY_MS = 2_000L
    private val handler = Handler(Looper.getMainLooper())
}

/**
 * One hand-over per device attachment. A device can reach the app by two
 * routes at once — the manifest's [UsbDeviceActivity] and [UsbHostWatcher]'s
 * broadcast — and handing the core the same device twice would have it
 * claim the accessory interface twice, or send the switch twice.
 */
internal object UsbHandoff {
    private const val WINDOW_MS = 5_000L
    private val recent = HashMap<String, Long>()

    /** Whether `device` was claimed within [WINDOW_MS], without claiming it. */
    @Synchronized
    fun claimed(device: UsbDevice): Boolean {
        val now = SystemClock.elapsedRealtime()
        recent.entries.removeAll { now - it.value > WINDOW_MS }
        return recent.containsKey(keyOf(device))
    }

    private fun keyOf(device: UsbDevice) = "${device.deviceName}:${device.vendorId}:${device.productId}"

    /** True the first time `device` is claimed within [WINDOW_MS]. */
    @Synchronized
    fun claim(device: UsbDevice): Boolean {
        val now = SystemClock.elapsedRealtime()
        recent.entries.removeAll { now - it.value > WINDOW_MS }
        val key = keyOf(device)
        if (recent.containsKey(key)) return false
        recent[key] = now
        return true
    }
}
