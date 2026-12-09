package org.fips.node.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import org.fips.IFipsNode
import org.fips.node.FipsNative
import org.json.JSONObject

/**
 * This phone's node, for other apps: bound with `Intent("org.fips.NODE")`,
 * guarded by [PERMISSION] (the manifest checks it at bind time; every call
 * checks it again, so a revoked grant ends a binding made before).
 *
 * An app that attaches gets a packet pipe and its own ports, and runs its own
 * netstack (fips-host's `share::Client`) on the pipe. No VPN in either app.
 * Every packet goes through the native core, which checks its source and
 * keeps each app to its ports. Apps are keyed by uid.
 *
 * From Myco (`fipsnode/FipsNodeService.kt`).
 */
class FipsNodeService : Service() {

    override fun onBind(intent: Intent): IBinder? =
        if (intent.action == ACTION && Sharing.enabled(this)) binder else null

    private val binder = object : IFipsNode.Stub() {
        override fun protocolVersion(): Int = PROTOCOL_VERSION

        override fun attach(info: Bundle): ParcelFileDescriptor? {
            val uid = caller()
            val answer = JSONObject(FipsNative.attach(uid))
            if (answer.has("error")) {
                info.putString("error", answer.getString("error"))
                return null
            }
            info.putString("grant", answer.getJSONObject("grant").toString())
            Log.i(TAG, "attached ${packageManager.getNameForUid(uid)} (uid $uid)")
            // Returned with PARCELABLE_WRITE_RETURN_VALUE, which closes our copy.
            return ParcelFileDescriptor.adoptFd(answer.getInt("fd"))
        }

        override fun request(requestJson: String): String =
            FipsNative.request(caller(), requestJson)

        override fun resolve(npub: String): String =
            request(JSONObject().put("op", "resolve").put("npub", npub).toString())

        override fun listen(port: Int): String =
            request(JSONObject().put("op", "listen").put("port", port).toString())

        override fun status(): String = request(JSONObject().put("op", "status").toString())

        override fun detach() {
            FipsNative.detach(caller())
        }

        private fun caller(): Int {
            enforceCallingPermission(PERMISSION, "using this phone's FIPS node")
            if (!Sharing.enabled(this@FipsNodeService)) {
                throw SecurityException("sharing this FIPS node is turned off")
            }
            return Binder.getCallingUid()
        }
    }

    companion object {
        private const val TAG = "FipsNodeService"
        const val ACTION = "org.fips.NODE"
        const val PERMISSION = "org.fips.permission.USE_NODE"
        const val PROTOCOL_VERSION = 1
    }
}

/** "Let other apps use this node". On by default: sharing is what this app
 *  is for, and each app still needs the user's permission. */
object Sharing {
    private const val PREFS = "fips"
    private const val KEY = "sharing"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        FipsNative.setSharing(on)
    }
}
