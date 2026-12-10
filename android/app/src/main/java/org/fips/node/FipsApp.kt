package org.fips.node

import android.app.Application
import android.util.Log
import org.fips.node.service.Sharing

class FipsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // No-backup storage: the node key must not be restored onto a second
        // phone, which would be the same node twice on the mesh.
        val error = runCatching { FipsNative.init(noBackupFilesDir.absolutePath) }
            .getOrElse { it.message ?: it.toString() }
        if (error != null) {
            Log.e(TAG, "native core not set up: $error")
            Node.setupError = error
            return
        }
        FipsNative.setSharing(Sharing.enabled(this))
        // Components that follow a lane switch (the USB attach screens).
        org.fips.node.lanes.Lanes.applySwitches(this)
        Node.ensure(this)
    }

    companion object {
        private const val TAG = "FipsApp"
    }
}
