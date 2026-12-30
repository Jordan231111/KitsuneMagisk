package com.topjohnwu.magisk.ui.home

import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.window.core.layout.WindowSizeClass
import com.topjohnwu.magisk.R
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.ktx.reboot
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.core.model.RuntimeStatus
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.ui.component.LoadingDialog
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.component.MarkdownTextAsync
import com.topjohnwu.magisk.ui.component.rememberExternalStoragePermissionLauncher
import com.topjohnwu.magisk.ui.component.verticalScrollbar
import com.topjohnwu.magisk.ui.install.InstallDialog
import com.topjohnwu.magisk.ui.install.InstallViewModel
import com.topjohnwu.magisk.ui.install.cacheReleaseNotes
import com.topjohnwu.magisk.ui.navigation.LocalNavigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.ui.systemmode.connectionLabel
import com.topjohnwu.magisk.ui.systemmode.description
import com.topjohnwu.magisk.ui.systemmode.runtimeMonitor
import com.topjohnwu.magisk.ui.systemmode.systemModeConfirmation
import kotlinx.coroutines.flow.first
import java.io.File
import com.topjohnwu.magisk.core.R as CoreR

// A permission result belongs to the exact offer the user saw. PendingDownload
// strips the display text before saving it, but retains the signed envelope.
internal fun UpdateInfo.matchesOffer(
    current: UpdateInfo?,
    now: Long = System.currentTimeMillis() / 1000
): Boolean = signedMetadata.isNotBlank() && expiresAt > now &&
    current != null && (this == current || (note.isEmpty() && this == current.copy(note = "")))

internal class SetupWarning(val code: Int, buildId: String?) {
    val dismissalId = buildId?.let { "$it:$code" }

    fun shouldShow(dismissed: String?, busy: Boolean): Boolean =
        code != 0 && !busy && (dismissalId == null || dismissalId != dismissed)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    installVm: InstallViewModel,
    isHidden: Boolean,
    onAppMigration: (() -> Unit)?,
    isCurrentPage: Boolean,
    modifier: Modifier = Modifier,
    openInstall: Boolean = false,
    onInstallHandled: () -> Unit = {},
    onInstallManager: (UpdateInfo) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val monitor = runtimeMonitor(isCurrentPage)
    val runtime by monitor.status.collectAsStateWithLifecycle()
    LaunchedEffect(runtime, isCurrentPage) {
        if (isCurrentPage) viewModel.checkEnvironment(runtime)
    }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    LoadingDialog(visible = uiState.showLoading)

    var showUninstallDialog by rememberSaveable { mutableStateOf(false) }
    var managerUpdate by rememberSaveable { mutableStateOf<UpdateInfo?>(null) }
    var dismissedSetup by rememberSaveable { mutableStateOf<String?>(null) }
    var showInstallDialog by rememberSaveable { mutableStateOf(false) }
    var envFixCode by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(installVm, uiState.managerUpdate) {
        installVm.loadNotes(uiState.managerUpdate)
    }
    LaunchedEffect(openInstall) {
        if (openInstall) {
            showInstallDialog = true
            onInstallHandled()
        }
    }

    LaunchedEffect(uiState.showUninstall) {
        if (uiState.showUninstall) {
            showUninstallDialog = true
            viewModel.onUninstallConsumed()
        }
    }
    LaunchedEffect(uiState.showManagerInstall) {
        uiState.showManagerInstall?.let {
            managerUpdate = it
            viewModel.onManagerInstallConsumed()
        }
    }
    LaunchedEffect(uiState.envFixCode) {
        if (uiState.envFixCode != 0) {
            envFixCode = uiState.envFixCode
            viewModel.onEnvFixConsumed()
        }
    }
    if (showUninstallDialog) {
        UninstallComposableDialog(
            onDismiss = { showUninstallDialog = false },
            onCompleteUninstall = dropUnlessResumed {
                showUninstallDialog = false
                navigator.push(Route.Flash(Const.Value.UNINSTALL))
            },
            onRestoreImage = {
                showUninstallDialog = false
                viewModel.restoreImages()
            }
        )
    }

    managerUpdate?.let { update ->
        key(update) {
            var granted by rememberSaveable { mutableStateOf(false) }
            fun reviewAgain() {
                managerUpdate = null
                if (viewModel.uiState.value.appState != HomeViewModel.State.INVALID) viewModel.startLoading()
                viewModel.showSnackbar(CoreR.string.update_review_required)
            }
            // The result registry can call back before a restored Home has
            // finished loading. Never switch a confirmation to a newer offer.
            LaunchedEffect(uiState.appState, uiState.managerUpdate, granted) {
                val latest = viewModel.uiState.first { it.appState != HomeViewModel.State.LOADING }
                if (managerUpdate != update) return@LaunchedEffect
                if (!update.matchesOffer(latest.managerUpdate) || (granted && !update.matchesOffer(Info.update))) {
                    reviewAgain()
                } else if (granted) {
                    managerUpdate = null
                    onInstallManager(update)
                }
            }
            val requestPermission = rememberExternalStoragePermissionLauncher(installManager = true) {
                if (managerUpdate == update) granted = true
            }
            ManagerInstallComposableDialog(
                update = update,
                cacheDir = context.cacheDir,
                enabled = !granted && uiState.appState != HomeViewModel.State.LOADING,
                onDismiss = { managerUpdate = null },
                onInstall = {
                    if (managerUpdate == update && update.matchesOffer(Info.update)) requestPermission()
                    else reviewAgain()
                }
            )
        }
    }

    // A fresh environment check can finish after Android restores a confirmation.
    // Keep the warning pending until Home is free. Remember a dismissal only in
    // this saved task, for the same running build and the same diagnostic.
    val busy = !isCurrentPage || navigator.current() != Route.Main || uiState.showLoading ||
        showUninstallDialog || managerUpdate != null || showInstallDialog || openInstall
    val runningBuild = Info.env.identity?.buildId
    val setup = remember(envFixCode, runningBuild) { SetupWarning(envFixCode, runningBuild) }
    if (runtime.canCheckEnvironment && runtime.current == Info.env.identity &&
        setup.shouldShow(dismissedSetup, busy)) {
        EnvFixComposableDialog(
            code = setup.code,
            onDismiss = {
                dismissedSetup = setup.dismissalId
                envFixCode = 0
            },
            onNavigateInstall = {
                envFixCode = 0
                showInstallDialog = true
            },
            onFixEnv = {
                envFixCode = 0
                viewModel.fixEnv()
            }
        )
    }

    val scrollState = rememberLazyGridState()
    val expanded = currentWindowAdaptiveInfo().windowSizeClass
        .isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND)

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(CoreR.string.section_home)) },
                scrollBehavior = scrollBehavior,
                actions = {
                    if (Info.isRooted) {
                        RebootButton(viewModel.safeMode)
                    }
                }
            )
        }
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(if (expanded) 2 else 1),
            state = scrollState,
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .padding(padding)
                .verticalScrollbar(scrollState, contentPadding = PaddingValues(vertical = 12.dp)),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item("core") {
                CoreCard(
                    runtime = runtime,
                    onRefresh = monitor::refresh,
                    onSystemMode = dropUnlessResumed { navigator.push(Route.SystemMode) },
                    onUninstall = viewModel::onDeletePressed,
                    onInstallClicked = { showInstallDialog = true }
                )
            }

            item("app") {
                AppCard(
                    modifier = Modifier.fillMaxWidth(),
                    state = uiState.appState,
                    version = uiState.managerInstalledVersion,
                    remoteVersion = uiState.managerRemoteVersion,
                    updateMessage = uiState.updateMessage,
                    progress = viewModel.managerProgress.collectAsStateWithLifecycle().value,
                    isHidden = isHidden,
                    onManagerPressed = viewModel::onManagerPressed,
                    onHideRestorePressed = onAppMigration.takeUnless { runtime.awaitingBoot },
                )
            }

            item("status") { StatusCard(runtime) }

            if (uiState.isNoticeVisible && runtime.lastKnown?.matchesApp != true) {
                item("notice", span = { GridItemSpan(maxLineSpan) }) {
                    NoticeCard(onHide = viewModel::hideNotice)
                }
            }

            item("support") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(CoreR.string.home_support_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
                    )
                    SupportCard(onLinkClicked = viewModel::onLinkPressed)
                }
            }

            item("follow_title", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    text = stringResource(CoreR.string.kitsune_credits),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
                )
            }
            item("developers", span = { GridItemSpan(maxLineSpan) }) {
                DevelopersCard(onLinkClicked = viewModel::onLinkPressed)
            }
        }
    }

    InstallDialog(
        show = showInstallDialog,
        onDismiss = { showInstallDialog = false },
        installVm = installVm,
    )
}

@Composable
private fun RebootButton(
    selection: SafeModeSelection,
    modifier: Modifier = Modifier
) {
    var showMenu by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val selectionState by selection.state.collectAsStateWithLifecycle()
    val safeModeEnabled = selectionState == SafeModeSelection.State.ON
    val known = safeModeEnabled || selectionState == SafeModeSelection.State.OFF

    val showUserspace = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        context.getSystemService<PowerManager>()?.isRebootingUserspaceSupported == true
    val showSafeMode = Const.Version.atLeast_28_0()

    val items = buildList {
        add(RebootOption(CoreR.string.reboot, Icons.Default.RestartAlt) { reboot() })
        if (showUserspace) {
            add(RebootOption(CoreR.string.reboot_userspace, Icons.Default.Refresh) { reboot("userspace") })
        }
        add(RebootOption(CoreR.string.reboot_recovery, Icons.Default.Build) { reboot("recovery") })
        add(RebootOption(CoreR.string.reboot_bootloader, Icons.Default.Android) { reboot("bootloader") })
        add(RebootOption(CoreR.string.reboot_download, Icons.Default.Download) { reboot("download") })
        add(RebootOption(CoreR.string.reboot_edl, Icons.Default.Memory) { reboot("edl") })
        if (showSafeMode) {
            add(RebootOption(CoreR.string.reboot_safe_mode, Icons.Default.Security, selection::toggle))
        }
    }

    Box(modifier = modifier) {
        IconButton(
            onClick = {
                if (showSafeMode) selection.refresh()
                showMenu = true
            },
        ) {
            Icon(
                imageVector = Icons.Default.PowerSettingsNew,
                contentDescription = stringResource(CoreR.string.reboot),
            )
        }
        DropdownMenu(
            expanded = showMenu,
            onDismissRequest = { showMenu = false },
            offset = DpOffset(x = (-8).dp, y = 0.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            items.forEach { item ->
                val isSafeMode = item.labelRes == CoreR.string.reboot_safe_mode
                if (isSafeMode) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
                DropdownMenuItem(
                    enabled = if (isSafeMode) known else selectionState != SafeModeSelection.State.SAVING,
                    modifier = if (isSafeMode && known) {
                        Modifier.semantics { toggleableState = ToggleableState(safeModeEnabled) }
                    } else Modifier,
                    text = {
                        Text(
                            text = stringResource(item.labelRes),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    },
                    trailingIcon = if (isSafeMode && !known) {
                        {
                            Text(stringResource(if (selectionState == SafeModeSelection.State.UNKNOWN)
                                CoreR.string.not_available else CoreR.string.loading))
                        }
                    } else if (isSafeMode && safeModeEnabled) {
                        {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    } else null,
                    onClick = {
                        item.action()
                        if (!isSafeMode) showMenu = false
                    }
                )
            }
        }
    }
}

private class RebootOption(val labelRes: Int, val icon: ImageVector, val action: () -> Unit)

@Composable
private fun NoticeCard(
    onHide: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(CoreR.string.kitsune_notice),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 6.dp)
            )
            IconButton(onClick = onHide) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(CoreR.string.hide),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }
    }
}

@Composable
private fun InstallButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isPrimary: Boolean = false,
    enabled: Boolean = true,
) {
    val buttonContent = @Composable {
        Icon(
            painter = painterResource(R.drawable.ic_download),
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.IconSize),
        )
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
        )
    }

    if (isPrimary) {
        Button(
            onClick = onClick,
            enabled = enabled,
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            modifier = modifier,
        ) {
            buttonContent()
        }
    } else {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            modifier = modifier,
        ) {
            buttonContent()
        }
    }
}

// Give the primary action a full line when text or the available width would crowd it.
internal fun stackCoreAction(widthDp: Float, fontScale: Float) =
    widthDp < 64f + 56f + (136f + 48f) * fontScale

@Composable
private fun CoreCard(
    runtime: RuntimeStatus,
    onRefresh: () -> Unit,
    onSystemMode: () -> Unit,
    onUninstall: () -> Unit,
    onInstallClicked: () -> Unit,
) {
    val identity = runtime.current
    val record = runtime.record
    val showRecord = record != null && record.state != "ABSENT" &&
        (record.state != ManagerDiagnostics.UNAUTHORIZED || record.visibleFiles || Info.isSystemMode)
    val action = when {
        showRecord && record.state != "BOOT_VERIFIED" -> CoreR.string.install_options
        identity?.matchesApp == true -> CoreR.string.runtime_reinstall
        identity?.isCompatible == true && identity.appVersionCode < BuildConfig.APP_VERSION_CODE ->
            CoreR.string.runtime_update
        identity != null || Info.hasMagiskState || runtime.lastKnown != null -> CoreR.string.install_options
        else -> CoreR.string.runtime_install
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(CoreR.drawable.ic_magisk_outline),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(Modifier.width(16.dp))
                Text(stringResource(CoreR.string.runtime_title), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Default.Refresh, stringResource(CoreR.string.runtime_refresh))
                }
            }
            Text(runtime.connectionLabel(compact = true), style = MaterialTheme.typography.bodyMedium)
            if (showRecord && record.state != "BOOT_VERIFIED") {
                Text(record.description(), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stack = stackCoreAction(maxWidth.value, LocalDensity.current.fontScale)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    InstallButton(
                        label = stringResource(action),
                        onClick = onInstallClicked,
                        modifier = if (stack) Modifier.fillMaxWidth() else Modifier,
                        isPrimary = identity == null && !showRecord,
                    )
                    if (showRecord || Info.isSystemMode) {
                        TextButton(onClick = onSystemMode) { Text(stringResource(CoreR.string.system_mode_title)) }
                    }
                    if (Info.env.isActive && !runtime.awaitingBoot) {
                        TextButton(onClick = onUninstall) {
                            Text(stringResource(CoreR.string.uninstall_magisk_title), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppCard(
    state: HomeViewModel.State,
    version: String,
    remoteVersion: String,
    updateMessage: Int,
    progress: Int?,
    isHidden: Boolean,
    onManagerPressed: () -> Unit,
    onHideRestorePressed: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appLabel = remember(context) { context.applicationInfo.loadLabel(context.packageManager).toString() }
    val actionLabel = when (state) {
        HomeViewModel.State.OUTDATED -> stringResource(CoreR.string.app_update)
        HomeViewModel.State.UP_TO_DATE -> stringResource(CoreR.string.app_reinstall)
        else -> null
    }

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp)
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                itemVerticalAlignment = Alignment.CenterVertically,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(R.drawable.ic_manager),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(Modifier.width(16.dp))
                    Text(
                        text = appLabel,
                        style = MaterialTheme.typography.titleLarge
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onHideRestorePressed != null) {
                        val hideRestoreIcon = if (isHidden) Icons.Default.Visibility else Icons.Default.VisibilityOff
                        IconButton(onClick = onHideRestorePressed) {
                            Icon(
                                imageVector = hideRestoreIcon,
                                contentDescription = stringResource(
                                    if (isHidden) CoreR.string.settings_restore_app_title else CoreR.string.settings_hide_app_title
                                ),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    if (state == HomeViewModel.State.INVALID) {
                        TextButton(onClick = onManagerPressed) {
                            Text(stringResource(CoreR.string.manager_refresh))
                        }
                    } else if (actionLabel != null) {
                        Spacer(Modifier.width(4.dp))
                        InstallButton(
                            label = actionLabel,
                            onClick = onManagerPressed,
                            enabled = progress == null,
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            if (state == HomeViewModel.State.INVALID) {
                Text(
                    text = stringResource(updateMessage),
                    modifier = Modifier.padding(vertical = 4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (state == HomeViewModel.State.OUTDATED) {
                AppDetailRow(label = stringResource(CoreR.string.home_latest_version), value = remoteVersion)
            }
            AppDetailRow(label = stringResource(CoreR.string.home_installed_version), value = version)
            AppDetailRow(label = stringResource(CoreR.string.home_package), value = context.packageName)
            Info.stub?.let { stub ->
                AppDetailRow(label = stringResource(CoreR.string.proxy_version), value = stub.version.toString())
            }

            if (progress != null) {
                Spacer(Modifier.height(8.dp))
                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    // Waiting for the first bytes or verifying the completed download.
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun AppDetailRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(end = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "\u2066$value\u2069",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private data class StatusInfo(val label: String, val status: String)

@Composable
private fun StatusCard(
    runtime: RuntimeStatus,
    modifier: Modifier = Modifier
) {
    val statuses = listOf(
        StatusInfo(
            label = stringResource(CoreR.string.zygisk),
            status = stringResource(when {
                runtime.current?.isCompatible != true -> CoreR.string.not_available
                Info.isZygiskEnabled -> CoreR.string.enabled
                else -> CoreR.string.disabled
            })
        ),
        StatusInfo(
            label = stringResource(CoreR.string.boot_ramdisk),
            status = stringResource(if (Info.ramdisk) CoreR.string.yes else CoreR.string.no)
        )
    )

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically
        ) {
            statuses.forEachIndexed { index, info ->
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = info.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = info.status,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (index < statuses.lastIndex) {
                    VerticalDivider(
                        thickness = 0.5.dp,
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

@Composable
private fun SupportCard(
    onLinkClicked: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Text(
                text = stringResource(CoreR.string.kitsune_upstream_support),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = { onLinkClicked(Const.Url.PATREON_URL) },
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding
                ) {
                    Icon(
                        painter = painterResource(CoreR.drawable.ic_patreon),
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(
                        text = stringResource(CoreR.string.patreon),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                FilledTonalButton(
                    onClick = { onLinkClicked("https://paypal.me/magiskdonate") },
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding
                ) {
                    Icon(
                        painter = painterResource(CoreR.drawable.ic_paypal),
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(
                        text = stringResource(CoreR.string.paypal),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}

private data class LinkInfo(val label: Int, val icon: Int, val url: String)
private data class DeveloperInfo(val name: String, val links: List<LinkInfo>)

private val developers = listOf(
    DeveloperInfo("Jordan231111", listOf(
        LinkInfo(CoreR.string.github, CoreR.drawable.ic_github, "https://github.com/Jordan231111"),
    )),
    DeveloperInfo("huskydg", listOf(
        LinkInfo(CoreR.string.github, CoreR.drawable.ic_github, "https://github.com/HuskyDG"),
    )),
    DeveloperInfo("topjohnwu", listOf(
        LinkInfo(CoreR.string.twitter, CoreR.drawable.ic_twitter, "https://x.com/topjohnwu"),
        LinkInfo(CoreR.string.github, CoreR.drawable.ic_github, "https://github.com/topjohnwu/Magisk"),
    )),
    DeveloperInfo("vvb2060", listOf(
        LinkInfo(CoreR.string.twitter, CoreR.drawable.ic_twitter, "https://x.com/vvb2060"),
        LinkInfo(CoreR.string.github, CoreR.drawable.ic_github, "https://github.com/vvb2060"),
    )),
    DeveloperInfo("yujincheng08", listOf(
        LinkInfo(CoreR.string.sponsor, CoreR.drawable.ic_favorite, "https://github.com/sponsors/yujincheng08"),
        LinkInfo(CoreR.string.twitter, CoreR.drawable.ic_twitter, "https://x.com/shanasaimoe"),
        LinkInfo(CoreR.string.github, CoreR.drawable.ic_github, "https://github.com/yujincheng08"),
    )),
    DeveloperInfo("aviraxp", listOf(
        LinkInfo(CoreR.string.sponsor, CoreR.drawable.ic_favorite, "https://ko-fi.com/A46115EM"),
        LinkInfo(CoreR.string.github, CoreR.drawable.ic_github, "https://github.com/aviraxp"),
    )),
    DeveloperInfo("canyie", listOf(
        LinkInfo(CoreR.string.twitter, CoreR.drawable.ic_twitter, "https://x.com/canyie2977"),
        LinkInfo(CoreR.string.github, CoreR.drawable.ic_github, "https://github.com/canyie"),
    )),
)

@Composable
private fun DevelopersCard(
    onLinkClicked: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column {
            FilledTonalButton(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                onClick = { onLinkClicked(Const.Url.SOURCE_CODE_URL) }
            ) {
                Icon(
                    painter = painterResource(CoreR.drawable.ic_github),
                    contentDescription = stringResource(CoreR.string.github),
                    modifier = Modifier.size(ButtonDefaults.IconSize)
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(CoreR.string.magisk))
            }
            developers.forEachIndexed { index, dev ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "@${dev.name}",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        dev.links.forEach { link ->
                            IconButton(onClick = { onLinkClicked(link.url) }) {
                                Icon(
                                    painter = painterResource(link.icon),
                                    contentDescription = stringResource(link.label),
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                    }
                }
                if (index < developers.lastIndex) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        modifier = Modifier.padding(horizontal = 18.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

@Composable
private fun UninstallComposableDialog(
    onDismiss: () -> Unit,
    onCompleteUninstall: () -> Unit,
    onRestoreImage: () -> Unit,
    modifier: Modifier = Modifier
) {
    MagiskDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = stringResource(CoreR.string.uninstall_magisk_title),
        confirmText = stringResource(CoreR.string.complete_uninstall),
        onConfirm = onCompleteUninstall,
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
        neutralText = if (Info.isSystemMode) null else stringResource(CoreR.string.restore_img),
        onNeutral = if (Info.isSystemMode) null else onRestoreImage,
        scrollable = true,
    ) {
        Text(if (Info.isSystemMode) systemModeConfirmation(CoreR.string.system_mode_uninstall_msg)
            else stringResource(CoreR.string.uninstall_magisk_msg))
    }
}

@Composable
private fun ManagerInstallComposableDialog(
    update: UpdateInfo,
    cacheDir: File,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
    modifier: Modifier = Modifier
) {
    MagiskDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = stringResource(CoreR.string.install),
        confirmText = stringResource(CoreR.string.install),
        confirmEnabled = enabled,
        onConfirm = onInstall,
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
        scrollable = true,
    ) {
        MarkdownTextAsync {
            // Home is the sole writer for the installed version. A restored
            // dialog must never replace its cache with a superseded response.
            if (update.versionCode != BuildConfig.APP_VERSION_CODE && update.matchesOffer(Info.update)) {
                cacheReleaseNotes(File(cacheDir, "${update.versionCode}.md"), update.note)
            } else update.note
        }
    }
}

@Composable
private fun EnvFixComposableDialog(
    code: Int,
    onDismiss: () -> Unit,
    onNavigateInstall: () -> Unit,
    onFixEnv: () -> Unit,
    modifier: Modifier = Modifier
) {
    val needsFullFix = Info.isSystemMode || code == 2 || !Info.env.matchesApp
    val message = when {
        !needsFullFix -> CoreR.string.env_fix_msg
        Info.isEmulator && !Info.isSystemMode && !Info.env.matchesApp ->
            CoreR.string.emulator_update_runtime_summary
        else -> CoreR.string.env_full_fix_msg
    }

    MagiskDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = stringResource(CoreR.string.env_fix_title),
        confirmText = stringResource(if (needsFullFix) CoreR.string.install_options else android.R.string.ok),
        onConfirm = {
            if (needsFullFix) onNavigateInstall() else onFixEnv()
        },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
        scrollable = true,
    ) {
        Text(stringResource(message))
    }
}
