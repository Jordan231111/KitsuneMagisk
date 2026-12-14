package com.topjohnwu.magisk.ui

import android.Manifest
import android.Manifest.permission.REQUEST_INSTALL_PACKAGES
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import com.topjohnwu.magisk.ui.module.ActionScreen
import com.topjohnwu.magisk.ui.module.ActionViewModel
import com.topjohnwu.magisk.ui.navigation.LocalNavigator
import com.topjohnwu.magisk.ui.navigation.Navigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.ui.navigation.rememberNavigator
import com.topjohnwu.magisk.ui.superuser.SuperuserDetailScreen
import com.topjohnwu.magisk.ui.superuser.SuperuserViewModel
import com.topjohnwu.magisk.view.Shortcuts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import com.topjohnwu.magisk.core.R as CoreR

class MainActivity : ComponentActivity(), SplashScreenHost {

    override val extension = ActivityExtension(this)
    override val splashController = SplashController(this)

    private val intentState = MutableStateFlow<Intent?>(null)
    private val requestedTab = MutableStateFlow<Int?>(null)
    internal val showInvalidState = MutableStateFlow(false)
    internal val showUnsupported = MutableStateFlow<List<Pair<Int, String>>>(emptyList())
    internal val showShortcutPrompt = MutableStateFlow(false)
    internal val showInstall = MutableStateFlow(false)

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base.wrap())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        intentState.value = if (savedInstanceState?.getBoolean("intent_consumed") == true) null else intent
        requestedTab.value = savedInstanceState?.getInt("pending_tab", -1)?.takeIf { it >= 0 }
        showInstall.value = savedInstanceState?.getBoolean("pending_install") == true
        extension.onCreate(savedInstanceState)
        splashController.preOnCreate()
        theme.applyStyle(R.style.Main, true)
        super.onCreate(savedInstanceState)
        splashController.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        splashController.onResume()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        extension.onSaveInstanceState(outState)
        outState.putBoolean("intent_consumed", intentState.value == null)
        outState.putInt("pending_tab", requestedTab.value ?: -1)
        outState.putBoolean("pending_install", showInstall.value)
    }

    @SuppressLint("InlinedApi")
    override fun onCreateUi(savedInstanceState: Bundle?) {
        showUnsupportedMessage()
        askForHomeShortcut()

        if (savedInstanceState == null && Config.checkUpdate) {
            extension.withPermission(Manifest.permission.POST_NOTIFICATIONS) {
                Config.checkUpdate = it
            }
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
                                    MainScreen(
                                        requestedTab = requestedTab.collectAsStateWithLifecycle().value,
                                        onTabHandled = { requestedTab.compareAndSet(it, null) },
                                        openInstall = showInstall.collectAsStateWithLifecycle().value,
                                        onInstallHandled = { showInstall.value = false },
                                        onInstallManager = { update ->
                                            com.topjohnwu.magisk.core.download.DownloadEngine.startWithActivity(
                                                this@MainActivity, com.topjohnwu.magisk.core.download.Subject.App(update))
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
                                    LaunchedEffect(key) {
                                        if (vm.flashAction.isEmpty()) {
                                            vm.flashAction = key.action
                                            vm.flashUri = key.additionalData?.toUri()
                                            if (started) {
                                                vm.recoverAfterProcessDeath()
                                            } else {
                                                started = true
                                                vm.startFlashing()
                                            }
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
            requestedTab.value = getInitialTab(currentIntent)
            if (navigator.current() != Route.Main && navigator.current() !is Route.Flash && navigator.current() !is Route.Action) {
                while (navigator.backStack.size > 1) navigator.pop()
            }
            if (currentIntent.getStringExtra(Const.Key.OPEN_SECTION) == Const.Nav.INSTALL) {
                showInstall.value = true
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
                val label = uri.moduleLabel()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
                val result = try {
                    confirmation.awaitConfirm(
                        title = getString(CoreR.string.confirm_install_title),
                        content = getString(CoreR.string.confirm_install, label),
                    )
                } finally {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(false)
                }
                if (result == ConfirmResult.Confirmed) {
                    navigator.push(Route.Flash(Const.Value.FLASH_ZIP, uri.toString()))
                }
            }
            intentState.compareAndSet(currentIntent, null)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intentState.value = intent
    }

    private fun getInitialTab(intent: Intent?): Int {
        val section = when {
            intent?.action == Intent.ACTION_APPLICATION_PREFERENCES -> Const.Nav.SETTINGS
            intent?.action == FlashUtils.INTENT_FLASH &&
                intent.getStringExtra(FlashUtils.EXTRA_FLASH_ACTION) == Const.Value.FLASH_ZIP -> Const.Nav.MODULES
            else -> intent?.getStringExtra(Const.Key.OPEN_SECTION)
        }
        return when (section) {
            Const.Nav.SUPERUSER -> Tab.SUPERUSER.ordinal
            Const.Nav.MODULES -> Tab.MODULES.ordinal
            Const.Nav.SETTINGS -> Tab.SETTINGS.ordinal
            else -> Tab.HOME.ordinal
        }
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
