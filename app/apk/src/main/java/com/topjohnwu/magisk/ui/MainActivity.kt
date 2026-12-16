package com.topjohnwu.magisk.ui

import android.Manifest
import android.Manifest.permission.REQUEST_INSTALL_PACKAGES
import android.annotation.SuppressLint
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.togetherWith
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.topjohnwu.magisk.R
import com.topjohnwu.magisk.arch.VMFactory
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.base.ActivityExtension
import com.topjohnwu.magisk.core.base.SplashController
import com.topjohnwu.magisk.core.base.SplashScreenHost
import com.topjohnwu.magisk.core.download.DownloadEngine
import com.topjohnwu.magisk.core.download.Subject
import com.topjohnwu.magisk.core.isRunningAsStub
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.tasks.AppMigration
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.moduleLabel
import com.topjohnwu.magisk.core.wrap
import com.topjohnwu.magisk.ui.component.ConfirmResult
import com.topjohnwu.magisk.ui.component.rememberConfirmDialog
import com.topjohnwu.magisk.ui.deny.DenyListScreen
import com.topjohnwu.magisk.ui.deny.DenyListViewModel
import com.topjohnwu.magisk.ui.flash.FlashScreen
import com.topjohnwu.magisk.ui.flash.FlashUtils
import com.topjohnwu.magisk.ui.flash.FlashViewModel
import com.topjohnwu.magisk.ui.home.matchesOffer
import com.topjohnwu.magisk.ui.module.ActionScreen
import com.topjohnwu.magisk.ui.module.ActionViewModel
import com.topjohnwu.magisk.ui.module.OnlineModuleSubject
import com.topjohnwu.magisk.ui.navigation.LocalNavigator
import com.topjohnwu.magisk.ui.navigation.Navigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.ui.navigation.rememberNavigator
import com.topjohnwu.magisk.ui.superuser.SuperuserDetailScreen
import com.topjohnwu.magisk.ui.superuser.SuperuserViewModel
import com.topjohnwu.magisk.view.Shortcuts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import com.topjohnwu.magisk.core.R as CoreR

// Keep only the transfer, never a dialog callback or the downloaded release notes.
// The result registry can return before a cold process has finished initialization.
internal class PendingDownload(private val start: (Subject) -> Unit) : LifecycleEventObserver {
    private var uiReady = false
    private var resumed = false
    private var request: Subject? = null
    private var ready = false

    fun offer(subject: Subject): Boolean {
        if (request != null) return false
        request = when (subject) {
            is Subject.App -> Subject.App(subject.json.copy(note = ""), subject.notifyId)
            is OnlineModuleSubject -> {
                val module = subject.module
                // Third-party metadata also has to fit the job scheduler's Binder transaction.
                if (listOf(module.id, module.name, module.version, module.zipUrl).sumOf {
                        it.length.toLong()
                    } > 65536) return false
                OnlineModuleSubject(module.copy(changelog = ""), subject.autoLaunch, subject.notifyId)
            }
            else -> return false
        }
        return true
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        // Android 10+ dispatches ON_RESUME after Activity.onPostResume returns.
        resumed = event == Lifecycle.Event.ON_RESUME
        if (resumed) dispatch()
    }

    fun onUiReady() {
        uiReady = true
        dispatch()
    }

    fun onPermissionResult() {
        if (request != null) ready = true
        dispatch()
    }

    private fun dispatch() {
        if (uiReady && resumed) takeReady()?.let(start)
    }

    fun takeReady(): Subject? {
        if (!ready) return null
        ready = false
        return request.also { request = null }
    }

    fun save(state: Bundle) {
        state.putParcelable("pending_download", request)
        state.putBoolean("download_ready", ready)
    }

    fun restore(state: Bundle) {
        request = BundleCompat.getParcelable(state, "pending_download", Subject::class.java)
        ready = request != null && state.getBoolean("download_ready")
    }
}

// A pending Install dialog belongs to its Home request. A later explicit
// destination supersedes both while a terminal screen covers the pager.
internal data class PendingDestination(val tab: Int? = null, val install: Boolean = false) {
    fun receive(intent: Intent): PendingDestination {
        if (intent.action == Intent.ACTION_APPLICATION_PREFERENCES) return PendingDestination(Tab.SETTINGS.ordinal)
        return when (intent.getStringExtra(Const.Key.OPEN_SECTION)) {
            Const.Nav.HOME -> PendingDestination(Tab.HOME.ordinal)
            Const.Nav.INSTALL -> PendingDestination(Tab.HOME.ordinal, install = true)
            Const.Nav.SUPERUSER -> PendingDestination(Tab.SUPERUSER.ordinal)
            Const.Nav.MODULES -> PendingDestination(Tab.MODULES.ordinal)
            Const.Nav.SETTINGS -> PendingDestination(Tab.SETTINGS.ordinal)
            else -> this
        }
    }
}

class MainActivity : ComponentActivity(), SplashScreenHost {

    override val extension = ActivityExtension(this)
    override val splashController = SplashController(this)

    private val pendingDownload = PendingDownload { subject ->
        // Notification permission can outlive the original Home dialog. After
        // process death the cache may be empty. The downloader always verifies
        // the original signed envelope against the selected channel again.
        if (subject is Subject.App) {
            val known = Info.update.takeIf { it.signedMetadata.isNotBlank() }
            if (!subject.json.matchesOffer(known ?: subject.json)) {
                toast(CoreR.string.update_review_required, Toast.LENGTH_LONG)
                return@PendingDownload
            }
        }
        DownloadEngine.start(applicationContext, subject)
    }
    private var freshLaunch = false
    private val updateNotifications = registerForActivityResult(RequestPermission()) { granted ->
        if (!granted) Config.checkUpdate = false
    }
    private val downloadNotifications = registerForActivityResult(RequestPermission()) {
        // A user-initiated transfer can proceed even when notifications are denied.
        pendingDownload.onPermissionResult()
    }

    private val intentState = MutableStateFlow<Intent?>(null)
    private val destination = MutableStateFlow(PendingDestination())
    internal val showInvalidState = MutableStateFlow(false)
    internal val showUnsupported = MutableStateFlow<List<Pair<Int, String>>>(emptyList())
    internal val showShortcutPrompt = MutableStateFlow(false)

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base.wrap())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        freshLaunch = savedInstanceState == null
        savedInstanceState?.let(pendingDownload::restore)
        intentState.value = if (savedInstanceState?.getBoolean("intent_consumed") == true) null else intent
        destination.value = PendingDestination(
            savedInstanceState?.getInt("pending_tab", -1)?.takeIf { it >= 0 },
            savedInstanceState?.getBoolean("pending_install") == true
        )
        splashController.preOnCreate()
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(pendingDownload)
        splashController.onCreate(savedInstanceState)
    }

    override fun onApplyThemeResource(theme: Resources.Theme, resid: Int, first: Boolean) {
        super.onApplyThemeResource(theme, resid, first)
        theme.applyStyle(R.style.Main, true)
    }

    override fun onResume() {
        super.onResume()
        splashController.onResume()
    }

    private fun needsNotificationPermission() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    @SuppressLint("InlinedApi")
    internal fun startDownload(subject: Subject) {
        if (!pendingDownload.offer(subject)) {
            toast(CoreR.string.download_file_error, Toast.LENGTH_LONG)
            return
        }
        if (needsNotificationPermission()) {
            try {
                downloadNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            } catch (_: ActivityNotFoundException) {
                // A missing system dialog has the same effect as denying notifications.
            } catch (_: SecurityException) {
                // A managed profile may prohibit the permission prompt.
            }
        }
        pendingDownload.onPermissionResult()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("intent_consumed", intentState.value == null)
        outState.putInt("pending_tab", destination.value.tab ?: -1)
        outState.putBoolean("pending_install", destination.value.install)
        pendingDownload.save(outState)
    }

    @SuppressLint("InlinedApi")
    override fun onCreateUi(savedInstanceState: Bundle?) {
        showUnsupportedMessage()
        askForHomeShortcut()

        if (freshLaunch && Config.checkUpdate && needsNotificationPermission()) {
            try {
                updateNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: ActivityNotFoundException) {
                Config.checkUpdate = false
            } catch (_: SecurityException) {
                Config.checkUpdate = false
            }
        }
        freshLaunch = false
        pendingDownload.onUiReady()

        // Resolve navigation before the pager measures its first page. External
        // installation requests still need the composable confirmation dialog.
        intentState.value?.takeUnless { it.action == FlashUtils.INTENT_FLASH }?.let {
            requestDestination(it)
            intentState.compareAndSet(it, null)
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        setContent {
            MagiskTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val navigator = rememberNavigator(Route.Main)
                    CompositionLocalProvider(LocalNavigator provides navigator) {
                        HandleFlashIntent(navigator)

                        NavDisplay(
                            backStack = navigator.backStack,
                            onBack = { navigator.pop() },
                            entryDecorators = listOf(
                                rememberSaveableStateHolderNavEntryDecorator(),
                                rememberViewModelStoreNavEntryDecorator<Any>()
                            ),
                            // Start/End follow the layout direction, so RTL slides the other way
                            transitionSpec = {
                                slideIntoContainer(SlideDirection.Start) togetherWith
                                    slideOutOfContainer(SlideDirection.Start)
                            },
                            popTransitionSpec = {
                                slideIntoContainer(SlideDirection.End) togetherWith
                                    slideOutOfContainer(SlideDirection.End)
                            },
                            predictivePopTransitionSpec = {
                                slideIntoContainer(SlideDirection.End) togetherWith
                                    slideOutOfContainer(SlideDirection.End)
                            },
                            entryProvider = entryProvider {
                                entry<Route.Main> {
                                    val superuserVm: SuperuserViewModel = viewModel(
                                        viewModelStoreOwner = this@MainActivity, factory = VMFactory
                                    )
                                    val pending by destination.collectAsStateWithLifecycle()
                                    MainScreen(
                                        requestedTab = pending.tab,
                                        onTabHandled = { tab ->
                                            destination.update { if (it.tab == tab) it.copy(tab = null) else it }
                                        },
                                        openInstall = pending.install,
                                        onInstallHandled = { destination.update { it.copy(install = false) } },
                                        onInstallManager = { update ->
                                            startDownload(Subject.App(update))
                                        },
                                        superuserViewModel = superuserVm,
                                        onAuthenticate = { action ->
                                            extension.withAuthentication { if (it) action() }
                                        }
                                    )
                                }
                                entry<Route.SystemMode> {
                                    com.topjohnwu.magisk.ui.systemmode.SystemModeScreen(onBack = { navigator.pop() })
                                }
                                entry<Route.DenyList> { _ ->
                                    val vm: DenyListViewModel = viewModel(factory = VMFactory)
                                    LaunchedEffect(Unit) { vm.startLoading() }
                                    DenyListScreen(vm, onBack = { navigator.pop() })
                                }
                                entry<Route.Flash> { key ->
                                    val vm: FlashViewModel = viewModel(factory = VMFactory)
                                    var started by rememberSaveable { mutableStateOf(false) }
                                    var fileResult by rememberSaveable { mutableStateOf<FlashViewModel.State?>(null) }
                                    var fileId by rememberSaveable { mutableStateOf<String?>(null) }
                                    LaunchedEffect(key) {
                                        if (vm.flashAction.isEmpty()) {
                                            vm.flashAction = key.action
                                            vm.flashUri = key.additionalData?.toUri()
                                            if (started) {
                                                vm.recoverAfterProcessDeath(fileResult, fileId)
                                            } else {
                                                if (vm.isFileOperation) fileId = UUID.randomUUID().toString()
                                                started = true
                                                vm.startFlashing(fileId)
                                            }
                                        }
                                        // Save only a completed file result. Never persist the terminal transcript.
                                        if (vm.isFileOperation) {
                                            fileResult = vm.flashState.first { it != FlashViewModel.State.FLASHING }
                                        }
                                    }
                                    FlashScreen(vm, onBack = { navigator.pop() })
                                }
                                entry<Route.SuperuserDetail> { key ->
                                    val vm: SuperuserViewModel = viewModel(
                                        viewModelStoreOwner = this@MainActivity, factory = VMFactory
                                    )
                                    LaunchedEffect(Unit) {
                                        vm.authenticate = { onSuccess ->
                                            extension.withAuthentication { if (it) onSuccess() }
                                        }
                                    }
                                    SuperuserDetailScreen(
                                        uid = key.uid,
                                        viewModel = vm,
                                        onBack = { navigator.pop() },
                                        onAuthenticate = { action ->
                                            extension.withAuthentication { if (it) action() }
                                        }
                                    )
                                }
                                entry<Route.Action> { key ->
                                    val vm: ActionViewModel = viewModel(factory = VMFactory)
                                    var started by rememberSaveable { mutableStateOf(false) }
                                    LaunchedEffect(key) {
                                        if (vm.actionId.isEmpty()) {
                                            vm.actionId = key.id
                                            vm.actionName = key.name
                                            if (started) vm.recoverAfterProcessDeath() else {
                                                started = true
                                                vm.startRunAction()
                                            }
                                        }
                                    }
                                    ActionScreen(vm, actionName = key.name, onBack = { navigator.pop() })
                                }
                            }
                        )
                    }
                    MainActivityDialogs(
                        showInvalid = showInvalidState.collectAsStateWithLifecycle().value,
                        unsupportedMessages = showUnsupported.collectAsStateWithLifecycle().value,
                        showShortcut = showShortcutPrompt.collectAsStateWithLifecycle().value,
                        onInvalidConfirmed = {
                            showInvalidState.value = false
                            handleInvalidStateInstall()
                        },
                        onShortcutConfirmed = {
                            showShortcutPrompt.value = false
                            Shortcuts.addHomeIcon(this@MainActivity)
                        },
                        onShortcutDismissed = {
                            showShortcutPrompt.value = false
                        }
                    )
                }
            }
        }
    }

    @Composable
    private fun HandleFlashIntent(navigator: Navigator) {
        val confirmation = rememberConfirmDialog()
        val currentIntent = intentState.collectAsStateWithLifecycle().value
        LaunchedEffect(currentIntent) {
            currentIntent ?: return@LaunchedEffect
            if (currentIntent.action != Intent.ACTION_MAIN || currentIntent.hasExtra(Const.Key.OPEN_SECTION)) {
                showShortcutPrompt.value = false
            }
            if (currentIntent.action == FlashUtils.INTENT_FLASH) {
                val action = currentIntent.getStringExtra(FlashUtils.EXTRA_FLASH_ACTION)
                val uri = currentIntent.getStringExtra(FlashUtils.EXTRA_FLASH_URI)?.toUri()
                // This launcher is exported. An incoming intent is not consent
                // to run a root operation, even when it came from a notification.
                if (action != Const.Value.FLASH_ZIP || uri == null ||
                    (uri.scheme != "file" && uri.scheme != "content")) {
                    intentState.compareAndSet(currentIntent, null)
                    return@LaunchedEffect
                }
                fun busy(): Boolean {
                    if (!navigator.hasOperation) return false
                    if (intentState.compareAndSet(currentIntent, null)) {
                        toast(CoreR.string.finish_current_operation, Toast.LENGTH_LONG)
                    }
                    return true
                }
                if (busy()) return@LaunchedEffect
                val label = uri.moduleLabel()
                if (busy()) return@LaunchedEffect
                destination.value = PendingDestination(Tab.MODULES.ordinal)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
                val result = try {
                    confirmation.awaitConfirm(
                        title = getString(CoreR.string.confirm_install_title),
                        content = getString(CoreR.string.confirm_install, label),
                    )
                } finally {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(false)
                }
                if (result == ConfirmResult.Confirmed && !busy() && intentState.compareAndSet(currentIntent, null)) {
                    navigator.push(Route.Flash(Const.Value.FLASH_ZIP, uri.toString()))
                    return@LaunchedEffect
                }
            } else {
                requestDestination(currentIntent)
            }
            intentState.compareAndSet(currentIntent, null)
        }
    }

    private fun requestDestination(currentIntent: Intent) {
        // A plain launcher intent resumes the current page. For an explicit destination,
        // the main screen consumes the request when it becomes visible again.
        destination.update { it.receive(currentIntent) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intentState.value = intent
    }

    @SuppressLint("InlinedApi")
    override fun showInvalidStateMessage() {
        showInvalidState.value = true
    }

    internal fun handleInvalidStateInstall() {
        extension.withPermission(REQUEST_INSTALL_PACKAGES) {
            if (!it) {
                toast(CoreR.string.install_unknown_denied, Toast.LENGTH_SHORT)
                showInvalidState.value = true
            } else {
                lifecycleScope.launch {
                    if (Info.isRooted) {
                        if (!AppMigration.restoreApp(this@MainActivity)) {
                            toast(CoreR.string.failure, Toast.LENGTH_LONG)
                        }
                    } else {
                        showInvalidState.value = true
                        if (!AppMigration.restoreWithoutRoot(this@MainActivity)) {
                            toast(CoreR.string.failure, Toast.LENGTH_LONG)
                        }
                    }
                }
            }
        }
    }

    private fun showUnsupportedMessage() {
        val messages = mutableListOf<Pair<Int, String>>()
        runtimeWarning(Info.env)?.let { messages.add(it) }
        if (!Info.isEmulator && Info.env.isActive && System.getenv("PATH")
                ?.split(':')
                ?.filterNot { File("$it/magisk").exists() }
                ?.any { File("$it/su").exists() } == true) {
            messages.add(CoreR.string.unsupport_general_title to getString(CoreR.string.unsupport_other_su_msg))
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) {
            messages.add(CoreR.string.unsupport_general_title to getString(CoreR.string.unsupport_system_app_msg))
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_EXTERNAL_STORAGE != 0) {
            messages.add(CoreR.string.unsupport_general_title to getString(CoreR.string.unsupport_external_storage_msg))
        }

        if (messages.isNotEmpty()) {
            showUnsupported.value = messages
        }
    }

    private fun askForHomeShortcut() {
        // An optional launcher prompt must not cover a requested destination.
        if (intent.action == Intent.ACTION_MAIN && !intent.hasExtra(Const.Key.OPEN_SECTION) &&
            isRunningAsStub && !Config.askedHome &&
            ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            Config.askedHome = true
            showShortcutPrompt.value = true
        }
    }
}

internal fun Context.runtimeWarning(env: Info.Env): Pair<Int, String>? = when {
    !env.isUnsupported -> null
    env.isBelowMinimum -> CoreR.string.unsupport_magisk_title to
        getString(CoreR.string.unsupport_magisk_msg, Const.Version.MIN_VERSION)
    env.identity?.applicationId != BuildConfig.APP_PACKAGE_NAME ->
        CoreR.string.unsupport_general_title to getString(CoreR.string.unsupport_package_msg)
    else -> CoreR.string.unsupport_general_title to getString(CoreR.string.unsupport_protocol_msg)
}

@Composable
private fun MainActivityDialogs(
    showInvalid: Boolean,
    unsupportedMessages: List<Pair<Int, String>>,
    showShortcut: Boolean,
    onInvalidConfirmed: () -> Unit,
    onShortcutConfirmed: () -> Unit,
    onShortcutDismissed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val resources = LocalResources.current
    val invalidDialog = rememberConfirmDialog(
        onConfirm = onInvalidConfirmed,
        onDismiss = {}
    )

    LaunchedEffect(showInvalid) {
        if (showInvalid) {
            invalidDialog.showConfirm(
                title = resources.getString(CoreR.string.unsupport_nonroot_stub_title),
                content = resources.getString(CoreR.string.unsupport_nonroot_stub_msg) + "\n\n" +
                    resources.getString(CoreR.string.hidden_restore_defaults),
                confirm = resources.getString(CoreR.string.install),
            )
        }
    }

    var currentUnsupportedIndex by rememberSaveable { mutableIntStateOf(0) }
    val unsupportedDialog = rememberConfirmDialog(
        onConfirm = { currentUnsupportedIndex++ },
        onDismiss = { currentUnsupportedIndex++ }
    )

    val currentUnsupported = unsupportedMessages.getOrNull(currentUnsupportedIndex)
    LaunchedEffect(currentUnsupported) {
        if (currentUnsupported != null) {
            val (titleRes, message) = currentUnsupported
            unsupportedDialog.showConfirm(
                title = resources.getString(titleRes),
                content = message,
            )
        }
    }

    if (showShortcut) {
        val shortcutDialog = rememberConfirmDialog(
            onConfirm = onShortcutConfirmed,
            onDismiss = onShortcutDismissed
        )
        LaunchedEffect(Unit) {
            shortcutDialog.showConfirm(
                title = resources.getString(CoreR.string.add_shortcut_title),
                content = resources.getString(CoreR.string.add_shortcut_msg),
            )
        }
    }
}
