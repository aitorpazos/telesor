package dev.telesor.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Runtime permissions required by Telesor, grouped by feature.
 *
 * All permissions are declared in AndroidManifest.xml.
 * This helper identifies which ones need runtime grants.
 *
 * Policy notes:
 * - Location is NOT required: BLUETOOTH_SCAN is declared with
 *   neverForLocation and minSdk is 31, so BLE discovery never needs it.
 * - Notifications are requested opportunistically but never gate the flow:
 *   a foreground service runs (with a silenced notification) without it.
 * - Camera is only required on devices that actually have camera hardware.
 * - NFC is an install-time permission and never appears in the runtime gate.
 */
object PermissionHelper {

    /** BLE discovery & pairing permissions. */
    val BLE_PERMISSIONS = arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
    )

    /** Camera (provider role, only when the device has a camera). */
    val CAMERA_PERMISSIONS = arrayOf(
        Manifest.permission.CAMERA,
    )

    /** Notifications (foreground service notification) — optional. */
    val NOTIFICATION_PERMISSIONS = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        emptyArray()
    }

    fun hasCamera(context: Context): Boolean =
        context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)

    /**
     * Mandatory permissions for the provider role.
     */
    fun providerPermissions(context: Context): Array<String> =
        BLE_PERMISSIONS + if (hasCamera(context)) CAMERA_PERMISSIONS else emptyArray()

    /**
     * Mandatory permissions for the consumer role.
     */
    fun consumerPermissions(context: Context): Array<String> = BLE_PERMISSIONS

    /** Optional permissions: requested opportunistically, never gate navigation. */
    val OPTIONAL_PERMISSIONS: Array<String>
        get() = NOTIFICATION_PERMISSIONS

    /**
     * Check which permissions from the given list are not yet granted.
     */
    fun getMissingPermissions(context: Context, permissions: Array<String>): List<String> {
        return permissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Check if all permissions in the given list are granted.
     */
    fun allGranted(context: Context, permissions: Array<String>): Boolean {
        return permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
