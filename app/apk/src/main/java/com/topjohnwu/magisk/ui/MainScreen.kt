package com.topjohnwu.magisk.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ShortNavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteItem
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventState
import com.topjohnwu.magisk.R
import com.topjohnwu.magisk.arch.VMFactory
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.core.model.module.LocalModule
import com.topjohnwu.magisk.ui.component.rememberAppMigrationAction
import com.topjohnwu.magisk.ui.home.HomeScreen
import com.topjohnwu.magisk.ui.home.HomeViewModel
import com.topjohnwu.magisk.ui.install.InstallViewModel
import com.topjohnwu.magisk.ui.log.LogScreen
import com.topjohnwu.magisk.ui.log.LogViewModel
import com.topjohnwu.magisk.ui.module.ModuleScreen
import com.topjohnwu.magisk.ui.module.ModuleViewModel
import com.topjohnwu.magisk.ui.navigation.CollectNavEvents
import com.topjohnwu.magisk.ui.navigation.LocalNavigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.ui.settings.SettingsScreen
import com.topjohnwu.magisk.ui.settings.SettingsViewModel
import com.topjohnwu.magisk.ui.superuser.SuperuserScreen
import com.topjohnwu.magisk.ui.superuser.SuperuserViewModel
import kotlinx.coroutines.launch
import com.topjohnwu.magisk.core.R as CoreR

enum class Tab(val titleRes: Int, val iconRes: Int) {
    MODULES(CoreR.string.modules, R.drawable.ic_module),
    SUPERUSER(CoreR.string.superuser, CoreR.drawable.ic_superuser),
    HOME(CoreR.string.section_home, R.drawable.ic_home),
    LOG(CoreR.string.logs, R.drawable.ic_bug),
    SETTINGS(CoreR.string.settings, R.drawable.ic_settings);
}

internal fun List<Tab>.pageFor(request: Int?): Int {
    val target = request?.let { Tab.entries.getOrNull(it) } ?: Tab.HOME
    return indexOf(target).takeIf { it >= 0 } ?: indexOf(Tab.HOME).coerceAtLeast(0)
}

// Adjacent pages may remain composed while swiping or using a trackpad.
// Only the visible page and its nested log tab can receive Back.
@Composable
internal fun PagerPage(
    isCurrentPage: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val owner = rememberNavigationEventDispatcherOwner(enabled = isCurrentPage)
    CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
        Box(modifier, content = content)
    }
}

// Only the medium bar puts both icon and text inside the selected indicator.
// Keep the palette's foreground where it meets normal text contrast.
internal fun ColorScheme.mediumBarForeground(): Color {
    val background = secondaryContainer.toArgb()
    fun contrast(color: Color) = ColorUtils.calculateContrast(color.toArgb(), background)
    if (contrast(onSecondaryContainer) >= 4.5) return onSecondaryContainer
    return if (contrast(Color.White) > contrast(Color.Black)) Color.White else Color.Black
}

@Composable
fun MainScreen(
    modifier: Modifier = Modifier,
    requestedTab: Int? = null,
    onTabHandled: (Int) -> Unit = {},
    openInstall: Boolean = false,
    onInstallHandled: () -> Unit = {},
    onInstallManager: (UpdateInfo) -> Unit = {},
    superuserViewModel: SuperuserViewModel? = null,
    onAuthenticate: ((onSuccess: () -> Unit) -> Unit)? = null,
) {
    val isHidden = LocalContext.current.packageName != BuildConfig.APP_PACKAGE_NAME
    val onAppMigration = rememberAppMigrationAction(isHidden)
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val visibleTabs = remember {
        Tab.entries.filter { tab ->
            when (tab) {
                Tab.SUPERUSER -> Info.showSuperUser
                Tab.MODULES -> Info.env.isActive && LocalModule.loaded()
                else -> true
            }
        }
    }
    val pagerState = rememberPagerState(
        initialPage = visibleTabs.pageFor(requestedTab), pageCount = { visibleTabs.size }
    )
    LaunchedEffect(requestedTab) {
        requestedTab?.let {
            val page = visibleTabs.pageFor(it)
            if (pagerState.currentPage != page || pagerState.isScrollInProgress ||
                pagerState.currentPageOffsetFraction != 0f
            ) pagerState.scrollToPage(page)
            onTabHandled(it)
        }
    }
    val homePage = visibleTabs.indexOf(Tab.HOME)
    NavigationBackHandler(
        state = rememberNavigationEventState(currentInfo = NavigationEventInfo.None),
        isBackEnabled = pagerState.currentPage != homePage && navigator.current() == Route.Main,
        onBackCompleted = {
            scope.launch { pagerState.animateScrollToPage(homePage) }
        }
    )

    // Keep all five destinations reachable in short landscape windows.
    val systemBars = WindowInsets.systemBars
    val railHeight = LocalWindowInfo.current.containerDpSize.height -
        with(LocalDensity.current) { (systemBars.getTop(this) + systemBars.getBottom(this)).toDp() }
    val navType = NavigationSuiteScaffoldDefaults.navigationSuiteType(currentWindowAdaptiveInfo()).let {
        if (it == NavigationSuiteType.WideNavigationRailCollapsed && railHeight < 480.dp) {
            NavigationSuiteType.ShortNavigationBarMedium
        } else it
    }
    val isBar = navType == NavigationSuiteType.ShortNavigationBarCompact ||
        navType == NavigationSuiteType.ShortNavigationBarMedium
    val itemColors = if (navType == NavigationSuiteType.ShortNavigationBarMedium) {
        val scheme = MaterialTheme.colorScheme
        val foreground = remember(scheme) { scheme.mediumBarForeground() }
        ShortNavigationBarItemDefaults.colors(
            selectedIconColor = foreground,
            selectedTextColor = foreground,
            selectedIndicatorColor = scheme.secondaryContainer,
        )
    } else null
    // Let short labels grow, but keep adjacent tabs separated at large font scales.
    val labelFloor = with(LocalDensity.current) { 11.dp.toSp().value.coerceAtMost(11f).sp }
    val labelSize = remember(labelFloor) { TextAutoSize.StepBased(labelFloor, 12.sp, 0.5.sp) }
    NavigationSuiteScaffold(
        modifier = modifier.fillMaxSize(),
        navigationSuiteType = navType,
        navigationItems = {
            visibleTabs.forEachIndexed { index, tab ->
                NavigationSuiteItem(
                    navigationSuiteType = navType,
                    colors = itemColors,
                    selected = pagerState.currentPage == index,
                    onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                    icon = {
                        Icon(
                            imageVector = ImageVector.vectorResource(tab.iconRes),
                            contentDescription = null,
                        )
                    },
                    label = {
                        Text(stringResource(tab.titleRes), Modifier.padding(horizontal = 3.dp), maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            autoSize = labelSize)
                    },
                )
            }
        },
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 0,
            // With a rail, switch tabs only through the rail, not with trackpad swipes
            userScrollEnabled = isBar,
        ) { page ->
            val isCurrentPage = pagerState.currentPage == page
            PagerPage(
                isCurrentPage = isCurrentPage,
                modifier = Modifier
                    .fillMaxSize()
                    .focusProperties {
                        onEnter = {
                            if (!isCurrentPage) {
                                cancelFocusChange()
                            }
                        }
                        onExit = {
                            // With a rail, nothing is below the page, so don't let DPAD_DOWN
                            // jump into the rail; leaving to the rail is done with DPAD_LEFT.
                            val dir = requestedFocusDirection
                            if (dir == FocusDirection.Up ||
                                (!isBar && dir == FocusDirection.Down) ||
                                (isBar && (dir == FocusDirection.Left || dir == FocusDirection.Right))
                            ) {
                                cancelFocusChange()
                            }
                        }
                    }
                    .focusGroup()
            ) {
                when (visibleTabs[page]) {
                    Tab.HOME -> {
                        val vm: HomeViewModel = viewModel(factory = VMFactory)
                        val installVm: InstallViewModel = viewModel(factory = VMFactory)
                        if (isCurrentPage) {
                            val activity = LocalActivity.current
                            LifecycleStartEffect(vm) {
                                val observer = scope.launch { vm.loadWhileVisible() }
                                onStopOrDispose {
                                    observer.cancel()
                                    vm.refresh.hidden(activity?.isChangingConfigurations == true)
                                }
                            }
                        }
                        CollectNavEvents(vm, navigator)
                        CollectNavEvents(installVm, navigator)
                        HomeScreen(vm, installVm, isHidden, onAppMigration,
                            isCurrentPage = isCurrentPage,
                            openInstall = openInstall && isCurrentPage,
                            onInstallHandled = onInstallHandled,
                            onInstallManager = onInstallManager)
                    }
                    Tab.SUPERUSER -> {
                        val activity = LocalActivity.current as? ComponentActivity
                        val vm: SuperuserViewModel = superuserViewModel
                            ?: if (activity != null) {
                                viewModel(viewModelStoreOwner = activity, factory = VMFactory)
                            } else {
                                viewModel(factory = VMFactory)
                            }
                        LaunchedEffect(onAuthenticate) {
                            if (onAuthenticate != null) {
                                vm.authenticate = onAuthenticate
                            }
                        }
                        LaunchedEffect(isCurrentPage) {
                            if (isCurrentPage) vm.startLoading()
                        }
                        SuperuserScreen(vm)
                    }
                    Tab.LOG -> {
                        val vm: LogViewModel = viewModel(factory = VMFactory)
                        LaunchedEffect(isCurrentPage) {
                            if (isCurrentPage) vm.startLoading()
                        }
                        LogScreen(vm)
                    }
                    Tab.MODULES -> {
                        val vm: ModuleViewModel = viewModel(factory = VMFactory)
                        LaunchedEffect(isCurrentPage) {
                            if (isCurrentPage) vm.startLoading()
                        }
                        CollectNavEvents(vm, navigator)
                        ModuleScreen(vm)
                    }
                    Tab.SETTINGS -> {
                        val vm: SettingsViewModel = viewModel(factory = VMFactory)
                        CollectNavEvents(vm, navigator)
                        SettingsScreen(vm, isHidden, onAppMigration, isCurrentPage, onAuthenticate)
                    }
                }
            }
        }
    }
}
