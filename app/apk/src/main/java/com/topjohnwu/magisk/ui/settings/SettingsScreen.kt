package com.topjohnwu.magisk.ui.settings

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.isRunningAsStub
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.model.ColorMode
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.core.utils.LocaleSetting
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.ui.ThemeState
import com.topjohnwu.magisk.ui.currentPalette
import com.topjohnwu.magisk.ui.component.AdaptiveColumns
import com.topjohnwu.magisk.ui.component.MAX_URL_LENGTH
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.component.SettingsArrow
import com.topjohnwu.magisk.ui.component.SettingsDropdown
import com.topjohnwu.magisk.ui.component.SettingsSwitch
import com.topjohnwu.magisk.ui.component.SmallTitle
import com.topjohnwu.magisk.ui.component.UrlDraft
import com.topjohnwu.magisk.ui.component.rememberPermissionRequest
import com.topjohnwu.magisk.ui.component.useTwoColumns
import com.topjohnwu.magisk.ui.component.verticalScrollbar
import com.topjohnwu.magisk.ui.systemmode.description
import com.topjohnwu.magisk.ui.systemmode.runtimeMonitor
import com.topjohnwu.magisk.core.R as CoreR

private enum class Section { Customization, App, SystemMode, Magisk, Superuser }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    isHidden: Boolean,
    onAppMigration: (() -> Unit)?,
    isCurrentPage: Boolean,
    onAuthenticate: ((onSuccess: () -> Unit) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val configRevision by com.topjohnwu.magisk.core.repository.DBConfig.revision.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scrollState = rememberScrollState()
    val listState = rememberLazyListState()
    val monitor = runtimeMonitor(isCurrentPage)
    val runtime by monitor.status.collectAsStateWithLifecycle()
    val record = runtime.record
    val showSystemMode = Info.isRooted || Info.isSystemMode || record?.visibleFiles == true ||
        (record != null && record.state != ManagerDiagnostics.UNAUTHORIZED)
    // Permission results and editors must outlive an offscreen card or a change of layout.
    val settings by viewModel.appSettings.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.resumeAppSettings()
        onPauseOrDispose {}
    }
    val context = LocalContext.current
    val requestNotifications = rememberPermissionRequest { granted ->
        viewModel.setUpdateChecks(granted)
        if (!granted) context.toast(CoreR.string.post_notifications_denied, Toast.LENGTH_SHORT)
    }
    var showThemePicker by rememberSaveable { mutableStateOf(false) }
    if (showThemePicker) ThemePicker { showThemePicker = false }
    var showUrlDialog by rememberSaveable { mutableStateOf(false) }
    var showDownloadDialog by rememberSaveable { mutableStateOf(false) }
    if (showUrlDialog) {
        UpdateChannelUrlDialog(
            initial = settings.customUrl,
            onSave = viewModel::saveCustomUrl,
            onDismiss = { showUrlDialog = false }
        )
    }
    if (showDownloadDialog) {
        DownloadPathDialog(
            initial = settings.downloadDir,
            onSave = viewModel::setDownloadDir,
            onDismiss = { showDownloadDialog = false }
        )
    }

    // The installer may have stopped the previous daemon. Keep the receipt and
    // recovery accessible without reopening a privileged session for policy reads.
    val showMagisk = Info.env.isActive && (!Info.isSystemMode || record != null) && !runtime.awaitingBoot
    if (showMagisk && record != null && Const.Version.atLeast_24_0()) {
        LaunchedEffect(viewModel, isCurrentPage, configRevision) {
            if (isCurrentPage) viewModel.refreshHide()
        }
    }
    val sections = buildList {
        add(Section.Customization)
        add(Section.App)
        if (showSystemMode) add(Section.SystemMode)
        if (showMagisk) add(Section.Magisk)
        if (showMagisk && Info.showSuperUser) add(Section.Superuser)
    }
    val sectionContent: @Composable (Section) -> Unit = { section ->
        key(section, configRevision) {
            Column {
                when (section) {
                    Section.Customization -> CustomizationSection(viewModel, onTheme = { showThemePicker = true })
                    Section.App -> AppSettingsSection(
                        viewModel, settings, isHidden, onAppMigration.takeUnless { runtime.awaitingBoot },
                        onEditUrl = { showUrlDialog = true },
                        onEditPath = { showDownloadDialog = true },
                        onUpdateChecks = { enabled ->
                            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                requestNotifications(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                viewModel.setUpdateChecks(enabled)
                            }
                        }
                    )
                    Section.SystemMode -> SettingsArrow(
                        title = stringResource(CoreR.string.system_mode_title),
                        summary = when (record?.state) {
                            null, "ABSENT" -> stringResource(CoreR.string.system_mode_status_summary)
                            else -> record.description()
                        },
                        onClick = dropUnlessResumed { viewModel.navigateTo(com.topjohnwu.magisk.ui.navigation.Route.SystemMode) }
                    )
                    Section.Magisk -> MagiskSection(viewModel)
                    Section.Superuser -> SuperuserSection(viewModel, onAuthenticate)
                }
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(CoreR.string.settings)) },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        val contentModifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .padding(padding)
        val insets = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
        val scrollbarPadding = PaddingValues(vertical = 12.dp)
        if (useTwoColumns()) {
            // With only two sections, give each its own column.
            val split = if (sections.size == 2) 1 else 2
            AdaptiveColumns(
                modifier = contentModifier
                    .verticalScrollbar(scrollState, contentPadding = scrollbarPadding)
                    .verticalScroll(scrollState)
                    .padding(insets),
                spacing = 16.dp,
                first = { sections.take(split).forEach { sectionContent(it) } },
                second = { sections.drop(split).forEach { sectionContent(it) } }
            )
        } else {
            LazyColumn(
                modifier = contentModifier.verticalScrollbar(listState, contentPadding = scrollbarPadding),
                state = listState,
                contentPadding = insets,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                items(sections, key = { it.name }) { sectionContent(it) }
            }
        }
    }
}

// --- Customization ---

@Composable
private fun CustomizationSection(
    viewModel: SettingsViewModel,
    onTheme: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    SmallTitle(text = stringResource(CoreR.string.settings_customization))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        if (LocaleSetting.useLocaleManager) {
            val locale = LocaleSetting.instance.appLocale
            val summary = locale?.getDisplayName(locale) ?: stringResource(CoreR.string.system_default)
            SettingsArrow(
                title = stringResource(CoreR.string.language),
                summary = summary,
                onClick = {
                    context.startActivity(LocaleSetting.localeSettingsIntent)
                }
            )
        } else {
            val names = remember { LocaleSetting.available.names }
            val tags = remember { LocaleSetting.available.tags }
            var selectedIndex by remember {
                mutableIntStateOf(tags.indexOf(Config.locale).coerceAtLeast(0))
            }
            SettingsDropdown(
                title = stringResource(CoreR.string.language),
                items = names.toList(),
                selectedIndex = selectedIndex,
                onSelectedIndexChange = { index ->
                    selectedIndex = index
                    Config.locale = tags[index]
                }
            )
        }

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        val mode = ThemeState.mode
        SettingsDropdown(
            title = stringResource(CoreR.string.settings_color_mode),
            items = listOf(stringResource(CoreR.string.color_mode_system),
                stringResource(CoreR.string.color_mode_light), stringResource(CoreR.string.color_mode_dark)),
            selectedIndex = mode.appearanceIndex,
            onSelectedIndexChange = { ThemeState.select(ColorMode.forAppearance(it, mode.isMonet)) }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
        SettingsArrow(
            title = stringResource(CoreR.string.section_theme),
            summary = currentPalette?.label ?: stringResource(CoreR.string.theme_system_colors),
            onClick = onTheme
        )

        if (isRunningAsStub && ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
            SettingsArrow(
                title = stringResource(CoreR.string.add_shortcut_title),
                summary = stringResource(CoreR.string.setting_add_shortcut_summary),
                onClick = { viewModel.requestAddShortcut() }
            )
        }
    }
}

// --- App Settings ---

@Composable
private fun AppSettingsSection(
    viewModel: SettingsViewModel,
    settings: SettingsViewModel.AppSettings,
    isHidden: Boolean,
    onAppMigration: (() -> Unit)?,
    onEditUrl: () -> Unit,
    onEditPath: () -> Unit,
    onUpdateChecks: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    SmallTitle(text = stringResource(CoreR.string.home_app_title))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        // Update Channel
        val updateChannelValues = remember {
            listOf(Config.Value.STABLE_CHANNEL, Config.Value.BETA_CHANNEL, Config.Value.CUSTOM_CHANNEL)
        }
        val updateChannelEntries = listOf(
            stringResource(CoreR.string.settings_update_stable),
            stringResource(CoreR.string.settings_update_beta),
            stringResource(CoreR.string.settings_update_custom)
        )
        SettingsDropdown(
            title = stringResource(CoreR.string.settings_update_channel_title),
            items = updateChannelEntries,
            selectedIndex = updateChannelValues.indexOf(settings.channel).coerceAtLeast(0),
            onSelectedIndexChange = { index ->
                if (!viewModel.selectChannel(updateChannelValues[index])) onEditUrl()
            }
        )

        // Update Channel URL (for custom channel)
        if (settings.channel == Config.Value.CUSTOM_CHANNEL) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
            SettingsArrow(
                title = stringResource(CoreR.string.settings_update_custom),
                summary = settings.customUrl.ifBlank { null },
                onClick = onEditUrl
            )
        }

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // DoH Toggle
        SettingsSwitch(
            title = stringResource(CoreR.string.settings_doh_title),
            summary = stringResource(CoreR.string.settings_doh_description),
            checked = settings.dnsOverHttps,
            onCheckedChange = viewModel::setDnsOverHttps
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Update Checker
        SettingsSwitch(
            title = stringResource(CoreR.string.settings_check_update_title),
            summary = stringResource(
                if (settings.scheduleFailed) CoreR.string.settings_update_schedule_failed
                else CoreR.string.settings_check_update_summary
            ),
            checked = settings.checkUpdates,
            onCheckedChange = onUpdateChecks
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Download Path
        SettingsArrow(
            title = stringResource(CoreR.string.settings_download_path_title),
            summary = remember(settings.downloadDir) {
                MediaStoreUtils.downloadPathPreview(settings.downloadDir)
            } ?: stringResource(CoreR.string.not_available),
            onClick = onEditPath
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        if (onAppMigration != null) {
            SettingsArrow(
                title = stringResource(if (isHidden) CoreR.string.settings_restore_app_title else CoreR.string.settings_hide_app_title),
                summary = stringResource(if (isHidden) CoreR.string.settings_restore_app_summary else CoreR.string.settings_hide_app_summary),
                onClick = onAppMigration
            )
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
        }

        // Patched image filename
        SettingsSwitch(
            title = stringResource(CoreR.string.settings_random_name_title),
            summary = stringResource(CoreR.string.settings_random_name_description),
            checked = settings.randomName,
            onCheckedChange = viewModel::setRandomName
        )
    }
}

// --- Magisk ---

@Composable
private fun MagiskSection(
    viewModel: SettingsViewModel,
    modifier: Modifier = Modifier
) {
    SmallTitle(text = stringResource(CoreR.string.runtime_title))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        // Systemless Hosts
        SettingsArrow(
            title = stringResource(CoreR.string.settings_hosts_title),
            summary = stringResource(CoreR.string.settings_hosts_summary),
            onClick = { viewModel.createHosts() }
        )

        if (Const.Version.atLeast_24_0()) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )

            val state by viewModel.hideState.collectAsStateWithLifecycle()
            val status = state.status
            val editable = !state.busy && !state.reading && state.failure == null && status?.ready == true
            var zygisk by remember { mutableStateOf(Config.zygisk) }
            SettingsSwitch(
                title = stringResource(CoreR.string.zygisk),
                summary = stringResource(
                    if (zygisk != Info.isZygiskEnabled) CoreR.string.reboot_apply_change
                    else CoreR.string.settings_zygisk_summary
                ),
                checked = zygisk,
                enabled = editable,
                onCheckedChange = {
                    if (it && status?.configuredProvider == "external") {
                        viewModel.showSnackbar(CoreR.string.hide_provider_error)
                    } else {
                        zygisk = it
                        Config.zygisk = it
                        viewModel.notifyZygiskChange()
                    }
                }
            )

            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )

            when {
                state.reading -> Text(stringResource(CoreR.string.loading), Modifier.padding(16.dp))
                state.failure != null -> SettingsArrow(
                    title = stringResource(CoreR.string.manager_refresh),
                    summary = listOfNotNull(
                        state.failure?.let { stringResource(it) },
                        if (status != null) stringResource(CoreR.string.policy_stale) else null
                    ).joinToString("\n"),
                    onClick = viewModel::refreshHide
                )
                status?.ready == false -> SettingsArrow(
                    title = stringResource(CoreR.string.manager_refresh),
                    summary = stringResource(CoreR.string.policy_inactive),
                    onClick = viewModel::refreshHide
                )
            }
            status?.let { current ->
                val modes = listOf(stringResource(CoreR.string.hide_title), stringResource(CoreR.string.sulist_title))
                val providers = listOf(stringResource(CoreR.string.hide_provider_core),
                    stringResource(CoreR.string.hide_provider_external))
                val savedMode = if (current.configuredMode == "sulist") 1 else 0
                val savedProvider = if (current.configuredProvider == "external") 1 else 0
                val running = modes[if (current.isSuList) 1 else 0]
                SettingsSwitch(
                    title = stringResource(CoreR.string.policy_title),
                    summary = stringResource(if (current.isSuList) CoreR.string.sulist_summary else CoreR.string.hide_summary),
                    checked = current.enabled,
                    enabled = editable,
                    onCheckedChange = { viewModel.configureHide(if (it) "enable" else "disable") }
                )
                SettingsDropdown(
                    title = stringResource(CoreR.string.hide_mode),
                    items = modes,
                    selectedIndex = savedMode,
                    summary = if (!editable) null else listOfNotNull(
                        stringResource(CoreR.string.policy_running, running),
                        if (current.mode != current.configuredMode)
                            stringResource(CoreR.string.policy_saved, modes[savedMode]) else null
                    ).joinToString("\n"),
                    enabled = editable,
                    onSelectedIndexChange = { viewModel.configureHide("mode", if (it == 1) "sulist" else "hide") }
                )
                SettingsDropdown(
                    title = stringResource(CoreR.string.hide_provider),
                    items = providers,
                    selectedIndex = savedProvider,
                    summary = listOfNotNull(
                        stringResource(CoreR.string.policy_saved, providers[savedProvider]),
                        if (editable && current.enabled) stringResource(CoreR.string.hide_engine, current.engine) else null
                    ).joinToString("\n"),
                    enabled = editable,
                    onSelectedIndexChange = { viewModel.configureHide("provider", if (it == 1) "external" else "core") }
                )
                if (current.rebootRequired && state.failure == null) {
                    Text(stringResource(CoreR.string.hide_restart_required), Modifier.padding(16.dp))
                }
            }
            SettingsArrow(
                title = stringResource(CoreR.string.hide_configure),
                summary = stringResource(CoreR.string.hide_list_summary),
                onClick = dropUnlessResumed { viewModel.navigateToDenyList() }
            )

        }
    }
}

// --- Superuser ---

@Composable
private fun SuperuserSection(
    viewModel: SettingsViewModel,
    onAuthenticate: ((onSuccess: () -> Unit) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val resources = LocalResources.current

    SmallTitle(text = stringResource(CoreR.string.superuser))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        // Keep the consent accessibility choice available on every API.
        var tapjack by remember { mutableStateOf(Config.suTapjack) }
        SettingsSwitch(
            title = stringResource(CoreR.string.settings_su_tapjack_title),
            summary = stringResource(CoreR.string.su_prompt_protection_summary),
            checked = tapjack,
            onCheckedChange = {
                tapjack = it
                Config.suTapjack = it
            }
        )
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        if (Config.legacyAuthenticationPending) {
            Text(stringResource(CoreR.string.su_auth_migration), Modifier.padding(16.dp))
        }
        var suAuth by remember { mutableStateOf(Config.suAuth) }
        SettingsSwitch(
            title = stringResource(CoreR.string.settings_su_auth_title),
            summary = stringResource(
                if (Info.isDeviceSecure) CoreR.string.su_auth_summary
                else CoreR.string.su_auth_unavailable
            ),
            checked = suAuth,
            enabled = Info.isDeviceSecure,
            onCheckedChange = { newValue ->
                onAuthenticate?.invoke {
                    try {
                        Config.suAuth = newValue
                        suAuth = Config.suAuth
                    } catch (_: java.io.IOException) {
                        suAuth = Config.suAuth
                        viewModel.showSnackbar(CoreR.string.hide_operation_error)
                    }
                }
            }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Access Mode
        val accessEntries = remember {
            resources.getStringArray(CoreR.array.su_access).toList()
        }
        var accessMode by remember { mutableIntStateOf(Config.rootMode) }
        SettingsDropdown(
            title = stringResource(CoreR.string.superuser_access),
            items = accessEntries,
            selectedIndex = accessMode,
            onSelectedIndexChange = {
                accessMode = it
                Config.rootMode = it
            }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Multiuser Mode
        val multiuserEntries = remember {
            resources.getStringArray(CoreR.array.multiuser_mode).toList()
        }
        val multiuserDescriptions = remember {
            resources.getStringArray(CoreR.array.multiuser_summary).toList()
        }
        var multiuserMode by remember { mutableIntStateOf(Config.suMultiuserMode) }
        SettingsDropdown(
            title = stringResource(CoreR.string.multiuser_mode),
            summary = multiuserDescriptions.getOrElse(multiuserMode) { "" },
            items = multiuserEntries,
            selectedIndex = multiuserMode,
            enabled = Const.USER_ID == 0 && !Info.usesHeadlessProfiles,
            onSelectedIndexChange = {
                multiuserMode = it
                Config.suMultiuserMode = it
            }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Mount Namespace Mode
        val namespaceEntries = remember {
            resources.getStringArray(CoreR.array.namespace).toList()
        }
        val namespaceDescriptions = remember {
            resources.getStringArray(CoreR.array.namespace_summary).toList()
        }
        var mntNamespaceMode by remember { mutableIntStateOf(Config.suMntNamespaceMode) }
        SettingsDropdown(
            title = stringResource(CoreR.string.mount_namespace_mode),
            summary = namespaceDescriptions.getOrElse(mntNamespaceMode) { "" },
            items = namespaceEntries,
            selectedIndex = mntNamespaceMode,
            onSelectedIndexChange = {
                mntNamespaceMode = it
                Config.suMntNamespaceMode = it
            }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Automatic Response
        val autoResponseEntries = remember {
            resources.getStringArray(CoreR.array.auto_response).toList()
        }
        var autoResponse by remember { mutableIntStateOf(Config.suAutoResponse) }
        SettingsDropdown(
            title = stringResource(CoreR.string.auto_response),
            items = autoResponseEntries,
            selectedIndex = autoResponse,
            onSelectedIndexChange = { newIndex ->
                val doIt = {
                    autoResponse = newIndex
                    Config.suAutoResponse = newIndex
                }
                if (Config.suAuth) onAuthenticate?.invoke(doIt) else doIt()
            }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Request Timeout
        val timeoutEntries = remember {
            resources.getStringArray(CoreR.array.request_timeout).toList()
        }
        val timeoutValues = remember { listOf(10, 15, 20, 30, 45, 60) }
        var timeoutIndex by remember {
            mutableIntStateOf(timeoutValues.indexOf(Config.suDefaultTimeout).coerceAtLeast(0))
        }
        SettingsDropdown(
            title = stringResource(CoreR.string.request_timeout),
            items = timeoutEntries,
            selectedIndex = timeoutIndex,
            onSelectedIndexChange = {
                timeoutIndex = it
                Config.suDefaultTimeout = timeoutValues[it]
            }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // SU Notification
        val notifEntries = remember {
            resources.getStringArray(CoreR.array.su_notification).toList()
        }
        var suNotification by remember { mutableIntStateOf(Config.suNotification) }
        SettingsDropdown(
            title = stringResource(CoreR.string.superuser_notification),
            items = notifEntries,
            selectedIndex = suNotification,
            onSelectedIndexChange = {
                suNotification = it
                Config.suNotification = it
            }
        )

        // Reauthenticate (SDK < O)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
            var reAuth by remember { mutableStateOf(Config.suReAuth) }
            SettingsSwitch(
                title = stringResource(CoreR.string.settings_su_reauth_title),
                summary = stringResource(CoreR.string.settings_su_reauth_summary),
                checked = reAuth,
                onCheckedChange = {
                    reAuth = it
                    Config.suReAuth = it
                }
            )
        }

        // Restrict (version >= 30.1)
        if (Const.Version.atLeast_30_1()) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
            var restrict by remember { mutableStateOf(Config.suRestrict) }
            SettingsSwitch(
                title = stringResource(CoreR.string.settings_su_restrict_title),
                summary = stringResource(CoreR.string.settings_su_restrict_summary),
                checked = restrict,
                onCheckedChange = {
                    restrict = it
                    Config.suRestrict = it
                }
            )
        }
    }
}

// --- Dialogs ---

internal fun UrlDraft.updateFeedUrl(): String? = acceptedText?.takeIf {
    runCatching { com.topjohnwu.magisk.update.UpdateClient.channelForUrl(it) }.isSuccess
}

@Composable
private fun UpdateChannelUrlDialog(
    initial: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var draft by rememberSaveable { mutableStateOf(UrlDraft().edit(initial)) }
    val url = remember(draft) { draft.updateFeedUrl() }

    MagiskDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = stringResource(CoreR.string.settings_update_custom_msg),
        confirmText = stringResource(android.R.string.ok),
        confirmEnabled = url != null,
        onConfirm = {
            draft.updateFeedUrl()?.let {
                onSave(it)
                onDismiss()
            }
        },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
        scrollable = true,
    ) {
        Column(modifier = Modifier.padding(top = 8.dp)) {
            OutlinedTextField(
                value = draft.text,
                onValueChange = { draft = draft.edit(it) },
                isError = draft.overflow || (draft.text.isNotBlank() && url == null),
                supportingText = {
                    val limit = if (draft.overflow) " (≤ $MAX_URL_LENGTH)" else ""
                    Text(stringResource(CoreR.string.update_feed_hint) + limit)
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun DownloadPathDialog(
    initial: String,
    onSave: (String) -> Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Retain an invalid saved value for correction. Bound the draft saved across
    // recreation one character beyond the maximum accepted length.
    var path by rememberSaveable { mutableStateOf(initial.take(MediaStoreUtils.MAX_DOWNLOAD_PATH)) }
    val preview = remember(path) { MediaStoreUtils.downloadPathPreview(path) }

    MagiskDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = stringResource(CoreR.string.settings_download_path_title),
        confirmText = stringResource(android.R.string.ok),
        confirmEnabled = preview != null,
        onConfirm = { if (onSave(path)) onDismiss() },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
        scrollable = true,
    ) {
        Column {
            Text(
                text = if (preview != null) stringResource(CoreR.string.settings_download_path_message, preview)
                    else stringResource(CoreR.string.not_available),
                modifier = Modifier.padding(bottom = 8.dp)
            )
            OutlinedTextField(
                value = path,
                onValueChange = { path = it.take(MediaStoreUtils.MAX_DOWNLOAD_PATH) },
                isError = preview == null,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
