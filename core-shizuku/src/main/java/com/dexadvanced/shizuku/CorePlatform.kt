package com.dexadvanced.shizuku

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import com.dexadvanced.sdk.CoreContract

/** Checks platform prerequisites without requesting permissions or binding a privileged service. */
object CorePlatform {
    data class Permissions(
        val notifications: Boolean,
        val installPackages: Boolean,
        val overlay: Boolean,
        val bluetoothConnect: Boolean,
    )

    fun permissions(context: Context) = Permissions(
        notifications = context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true,
        installPackages = context.packageManager.canRequestPackageInstalls(),
        overlay = Settings.canDrawOverlays(context),
        bluetoothConnect = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED,
    )

    fun bluetoothAdapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    fun publicDisplays(context: Context): Array<Display> =
        context.getSystemService(DisplayManager::class.java)?.displays ?: emptyArray()

    fun overlayContext(context: Context, display: Display): Context {
        check(Settings.canDrawOverlays(context)) { "Overlay permission required" }
        return context.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    }

    fun availability(context: Context, capabilityId: String): CoreContract.Availability {
        val permissions = permissions(context)
        val hardware = buildSet {
            if (context.getSystemService(DisplayManager::class.java) != null) add("display")
            if (context.getSystemService(BatteryManager::class.java) != null) add("battery")
            if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) add("bluetooth")
            if (Build.MANUFACTURER.equals("samsung", ignoreCase = true)) add("samsung")
        }
        val access = buildSet {
            if (ShizukuAccess.status() == ShizukuStatus.READY) add("shizuku")
            if (permissions.bluetoothConnect) add("bluetooth.connect")
            if (permissions.overlay) add("overlay")
            if (permissions.notifications) add("notifications")
        }
        return CoreContract.availability(CoreContract.CURRENT, capabilityId, Build.VERSION.SDK_INT, hardware, access)
    }
}
