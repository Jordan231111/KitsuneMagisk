package com.topjohnwu.magisk.core.base

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.REQUEST_INSTALL_PACKAGES
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.app.Activity
import android.content.ActivityNotFoundException
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import com.topjohnwu.magisk.core.ktx.reflectField
import com.topjohnwu.magisk.core.utils.RequestAuthentication
import com.topjohnwu.magisk.core.utils.RequestInstall

interface UntrackedActivity

interface IActivityExtension {
    val extension: ActivityExtension
    fun withPermission(permission: String, callback: (Boolean) -> Unit) {
        extension.withPermission(permission, callback)
    }
    fun withAuthentication(callback: (Boolean) -> Unit) {
        extension.withAuthentication(callback)
    }
}

class ActivityExtension(private val activity: ComponentActivity) {

    private var permissionCallback: ((Boolean) -> Unit)? = null
    private val requestPermission = activity.registerForActivityResult(RequestPermission()) {
        permissionCallback?.invoke(it)
        permissionCallback = null
    }

    private var installCallback: ((Boolean) -> Unit)? = null
    private val requestInstall = activity.registerForActivityResult(RequestInstall()) {
        val callback = installCallback
        installCallback = null
        // Android Settings can return RESULT_CANCELED after granting the app-op.
        callback?.invoke(Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            activity.packageManager.canRequestPackageInstalls())
    }

    private var authenticateCallback: ((Boolean) -> Unit)? = null
    private val requestAuthenticate = activity.registerForActivityResult(RequestAuthentication()) {
        val callback = authenticateCallback
        authenticateCallback = null
        callback?.invoke(it)
    }

    fun withPermission(permission: String, callback: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            permission == WRITE_EXTERNAL_STORAGE) {
            // We do not need external rw on R+
            callback(true)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
            permission == POST_NOTIFICATIONS) {
            // All apps have notification permissions before T
            callback(true)
            return
        }
        if (permission == REQUEST_INSTALL_PACKAGES) {
            installCallback = callback
            try {
                requestInstall.launch(Unit)
            } catch (_: ActivityNotFoundException) {
                installCallback = null
                callback(false)
            } catch (_: SecurityException) {
                installCallback = null
                callback(false)
            }
        } else {
            permissionCallback = callback
            requestPermission.launch(permission)
        }
    }

    fun withAuthentication(callback: (Boolean) -> Unit) {
        if (authenticateCallback != null) {
            callback(false)
            return
        }
        authenticateCallback = callback
        try {
            requestAuthenticate.launch(Unit)
        } catch (_: ActivityNotFoundException) {
            authenticateCallback = null
            callback(false)
        } catch (_: SecurityException) {
            authenticateCallback = null
            callback(false)
        }
    }
}

val Activity.launchPackage: String? get() {
    return if (Build.VERSION.SDK_INT >= 34) {
        launchedFromPackage
    } else {
        Activity::class.java.reflectField("mReferrer").get(this) as String?
    }
}

fun Activity.relaunch() {
    // Starting a singleTask activity again delivers onNewIntent to this same
    // instance; finishing it would close the launcher instead of refreshing it.
    recreate()
}
