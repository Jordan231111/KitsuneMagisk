package com.topjohnwu.magisk.ui.component

import android.Manifest.permission.REQUEST_INSTALL_PACKAGES
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.tasks.AppMigration
import com.topjohnwu.magisk.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException

@Composable
internal fun rememberAppMigrationAction(isHidden: Boolean): (() -> Unit)? {
    val activity = LocalActivity.current as? MainActivity ?: return null
    if (!Info.env.isActive || Const.USER_ID != 0) return null

    val scope = rememberCoroutineScope()
    val loading = rememberLoadingDialog()
    var showDialog by rememberSaveable { mutableStateOf(false) }
    if (showDialog) {
        val defaultName = stringResource(R.string.settings)
        var name by rememberSaveable { mutableStateOf(defaultName) }
        val validName = name.isNotBlank() && name.length <= AppMigration.MAX_LABEL_LENGTH
        MagiskDialog(
            onDismissRequest = { showDialog = false },
            title = stringResource(if (isHidden) R.string.settings_restore_app_title else R.string.settings_hide_app_title),
            confirmText = stringResource(android.R.string.ok),
            confirmEnabled = isHidden || validName,
            onConfirm = {
                showDialog = false
                scope.launch {
                    val success = loading.withLoading {
                        withContext(Dispatchers.IO) {
                            try {
                                if (isHidden) AppMigration.restoreApp(activity)
                                else AppMigration.patchAndHide(activity, name)
                            } catch (e: IOException) {
                                Timber.e(e)
                                false
                            }
                        }
                    }
                    if (!success) activity.toast(R.string.failure, Toast.LENGTH_LONG)
                }
            },
            dismissText = stringResource(android.R.string.cancel),
            onDismiss = { showDialog = false },
        ) {
            if (isHidden) {
                Text(stringResource(R.string.restore_app_confirmation))
            } else {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.settings_app_name_hint)) },
                    isError = !validName
                )
            }
        }
    }
    return {
        activity.extension.withPermission(REQUEST_INSTALL_PACKAGES) { granted ->
            if (granted) showDialog = true
            else activity.toast(R.string.install_unknown_denied, Toast.LENGTH_SHORT)
        }
    }
}
