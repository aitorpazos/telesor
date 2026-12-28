package dev.telesor.util

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

private const val TAG = "BatteryHelper"

/**
 * Utility to request battery optimization exemption.
 *
 * When Telesor is streaming in the background, Android may kill the
 * foreground service if the app is battery-optimized. Requesting
 * exemption ensures the streaming session stays alive.
 */
object BatteryOptimizationHelper {

    /**
     * Check if the app is already exempt from battery optimization.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Launch the battery optimization settings screen.
     *
     * Deliberately uses ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS (the list
     * screen) instead of ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS: the
     * direct-request dialog requires the REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
     * permission, which is not justified for this app and would burden store
     * review. The user grants the exemption themselves from the list.
     */
    fun requestExemption(context: Context) {
        if (isIgnoringBatteryOptimizations(context)) {
            Log.i(TAG, "Already exempt from battery optimization")
            return
        }

        try {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot open battery optimization settings", e)
        }
    }
}
