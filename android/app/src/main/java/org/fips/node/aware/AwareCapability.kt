package org.fips.node.aware

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.util.Log

/**
 * How many concurrent data paths the Wi-Fi Aware chipset supports, which caps
 * the slot pool (the node always binds four sockets).
 *
 * `getNumberOfSupportedDataPaths()` is API 33, and `getCharacteristics()` is
 * null while Wi-Fi is off: either way the answer is null and the pool stays
 * at four. Not `AwareResources.getAvailableDataPathsCount()`, which is what is
 * free right now and reported 7 free through a run of instant refusals.
 */
internal object AwareCapability {
    fun supportedDataPaths(context: Context): Int? {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val mgr = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
        val characteristics = runCatching { mgr?.characteristics }.getOrNull() ?: return null
        val paths = runCatching { characteristics.numberOfSupportedDataPaths }.getOrNull()
        if (paths == null || paths <= 0) return null
        Log.i(TAG, "chipset supports $paths concurrent Aware data paths")
        return paths
    }

    private const val TAG = "FipsAwareCap"
}
