package org.fips.node

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** Leaving FIPS out of battery optimisation, so phones that suspend background
 *  apps don't cut the radios while the screen is off. */
object Battery {
    fun exempt(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) != false

    /** Android's own dialog for it. */
    @SuppressLint("BatteryLife")
    fun ask(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
}
