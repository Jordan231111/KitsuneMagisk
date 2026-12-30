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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.install.allowSystemMode
import com.topjohnwu.magisk.ui.navigation.LocalNavigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.core.R as CoreR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemModeScreen(onBack: () -> Unit) {
    val monitor = runtimeMonitor()
    val status by monitor.status.collectAsStateWithLifecycle()
    val record = status.record
    val navigator = LocalNavigator.current
    var recoveryState by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(record) {
        if (record != null && recoveryState != record.state) recoveryState = null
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
            Text(stringResource(CoreR.string.runtime_title), style = MaterialTheme.typography.titleMedium)
            Text(status.connectionLabel())
            Text(stringResource(CoreR.string.system_mode_record), style = MaterialTheme.typography.titleMedium)
            Text(record?.description() ?: stringResource(CoreR.string.loading))
            if (record != null && record.state in ManagerDiagnostics.transactionStates) {
                Text(stringResource(CoreR.string.system_mode_state, record.state),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (record?.state == "ABSENT" && !Info.isSystemMode) {
                when {
                    allowSystemMode -> Text(stringResource(CoreR.string.system_mode_install_summary))
                    Info.isEmulator -> Text(stringResource(CoreR.string.system_mode_emulator_install,
                        stringResource(CoreR.string.emulator_update_runtime)))
                    else -> Text(stringResource(CoreR.string.system_mode_ordinary))
                }
            }
            Button(onClick = {
                recoveryState = null
                monitor.refresh()
            }) {
                Text(stringResource(CoreR.string.manager_refresh))
            }
            if (record?.canRecover == true) {
                if (recoveryState == record.state) {
                    MagiskDialog(
                        title = stringResource(CoreR.string.system_mode_recovery),
                        onDismissRequest = { recoveryState = null },
                        onDismiss = { recoveryState = null },
                        scrollable = true,
                        onConfirm = {
                            if (recoveryState != null && recoveryState == monitor.status.value.record?.state) {
                                recoveryState = null
                                navigator.push(Route.Flash(Const.Value.RECOVER_SYSTEM_MODE))
                            }
                        }
                    ) {
                        Text(stringResource(CoreR.string.system_mode_recovery_msg))
                    }
                }
                Button(onClick = { recoveryState = record.state }) {
                    Text(stringResource(CoreR.string.system_mode_recovery))
                }
                Text(stringResource(CoreR.string.system_mode_recovery_help))
            }
        }
    }
}
