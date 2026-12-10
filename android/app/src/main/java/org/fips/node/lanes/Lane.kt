package org.fips.node.lanes

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.provider.Settings
import org.fips.node.ap.ApRadio

/**
 * One way this phone reaches its neighbours: a radio (or the LAN) that finds
 * peers and carries their links. The node's side of every lane is always
 * there; a lane's switch only starts and stops the app's half, so flipping one
 * never restarts the node or drops the links on the others.
 */
interface Lane {
    /** Stable id, also the pref key: "lan", "ble", "aware", "usb". */
    val key: String

    /** Shown on the switch. */
    val title: String

    /** One line under the title. */
    val hint: String

    /** On when the user has never touched the switch. */
    val defaultOn: Boolean get() = true

    /** Whether this phone has the hardware (Wi-Fi Aware is optional). */
    fun supported(context: Context): Boolean = true

    /** What the lane needs from the user before it can work: runtime
     *  permissions, and system settings such as location. */
    fun requirements(context: Context): List<Requirement> = emptyList()

    /** Start the radio. Called with the node on and permissions granted. */
    fun start(context: Context)

    fun stop(context: Context)

    /** Bring app state in line with the switch (e.g. which components are
     *  enabled). Called at launch and on every flip; must be idempotent. */
    fun applySwitch(context: Context, on: Boolean) {}

    /** The user switched the lane off (after [stop]). */
    fun turnedOff(context: Context) {}
}

/**
 * Something a lane needs: a runtime permission (granted through Android's
 * dialog) or a system setting (opened for the user to change).
 */
sealed class Requirement {
    abstract val label: String
    abstract val why: String
    abstract fun met(context: Context): Boolean

    /** Runtime permissions asked for together (fine location goes with
     *  coarse). */
    data class Permission(
        override val label: String,
        override val why: String,
        val names: List<String>,
    ) : Requirement() {
        override fun met(context: Context) =
            names.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    /** A system switch the app can't flip, only open. */
    data class Setting(
        override val label: String,
        override val why: String,
        val intent: Intent,
        val button: String = "Turn on",
        val check: (Context) -> Boolean,
    ) : Requirement() {
        override fun met(context: Context) = check(context)
    }

    companion object {
        /** Location services on: on Android 10–11 BLE scans return nothing
         *  without it, and up to 12 Wi-Fi Aware won't run. */
        fun locationOn(why: String) = Setting(
            label = "Location is off",
            why = why,
            intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS),
            check = { ctx -> ctx.getSystemService(LocationManager::class.java)?.isLocationEnabled ?: true },
        )

        /** Location permission, fine with coarse (from 31 fine alone is
         *  ignored). */
        fun location(why: String) = Permission(
            label = "Location",
            why = why,
            names = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
    }
}

/** The LAN lane: mDNS on the Wi-Fi, links over UDP 4871. */
object LanLane : Lane {
    override val key = "lan"
    override val title = "LAN"
    override val hint = "Neighbours on the same Wi-Fi, found by mDNS."

    /** The Wi-Fi watch and the socket pin stay for the life of the process;
     *  the switch is the browse and the advert. */
    override fun start(context: Context) {
        ApRadio.ensureStarted(context)
        ApRadio.setEnabled(true)
    }

    override fun stop(context: Context) = ApRadio.setEnabled(false)
}

/**
 * Every lane, their switches, and starting and stopping the ones that are on.
 */
object Lanes {
    private const val PREFS = "fips"

    val all: List<Lane> = listOf(
        LanLane,
        org.fips.node.ble.BleLane,
        org.fips.node.aware.AwareLane,
        org.fips.node.usb.UsbLane,
    )

    fun byKey(key: String): Lane? = all.firstOrNull { it.key == key }

    fun enabled(context: Context, lane: Lane): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("lane.${lane.key}", lane.defaultOn)

    fun setEnabled(context: Context, lane: Lane, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("lane.${lane.key}", on).apply()
        lane.applySwitch(context, on && lane.supported(context))
    }

    /** At launch: every lane's app state matches its switch. */
    fun applySwitches(context: Context) {
        all.forEach { runCatching { it.applySwitch(context, enabled(context, it) && it.supported(context)) } }
    }

    /** Every runtime permission the lane needs is granted. Settings (like
     *  location) don't block a start: the radio waits for them. */
    fun permitted(context: Context, lane: Lane): Boolean =
        lane.requirements(context).filterIsInstance<Requirement.Permission>().all { it.met(context) }

    /** The permissions still missing, for one dialog on switch-on. */
    fun missingPermissions(context: Context, lane: Lane): List<String> =
        lane.requirements(context).filterIsInstance<Requirement.Permission>()
            .filterNot { it.met(context) }.flatMap { it.names }

    /** Every runtime permission a switched-on lane still lacks. */
    fun allMissing(context: Context): List<String> =
        all.filter { enabled(context, it) && it.supported(context) }
            .flatMap { missingPermissions(context, it) }.distinct()

    /**
     * [names] plus every other missing permission, of any switched-on lane,
     * in the same Android permission group. Asked for together they are one
     * prompt ("Nearby devices" covers Bluetooth and Wi-Fi Aware alike), so
     * one Grant clears every line it would have cleared anyway.
     */
    fun withGroupmates(context: Context, names: List<String>): List<String> {
        val groups = names.mapNotNull { groupOf(it) }.toSet()
        val mates = allMissing(context).filter { groupOf(it) in groups }
        return (names + mates).distinct()
    }

    /** Android's permission group for the ones lanes use (the platform no
     *  longer reports it through PackageManager). */
    fun groupOf(permission: String): String? = when (permission) {
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.NEARBY_WIFI_DEVICES,
        -> "nearby"
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        -> "location"
        else -> null
    }

    /** Whether the lane would run now: switched on, supported, permitted. */
    fun runnable(context: Context, lane: Lane): Boolean =
        enabled(context, lane) && lane.supported(context) && permitted(context, lane)

    /** With the node on: start every lane that is runnable. */
    fun startAll(context: Context) {
        all.filter { runnable(context, it) }.forEach { lane ->
            runCatching { lane.start(context) }
        }
    }

    fun stopAll(context: Context) {
        all.forEach { runCatching { it.stop(context) } }
    }
}
