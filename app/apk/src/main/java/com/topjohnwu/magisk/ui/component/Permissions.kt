package com.topjohnwu.magisk.ui.component

import android.Manifest.permission.REQUEST_INSTALL_PACKAGES
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.utils.RequestInstall

// MediaStoreUtils writes to public storage directly through Android 10.
internal fun missingOutputPermission(
    sdk: Int,
    installManager: Boolean,
    granted: (String) -> Boolean
): String? = when {
    sdk < Build.VERSION_CODES.R && !granted(WRITE_EXTERNAL_STORAGE) -> WRITE_EXTERNAL_STORAGE
    installManager && sdk >= Build.VERSION_CODES.O && !granted(REQUEST_INSTALL_PACKAGES) -> REQUEST_INSTALL_PACKAGES
    else -> null
}

@Composable
fun rememberExternalStoragePermissionLauncher(
    installManager: Boolean = false,
    onGranted: () -> Unit
): () -> Unit {
    val context = LocalContext.current
    fun missing() = missingOutputPermission(Build.VERSION.SDK_INT, installManager) { permission ->
        if (permission == REQUEST_INSTALL_PACKAGES) {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && context.packageManager.canRequestPackageInstalls()
        } else context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
    fun finish(permission: String?) {
        when (permission) {
            null -> onGranted()
            REQUEST_INSTALL_PACKAGES -> context.toast(R.string.install_unknown_denied, Toast.LENGTH_SHORT)
            else -> context.toast(R.string.external_rw_permission_denied, Toast.LENGTH_SHORT)
        }
    }
    val install = if (installManager) {
        rememberLauncherForActivityResult(RequestInstall()) {
            // Some Settings implementations return RESULT_CANCELED even after a grant.
            finish(missing())
        }
    } else null
    fun afterStorage(permission: String?) {
        if (permission == REQUEST_INSTALL_PACKAGES && install != null) {
            if (!launchSystemDialog { install.launch(Unit) }) finish(permission)
        } else finish(permission)
    }
    val storage = rememberPermissionRequest { granted ->
        if (granted) afterStorage(missing()) else finish(WRITE_EXTERNAL_STORAGE)
    }
    return {
        val permission = missing()
        if (permission == WRITE_EXTERNAL_STORAGE) storage(permission) else afterStorage(permission)
    }
}

internal fun launchSystemDialog(launch: () -> Unit): Boolean = try {
    launch()
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

// An unavailable permission controller cannot deliver a result. Use the same
// denial path as the system dialog and leave a successful launch to Android.
internal fun guardedPermissionRequest(
    launch: (String) -> Unit,
    onResult: (Boolean) -> Unit,
): (String) -> Unit = { permission ->
    if (!launchSystemDialog { launch(permission) }) onResult(false)
}

@Composable
internal fun rememberPermissionRequest(onResult: (Boolean) -> Unit): (String) -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), onResult)
    val callback = rememberUpdatedState(onResult)
    return remember(launcher) {
        guardedPermissionRequest({ launcher.launch(it) }) { callback.value(it) }
    }
}

@Composable
internal fun rememberFilePicker(type: String, onResult: (Uri?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent(), onResult)
    val callback = rememberUpdatedState(onResult)
    return remember(context, picker, type) {
        {
            if (!launchSystemDialog { picker.launch(type) }) {
                context.toast(R.string.app_not_found, Toast.LENGTH_SHORT)
                callback.value(null)
            }
        }
    }
}
