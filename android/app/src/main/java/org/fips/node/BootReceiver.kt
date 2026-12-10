package org.fips.node

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the node after a reboot (and after the app is updated), if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Node.ensure(context)
        }
    }
}
