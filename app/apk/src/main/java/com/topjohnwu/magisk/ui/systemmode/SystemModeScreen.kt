package com.topjohnwu.magisk.ui.systemmode

import android.system.ErrnoException
import android.system.Os
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.ui.component.rememberConfirmDialog
import com.topjohnwu.magisk.ui.install.allowSystemMode
import com.topjohnwu.magisk.ui.navigation.LocalNavigator
import com.topjohnwu.magisk.ui.navigation.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.topjohnwu.magisk.core.R as CoreR

internal suspend fun hasVisibleSystemModeFiles(): Boolean = withContext(Dispatchers.IO) {
    listOf("magisk", "magisk.rc", "hw/magisk.rc", "00-kitsune-magisk-rescue.rc",
        "hw/00-kitsune-magisk-rescue.rc", ".kitsune-system-mode-rescue", "hw/.kitsune-system-mode-rescue"
    ).any { name ->
        try {
            Os.lstat("/system/etc/init/$name")
            true
        } catch (_: ErrnoException) {
            false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemModeScreen(onBack: () -> Unit) {
    var state by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val navigator = LocalNavigator.current
    val resources = LocalResources.current
    val recovery = rememberConfirmDialog(onConfirm = { navigator.push(Route.Flash(Const.Value.RECOVER_SYSTEM_MODE)) })
    val rooted = Info.isRooted
    LaunchedEffect(rooted) { if (rooted) state = ManagerDiagnostics.systemState() }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(CoreR.string.system_mode_title)) }, navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(CoreR.string.back))
            }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!rooted) {
                Text(stringResource(CoreR.string.system_mode_unverified_files))
                return@Column
            }
            val missingReceipt = state == ManagerDiagnostics.MISSING_RECEIPT
            if (missingReceipt) {
                Text(stringResource(CoreR.string.system_mode_missing_receipt))
            } else {
                if (Info.isSystemMode) Text(stringResource(CoreR.string.system_mode_running))
                Text(stringResource(CoreR.string.system_mode_state, state ?: stringResource(CoreR.string.loading)))
                when {
                    allowSystemMode -> Text(stringResource(CoreR.string.system_mode_install_summary))
                    Info.isEmulator && !Info.isSystemMode -> Text(stringResource(
                        CoreR.string.system_mode_emulator_install, stringResource(CoreR.string.emulator_update_runtime)))
                    else -> Text(stringResource(CoreR.string.system_mode_ordinary))
                }
            }
            Button(onClick = { scope.launch { state = ManagerDiagnostics.systemState() } }) {
                Text(stringResource(CoreR.string.manager_refresh))
            }
            if (state != null && state != "ABSENT" && !missingReceipt) {
                Button(onClick = { recovery.showConfirm(
                    title = resources.getString(CoreR.string.system_mode_recovery),
                    content = resources.getString(CoreR.string.system_mode_recovery_msg)) }) {
                    Text(stringResource(CoreR.string.system_mode_recovery))
                }
                Text(stringResource(CoreR.string.system_mode_recovery_help))
            }
        }
    }
}
