package com.topjohnwu.magisk.ui.systemmode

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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.core.utils.RootUtils
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.install.allowSystemMode
import com.topjohnwu.magisk.ui.navigation.LocalNavigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.core.R as CoreR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemModeScreen(onBack: () -> Unit) {
    var state by remember { mutableStateOf<String?>(null) }
    var visibleFiles by remember { mutableStateOf(false) }
    var refreshRequest by remember { mutableIntStateOf(0) }
    val navigator = LocalNavigator.current
    var recoveryState by rememberSaveable { mutableStateOf<String?>(null) }
    val rooted = Info.isRooted
    val serviceConnected by RootUtils.serviceConnections.collectAsStateWithLifecycle(RootUtils.hasConnectedService)
    LaunchedEffect(rooted, serviceConnected, refreshRequest) {
        val result = ManagerDiagnostics.systemState()
        if (result == ManagerDiagnostics.UNAUTHORIZED) {
            visibleFiles = ManagerDiagnostics.hasVisibleSystemModeFiles()
        }
        if (recoveryState != result) recoveryState = null
        state = result
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(CoreR.string.system_mode_title)) }, navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(CoreR.string.back))
            }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val unauthorized = state == ManagerDiagnostics.UNAUTHORIZED
            val missingReceipt = state == ManagerDiagnostics.MISSING_RECEIPT
            if (state == null) {
                Text(stringResource(CoreR.string.loading))
            } else if (unauthorized) {
                Text(stringResource(if (visibleFiles) CoreR.string.system_mode_unverified_files
                    else CoreR.string.system_mode_status_unauthorized))
            } else if (missingReceipt) {
                Text(stringResource(CoreR.string.system_mode_missing_receipt))
            } else {
                if (Info.isSystemMode) Text(stringResource(CoreR.string.system_mode_running))
                Text(stringResource(CoreR.string.system_mode_state, state.orEmpty()))
                when {
                    allowSystemMode -> Text(stringResource(CoreR.string.system_mode_install_summary))
                    Info.isEmulator && !Info.isSystemMode -> Text(stringResource(
                        CoreR.string.system_mode_emulator_install, stringResource(CoreR.string.emulator_update_runtime)))
                    else -> Text(stringResource(CoreR.string.system_mode_ordinary))
                }
            }
            Button(onClick = { refreshRequest++ }) {
                Text(stringResource(CoreR.string.manager_refresh))
            }
            if (state != null && state != "ABSENT" && !missingReceipt && !unauthorized) {
                if (recoveryState == state) {
                    MagiskDialog(
                        title = stringResource(CoreR.string.system_mode_recovery),
                        onDismissRequest = { recoveryState = null },
                        onDismiss = { recoveryState = null },
                        onConfirm = {
                            if (recoveryState != null && recoveryState == state) {
                                recoveryState = null
                                navigator.push(Route.Flash(Const.Value.RECOVER_SYSTEM_MODE))
                            }
                        }
                    ) {
                        Text(stringResource(CoreR.string.system_mode_recovery_msg))
                    }
                }
                Button(onClick = { recoveryState = state }) {
                    Text(stringResource(CoreR.string.system_mode_recovery))
                }
                Text(stringResource(CoreR.string.system_mode_recovery_help))
            }
        }
    }
}
