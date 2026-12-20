package com.minavigatering.probe.navigation

import android.content.pm.PackageManager
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Wraps Shizuku availability and permission checks so [FluidCloudReader] can
 * decide whether to spawn logcat via Shizuku (shell UID, can read all logs)
 * or fall back to the app's own UID (can only read its own logs).
 *
 * On OPPO/ColorOS, SELinux blocks `untrusted_app` from reading other apps'
 * logcat even with READ_LOGS granted.  Shizuku runs the command as the shell
 * user (UID 2000), which is in the `log` group and can read the full logcat
 * stream including the Seedling SDK's fluid-cloud payloads.
 */
object ShizukuManager {
    private const val TAG = "ShizukuManager"
    private const val REQUEST_CODE = 1001

    /** True when the Shizuku binder is alive (Shizuku is installed and running). */
    val isAvailable: Boolean
        get() = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) { false }

    /** True when the user has granted our app permission to run commands via Shizuku. */
    val hasPermission: Boolean
        get() = try {
            isAvailable && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        Log.i(TAG, "Shizuku permission result: grantResult=$grantResult")
    }

    /**
     * Initializes Shizuku listeners.  Call once from [AmapNotificationService.onListenerConnected].
     */
    fun init() {
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
            Log.i(TAG, "Initialized (available=$isAvailable, hasPermission=$hasPermission)")
        } catch (e: Exception) {
            Log.w(TAG, "Init failed: ${e.message}")
        }
    }

    /**
     * Requests permission if not yet granted.  Safe to call repeatedly; if the
     * user already granted, this is a no-op.
     */
    fun requestPermissionIfNeeded() {
        if (!isAvailable) {
            Log.i(TAG, "Shizuku not available (not installed or not running)")
            return
        }
        try {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(REQUEST_CODE)
                Log.i(TAG, "Requested Shizuku permission")
            } else {
                Log.i(TAG, "Shizuku permission already granted")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request Shizuku permission: ${e.message}")
        }
    }

    /**
     * Spawns a process via Shizuku (running as shell UID).  Returns the
     * [Process] just like [Runtime.exec], or `null` if Shizuku is unavailable
     * or unauthorised.
     *
     * Uses Shizuku API v12.2.0 where newProcess is still public.  v13 made it
     * private (requires reflection) and v14 will remove it entirely, at which
     * point we'd need to migrate to UserService (AIDL binder).
     */
    fun newProcess(cmd: Array<String>): Process? {
        if (!hasPermission) return null
        return try {
            Shizuku.newProcess(cmd, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku.newProcess failed: ${e.message}")
            null
        }
    }
}
