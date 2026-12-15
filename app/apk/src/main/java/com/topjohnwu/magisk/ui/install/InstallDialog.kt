package com.topjohnwu.magisk.ui.install

import android.net.Uri
import android.os.Parcelable
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.core.layout.WindowSizeClass
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.repository.FirmwareCrawler
import com.topjohnwu.magisk.ui.component.ConfirmResult
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.component.MarkdownText
import com.topjohnwu.magisk.ui.component.SettingsArrow
import com.topjohnwu.magisk.ui.component.SettingsSwitch
import com.topjohnwu.magisk.ui.component.rememberConfirmDialog
import com.topjohnwu.magisk.ui.component.rememberExternalStoragePermissionLauncher
import com.topjohnwu.magisk.ui.component.rememberFilePicker
import com.topjohnwu.magisk.ui.component.verticalScrollbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import com.topjohnwu.magisk.core.R as CoreR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstallDialog(
    show: Boolean,
    onDismiss: () -> Unit,
    installVm: InstallViewModel,
    modifier: Modifier = Modifier
) {
    val installUiState by installVm.uiState.collectAsStateWithLifecycle()
    var showDownloadDialog by rememberSaveable { mutableStateOf(false) }
    // The picker outlives the options dialog and can return to a new process.
    var choices by rememberSaveable { mutableStateOf(InstallChoices()) }
    fun applyChoices() {
        if (!installVm.skipOptions) choices.applyVisible(!Info.isSAR, Info.isFDE, !Info.ramdisk)
    }
    val filePicker = rememberFilePicker("*/*") { uri ->
        if (uri != null) {
            applyChoices()
            installVm.onPatchFileSelected(uri)
        }
    }

    val secondSlotDialog = rememberConfirmDialog()
    val secondSlotTitle = stringResource(android.R.string.dialog_alert_title)
    val secondSlotMsg = stringResource(CoreR.string.install_inactive_slot_msg)
    val systemModeDialog = rememberConfirmDialog()
    val systemModeMsg = stringResource(
        if (installUiState.method == InstallViewModel.Method.SYSTEM_MODE_RECOVERY)
            CoreR.string.system_mode_recovery_msg else CoreR.string.system_mode_warning
    )

    LaunchedEffect(installUiState.showSystemModeWarning) {
        if (installUiState.showSystemModeWarning) {
            val result = systemModeDialog.awaitConfirm(title = secondSlotTitle, content = systemModeMsg)
            installVm.onSystemModeWarningConsumed()
            if (result == ConfirmResult.Confirmed) {
                installVm.install()
            }
        }
    }

    LaunchedEffect(installUiState.requestFilePicker) {
        if (installUiState.requestFilePicker) {
            installVm.onFilePickerConsumed()
            filePicker()
        }
    }

    LaunchedEffect(installUiState.showSecondSlotWarning) {
        if (installUiState.showSecondSlotWarning) {
            val result = secondSlotDialog.awaitConfirm(title = secondSlotTitle, content = secondSlotMsg)
            installVm.onSecondSlotWarningConsumed()
            if (result == ConfirmResult.Confirmed) {
                installVm.install()
            }
        }
    }

    LaunchedEffect(installUiState.showDownloadDialog) {
        if (installUiState.showDownloadDialog) {
            showDownloadDialog = true
            installVm.onDownloadDialogConsumed()
        }
    }

    if (showDownloadDialog) {
        DownloadComposableDialog(
            onDismiss = { showDownloadDialog = false },
            onConfirm = { url ->
                showDownloadDialog = false
                applyChoices()
                installVm.onDownloadUrlSelected(url)
            }
        )
    }

    val fullScreen = !currentWindowAdaptiveInfo().windowSizeClass
        .isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
    if (show) {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false
            )
        ) {
            // The edge-to-edge dialog owns a window separate from the activity.
            if (fullScreen) {
                val view = LocalView.current
                val window = (view.parent as? DialogWindowProvider)?.window
                val lightTop = MaterialTheme.colorScheme.surface.luminance() > 0.5f
                val lightBottom = MaterialTheme.colorScheme.background.luminance() > 0.5f
                if (window != null) {
                    DisposableEffect(view, window, lightTop, lightBottom) {
                        val controller = WindowCompat.getInsetsController(window, view)
                        val oldTop = controller.isAppearanceLightStatusBars
                        val oldBottom = controller.isAppearanceLightNavigationBars
                        controller.isAppearanceLightStatusBars = lightTop
                        controller.isAppearanceLightNavigationBars = lightBottom
                        onDispose {
                            controller.isAppearanceLightStatusBars = oldTop
                            controller.isAppearanceLightNavigationBars = oldBottom
                        }
                    }
                }
            }
            val scrollState = rememberScrollState()
            Scaffold(
                modifier = if (fullScreen) modifier.fillMaxSize() else modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(24.dp)
                    .widthIn(max = 560.dp)
                    .heightIn(max = 800.dp)
                    .clip(RoundedCornerShape(28.dp)),
                contentWindowInsets = WindowInsets.safeDrawing,
                containerColor = if (fullScreen) MaterialTheme.colorScheme.background
                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                topBar = {
                    TopAppBar(
                        title = { Text(stringResource(CoreR.string.install)) },
                        navigationIcon = {
                            IconButton(onClick = onDismiss) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(android.R.string.cancel)
                                )
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = if (fullScreen) MaterialTheme.colorScheme.surface
                                else MaterialTheme.colorScheme.surfaceContainerHigh
                        )
                    )
                }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .verticalScrollbar(scrollState, contentPadding = PaddingValues(vertical = 12.dp))
                        .verticalScroll(scrollState)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    if (!installVm.skipOptions) {
                        InstallOptionsSection(choices, onChange = {
                            choices = it
                            applyChoices()
                        })
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        ),
                    ) {
                        SettingsArrow(
                            title = stringResource(CoreR.string.select_patch_file),
                            onClick = rememberExternalStoragePermissionLauncher {
                                onDismiss()
                                installVm.selectMethod(InstallViewModel.Method.PATCH)
                            },
                        )

                        SettingsArrow(
                            title = stringResource(CoreR.string.download_patch_file),
                            onClick = rememberExternalStoragePermissionLauncher {
                                onDismiss()
                                installVm.selectMethod(InstallViewModel.Method.DOWNLOAD)
                            },
                        )

                        if (installVm.isRooted && !Info.isSystemMode) {
                            SettingsArrow(
                                title = stringResource(if (Info.isEmulator) CoreR.string.emulator_update_runtime else CoreR.string.direct_install),
                                summary = if (Info.isEmulator) stringResource(CoreR.string.emulator_update_runtime_summary) else null,
                                onClick = {
                                    applyChoices()
                                    onDismiss()
                                    installVm.selectMethod(InstallViewModel.Method.DIRECT)
                                    installVm.install()
                                },
                            )
                        }

                        if (!installVm.noSecondSlot) {
                            SettingsArrow(
                                title = stringResource(CoreR.string.install_inactive_slot),
                                onClick = {
                                    applyChoices()
                                    onDismiss()
                                    installVm.selectMethod(InstallViewModel.Method.INACTIVE_SLOT)
                                },
                            )
                        }

                        if (allowSystemMode) {
                            SettingsArrow(
                                title = stringResource(CoreR.string.direct_install_system_mode),
                                onClick = {
                                    onDismiss()
                                    installVm.selectMethod(InstallViewModel.Method.SYSTEM_MODE)
                                },
                            )
                            if (Info.isSystemMode) {
                                SettingsArrow(
                                    title = stringResource(CoreR.string.system_mode_recovery),
                                    onClick = {
                                        onDismiss()
                                        installVm.selectMethod(InstallViewModel.Method.SYSTEM_MODE_RECOVERY)
                                    },
                                )
                            }
                        }
                    }

                    if (installUiState.notes.isNotEmpty()) {
                        Text(
                            text = stringResource(CoreR.string.app_changelog),
                            style = MaterialTheme.typography.titleMedium
                        )
                        MarkdownText(installUiState.notes)
                    }
                }
            }
        }
    }
}

// Only user edits survive recreation. Hidden controls keep the current device presets.
@Parcelize
internal data class InstallChoices(
    val keepVerity: Boolean? = null,
    val keepEnc: Boolean? = null,
    val recovery: Boolean? = null,
) : Parcelable {
    fun applyVisible(showVerity: Boolean, showEnc: Boolean, showRecovery: Boolean) {
        if (showVerity && keepVerity != null) Config.keepVerity = keepVerity
        if (showEnc && keepEnc != null) Config.keepEnc = keepEnc
        if (showRecovery && recovery != null) Config.recovery = recovery
    }
}

@Composable
private fun InstallOptionsSection(
    choices: InstallChoices,
    onChange: (InstallChoices) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        if (!Info.isSAR) {
            SettingsSwitch(
                title = stringResource(CoreR.string.keep_dm_verity),
                checked = choices.keepVerity ?: Config.keepVerity,
                onCheckedChange = { onChange(choices.copy(keepVerity = it)) }
            )
        }
        if (Info.isFDE) {
            SettingsSwitch(
                title = stringResource(CoreR.string.keep_force_encryption),
                checked = choices.keepEnc ?: Config.keepEnc,
                onCheckedChange = { onChange(choices.copy(keepEnc = it)) }
            )
        }
        if (!Info.ramdisk) {
            SettingsSwitch(
                title = stringResource(CoreR.string.recovery_mode),
                checked = choices.recovery ?: Config.recovery,
                onCheckedChange = { onChange(choices.copy(recovery = it)) }
            )
        }
    }
}

// Keep saved text within the transfer handoff budget. Reject the whole edit,
// including a long signed URL whose prefix would itself be a valid URL.
internal const val MAX_FIRMWARE_URL_LENGTH = 65_536

@Parcelize
internal data class FirmwareUrlDraft(val text: String = "", val overflow: Boolean = false) : Parcelable {
    fun edit(value: String) = if (value.length > MAX_FIRMWARE_URL_LENGTH) {
        copy(overflow = true)
    } else {
        FirmwareUrlDraft(value)
    }

    fun parse(): Uri? {
        if (overflow || text.length > MAX_FIRMWARE_URL_LENGTH) return null
        val uri = text.trim().toUri()
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.host.isNullOrEmpty() || uri.path.isNullOrEmpty()) return null
        return uri
    }
}

@Composable
fun DownloadComposableDialog(
    onDismiss: () -> Unit,
    onConfirm: (Uri) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    var candidate by remember { mutableStateOf<FirmwareCrawler.Candidate?>(null) }
    LaunchedEffect(Unit) {
        if (Info.isGooglebook || Info.isPixel) {
            candidate = withContext(Dispatchers.IO) { FirmwareCrawler(ServiceLocator.networkService).crawl() }
        }
    }
    var draft by rememberSaveable { mutableStateOf(FirmwareUrlDraft()) }
    var isError by rememberSaveable { mutableStateOf(false) }

    fun editUrl(value: String) {
        draft = draft.edit(value)
        isError = false
    }

    val submit = {
        draft.parse()?.let(onConfirm) ?: run { isError = true }
    }

    MagiskDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = stringResource(CoreR.string.download_dialog_title),
        confirmText = stringResource(android.R.string.ok),
        confirmEnabled = !draft.overflow,
        onConfirm = submit,
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
        scrollable = true,
    ) {
        Column(modifier = Modifier.padding(top = 8.dp)) {
            candidate?.let { firmware ->
                Text(firmware.description, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    if (firmware.openInBrowser) {
                        try {
                            browser.openUri(firmware.url)
                        } catch (_: IllegalArgumentException) {
                            context.toast(CoreR.string.open_link_failed_toast, Toast.LENGTH_SHORT)
                        }
                    } else {
                        editUrl(firmware.url)
                    }
                }) {
                    Text(stringResource(if (firmware.openInBrowser) CoreR.string.firmware_open_google
                        else CoreR.string.firmware_use_match))
                }
            }
            OutlinedTextField(
                value = draft.text,
                onValueChange = ::editUrl,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(CoreR.string.download_dialog_msg)) },
                isError = isError || draft.overflow,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = { submit() }
                )
            )
            if (isError || draft.overflow) {
                val limit = if (draft.overflow) " (≤ $MAX_FIRMWARE_URL_LENGTH)" else ""
                Text(
                    text = stringResource(CoreR.string.download_dialog_title) + limit,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, top = 4.dp)
                )
            }
        }
    }
}
