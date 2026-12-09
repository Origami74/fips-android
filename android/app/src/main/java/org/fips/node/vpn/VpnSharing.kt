package org.fips.node.vpn

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "Let other apps use this node": the VPN that puts every app on the phone
 * on the mesh. Off by default; it takes the phone's one VPN slot.
 *
 * Turning it on goes through checks, in this order:
 *
 * 1. [otherVpnActive]: another VPN is up. Taking the slot will disconnect
 *    it, so the user is warned first.
 * 2. [consentIntent]: Android's VPN consent dialog, the first time.
 * 3. The tunnel itself: when another app's VPN is set always-on (with
 *    "block connections without VPN"), `establish()` gives nothing.
 *    [FipsVpnService] reports that as [Failure.ESTABLISH].
 *
 * Later, another VPN taking the slot is reported as [Failure.REVOKED]; the
 * switch stays on, and the tunnel comes back the next time it is started.
 */
object VpnSharing {
    private const val PREFS = "fips"
    private const val KEY = "vpn"

    enum class Failure { ESTABLISH, REVOKED }

    data class State(val up: Boolean = false, val failure: Failure? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun wanted(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun setWanted(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        if (!on) _state.value = State()
    }

    /** Whether a VPN that is not ours is up now. */
    fun otherVpnActive(context: Context): Boolean {
        if (_state.value.up) return false
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return runCatching {
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        }.getOrDefault(false)
    }

    /** The consent dialog to show, or null when this app may already run a VPN. */
    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    /** Start the tunnel if the user wants it and consent is in place. */
    fun startIfWanted(context: Context, nodeAddr: String?) {
        if (!wanted(context) || nodeAddr == null) return
        if (consentIntent(context) != null) return // needs the dialog: the UI asks
        _state.value = _state.value.copy(failure = null)
        FipsVpnService.start(context, nodeAddr)
    }

    fun stop(context: Context) {
        FipsVpnService.stop(context)
    }

    internal fun reportUp(up: Boolean) {
        _state.value = State(up = up, failure = if (up) null else _state.value.failure)
    }

    internal fun reportFailure(failure: Failure) {
        _state.value = State(up = false, failure = failure)
    }

    /** What to tell the user about [failure]. */
    fun explain(failure: Failure): String = when (failure) {
        Failure.ESTABLISH ->
            "Android didn't give FIPS the VPN. Another app's VPN is probably set to always-on: " +
                "turn that off in Settings › Network › VPN, then try again."
        Failure.REVOKED ->
            "Another VPN took over, so other apps are off the mesh. Turn this off and on to take it back."
    }
}
