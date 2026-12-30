package com.topjohnwu.magisk.ui.systemmode

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.topjohnwu.magisk.arch.VMFactory
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.RuntimeIdentity
import com.topjohnwu.magisk.core.ktx.getProperty
import com.topjohnwu.magisk.core.model.InstallationRecord
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.core.model.RuntimeMonitor
import com.topjohnwu.magisk.core.model.RuntimeReply
import com.topjohnwu.magisk.core.model.RuntimeStatus
import com.topjohnwu.magisk.core.utils.RootUtils

internal class RuntimeStatusViewModel : ViewModel() {
    val monitor = RuntimeMonitor(viewModelScope, Info.env.identity,
        ManagerDiagnostics::runtimeReply, ManagerDiagnostics::installationRecord)
}

@Composable
internal fun runtimeMonitor(active: Boolean = true): RuntimeMonitor {
    // The pager and System Mode use separate navigation entries but the same activity.
    val model: RuntimeStatusViewModel = viewModel(
        viewModelStoreOwner = LocalActivity.current as ComponentActivity, factory = VMFactory
    )
    if (active) {
        val connected by RootUtils.serviceConnections.collectAsStateWithLifecycle(RootUtils.hasConnectedService)
        LifecycleResumeEffect(model, connected) {
            model.monitor.refresh()
            onPauseOrDispose {}
        }
    }
    return model.monitor
}

@Composable
private fun RuntimeIdentity.versionLabel(compact: Boolean): String {
    val version = productVersion?.let { "$it ($appVersionCode)" } ?: appVersionCode.toString()
    if (compact) return version
    return compatVersionCode?.let { stringResource(R.string.runtime_version, version, it) } ?: version
}

@Composable
internal fun RuntimeStatus.connectionLabel(compact: Boolean = false): String {
    val message = when (val result = reply) {
        null -> return stringResource(R.string.loading)
        RuntimeReply.NoAccess -> stringResource(R.string.runtime_no_access)
        RuntimeReply.Unavailable -> stringResource(R.string.runtime_unavailable)
        is RuntimeReply.Answered -> {
            val response = stringResource(R.string.runtime_responding, result.identity.versionLabel(compact))
            return if (result.identity.isCompatible) response
                else response + "\n" + stringResource(R.string.runtime_incompatible)
        }
    }
    val previous = lastKnown?.versionLabel(compact) ?: Info.env.versionString.takeIf { it.isNotBlank() }
    return if (previous == null) message else message + "\n" + stringResource(R.string.runtime_previous, previous)
}

@Composable
internal fun InstallationRecord.description(): String = stringResource(when (state) {
    "ABSENT" -> R.string.system_mode_absent
    "COMMITTED" -> R.string.system_mode_pending
    "BOOT_VERIFIED" -> R.string.system_mode_verified
    "UNINSTALLED" -> R.string.system_mode_uninstalled
    "PREFLIGHTED", "STAGED" -> R.string.system_mode_incomplete
    "ROLLBACK_REQUIRED", "ROLLING_BACK", "FAILED" -> R.string.system_mode_interrupted
    ManagerDiagnostics.UNAUTHORIZED -> if (visibleFiles) R.string.system_mode_unverified_files
        else R.string.system_mode_status_unauthorized
    ManagerDiagnostics.MISSING_RECEIPT -> R.string.system_mode_missing_receipt
    else -> R.string.system_mode_unknown
})

@Composable
internal fun systemModeConfirmation(@StringRes message: Int): String {
    val text = stringResource(message)
    val muMu = remember { getProperty("init.svc.nemuinit", "").isNotEmpty() }
    return if (muMu) text + "\n\n" + stringResource(R.string.mumu_root_warning) else text
}
