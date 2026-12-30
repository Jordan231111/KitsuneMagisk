package com.topjohnwu.magisk.test

import android.Manifest.permission.REQUEST_INSTALL_PACKAGES
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import androidx.annotation.Keep
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.cmp
import com.topjohnwu.magisk.core.download.Subject
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.core.model.module.OnlineModule
import com.topjohnwu.magisk.core.model.ColorMode
import com.topjohnwu.magisk.core.model.HideFailure
import com.topjohnwu.magisk.core.model.HideStatus
import com.topjohnwu.magisk.core.model.su.SuLog
import com.topjohnwu.magisk.core.model.su.SuPolicy
import com.topjohnwu.magisk.core.repository.RuntimeLog
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.moduleLabel
import com.topjohnwu.magisk.core.utils.migrateLegacyLocale
import com.topjohnwu.magisk.ui.MainActivity
import com.topjohnwu.magisk.ui.Tab
import com.topjohnwu.magisk.ui.pageFor
import com.topjohnwu.magisk.ui.ManagerPalette
import com.topjohnwu.magisk.ui.mediumBarForeground
import com.topjohnwu.magisk.ui.PendingDownload
import com.topjohnwu.magisk.ui.PendingDestination
import com.topjohnwu.magisk.ui.module.OnlineModuleSubject
import com.topjohnwu.magisk.ui.ThemeState
import com.topjohnwu.magisk.ui.surequest.requestDuration
import com.topjohnwu.magisk.ui.component.ConfirmDialogHandleImpl
import com.topjohnwu.magisk.ui.component.ConfirmResult
import com.topjohnwu.magisk.ui.component.guardedPermissionRequest
import com.topjohnwu.magisk.ui.component.launchSystemDialog
import com.topjohnwu.magisk.ui.component.missingOutputPermission
import com.topjohnwu.magisk.ui.component.MAX_URL_LENGTH
import com.topjohnwu.magisk.ui.component.UrlDraft
import com.topjohnwu.magisk.ui.deny.AppProcessInfo
import com.topjohnwu.magisk.ui.deny.CmdlineListItem
import com.topjohnwu.magisk.ui.deny.DenyAppState
import com.topjohnwu.magisk.ui.deny.ISOLATED_MAGIC
import com.topjohnwu.magisk.ui.install.InstallChoices
import com.topjohnwu.magisk.ui.install.InstallViewModel
import com.topjohnwu.magisk.ui.install.cacheReleaseNotes
import com.topjohnwu.magisk.ui.install.firmwareUri
import com.topjohnwu.magisk.ui.install.isLocalPatchInput
import com.topjohnwu.magisk.ui.install.loadInstallNotes
import com.topjohnwu.magisk.ui.log.LogViewModel
import com.topjohnwu.magisk.ui.navigation.Navigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.ui.readColorMode
import com.topjohnwu.magisk.ui.settings.SettingsViewModel
import com.topjohnwu.magisk.ui.settings.updateFeedUrl
import com.topjohnwu.magisk.ui.superuser.changedAccess
import com.topjohnwu.magisk.ui.superuser.changedRestriction
import java.io.Closeable
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import com.topjohnwu.magisk.core.R as CoreR

@Keep
@RunWith(AndroidJUnit4::class)
class ManagerPreferencesTest {
    private val appContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun deletedLegacyRowsStayGoneWhenTheEditorReloads() {
        // Only construct the editor from synthetic saved records. No live policy edits.
        val pkg = appContext.packageName
        val first = "$pkg:archivedA"
        val second = "$pkg:archivedB"
        val unrelated = "$pkg.other:archivedA"
        fun reload(vararg names: String): DenyAppState {
            val records = names.map { CmdlineListItem("$ISOLATED_MAGIC|$it") }
            return DenyAppState(AppProcessInfo(appContext.applicationInfo, appContext.packageManager, records))
        }
        val saved = reload(first, second, unrelated)
        assertEquals(setOf(first, second), saved.processes.filter { it.isEnabled }.map { it.process.name }.toSet())
        val remaining = reload(second, unrelated)
        assertEquals(second, remaining.processes.single { it.isEnabled }.process.name)
        assertFalse(remaining.processes.any { it.process.name == first })
        val cleared = reload(unrelated)
        assertFalse(cleared.isChecked)
        assertFalse(cleared.initiallyChecked)
    }

    private val initial = HideStatus(
        ready = true, enabled = false, mode = "hide", configuredMode = "hide",
        rebootRequired = false, engine = "logcat", configuredProvider = "core"
    )

    @Test
    fun testConfirmationBelongsToOneRequestEvenWithIdenticalLabels() = runBlocking {
        val dialog = ConfirmDialogHandleImpl()
        val first = async(start = CoroutineStart.UNDISPATCHED) { dialog.awaitConfirm("Review") }
        val old = checkNotNull(dialog.pending)
        val second = async(start = CoroutineStart.UNDISPATCHED) { dialog.awaitConfirm("Review") }
        val current = checkNotNull(dialog.pending)
        assertEquals(ConfirmResult.Canceled, first.await())
        assertTrue(!dialog.resolve(old, ConfirmResult.Confirmed))
        assertTrue(!second.isCompleted)
        assertTrue(dialog.resolve(current, ConfirmResult.Canceled))
        assertEquals(ConfirmResult.Canceled, second.await())
        assertTrue(!dialog.resolve(current, ConfirmResult.Confirmed))
        assertNull(dialog.pending)

        val canceled = async(start = CoroutineStart.UNDISPATCHED) { dialog.awaitConfirm("Cancel") }
        canceled.cancelAndJoin()
        assertNull(dialog.pending)
        dialog.showConfirm("Retry")
        val retry = checkNotNull(dialog.pending)
        assertEquals("Retry", retry.visuals.title)
        assertTrue(dialog.resolve(retry, ConfirmResult.Confirmed))
        assertTrue(!dialog.resolve(retry, ConfirmResult.Confirmed))
    }

    @Test
    fun testRestrictionEditsCannotGrantAccessToDeniedOrUnknownPolicies() {
        val denied = SuPolicy(10001, policy = SuPolicy.DENY)
        assertNull(denied.changedRestriction())
        for (value in listOf(SuPolicy.QUERY, -1, Int.MAX_VALUE)) {
            val unknown = denied.copy(policy = value)
            assertNull(unknown.changedRestriction())
            assertNull(unknown.changedAccess(false))
            assertNull(unknown.changedAccess(true))
        }
        assertEquals(SuPolicy.RESTRICT, denied.changedAccess(true))
        assertEquals(SuPolicy.ALLOW, denied.changedAccess(false))
        val restricted = denied.copy(policy = SuPolicy.RESTRICT)
        val granted = denied.copy(policy = SuPolicy.ALLOW)
        assertEquals(SuPolicy.ALLOW, restricted.changedRestriction())
        assertEquals(SuPolicy.RESTRICT, granted.changedRestriction())
        for (grant in listOf(restricted, granted)) {
            assertEquals(SuPolicy.DENY, grant.changedAccess(true))
            assertEquals(SuPolicy.DENY, grant.changedAccess(false))
        }
    }

    @Test
    fun testNotificationResultSurvivesRecreationAndCanOnlyStartOneDownload() {
        fun recreate(old: PendingDownload): PendingDownload {
            val parcel = Parcel.obtain()
            return try {
                parcel.writeBundle(Bundle().also(old::save))
                parcel.setDataPosition(0)
                val state = checkNotNull(parcel.readBundle(Subject::class.java.classLoader))
                PendingDownload { error("Not resumed") }.apply { restore(state) }
            } finally {
                parcel.recycle()
            }
        }
        val json = UpdateInfo("Next", 123, "https://example.org/manager.apk",
            note = "description", signedMetadata = "signed", channel = "beta")
        val module = OnlineModule("test", "First", "1", 1, "https://example.org/m.zip", "long notes")
        val first = PendingDownload { error("Not resumed") }
        assertTrue(first.offer(Subject.App(json, 42)))
        assertFalse(first.offer(OnlineModuleSubject(module, false, 43)))
        val waiting = recreate(first)
        assertNull(waiting.takeReady())
        waiting.onPermissionResult()
        val ready = recreate(waiting)
        val app = ready.takeReady() as Subject.App
        assertEquals(json.copy(note = ""), app.json)
        assertEquals(42, app.notifyId)
        ready.onPermissionResult()
        assertNull(ready.takeReady())
        assertFalse(ready.offer(OnlineModuleSubject(module.copy(name = "a".repeat(65537)), true, 44)))
        assertTrue(ready.offer(OnlineModuleSubject(module, false, 45)))
        val restored = recreate(ready)
        restored.onPermissionResult()
        val request = restored.takeReady() as OnlineModuleSubject
        assertEquals(module.copy(changelog = ""), request.module)
        assertFalse(request.autoLaunch)
        assertEquals(45, request.notifyId)
        assertNull(recreate(restored).takeReady())
    }

    @Test
    fun downloadWaitsForBothThePermissionResultAndAResumedManager() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val owner = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this)
            }
            val sent = mutableListOf<Int>()
            val pending = PendingDownload { sent.add(it.notifyId) }
            owner.lifecycle.addObserver(pending)
            fun move(event: Lifecycle.Event) = owner.lifecycle.handleLifecycleEvent(event)
            move(Lifecycle.Event.ON_CREATE)
            move(Lifecycle.Event.ON_START)
            assertTrue(pending.offer(Subject.App(UpdateInfo(), 50)))
            pending.onPermissionResult()
            move(Lifecycle.Event.ON_RESUME)
            assertTrue(sent.isEmpty())
            pending.onUiReady()
            assertEquals(listOf(50), sent)
            val module = OnlineModule("test", "Test", "1", 1, "https://example.org/m.zip", "")
            assertTrue(pending.offer(OnlineModuleSubject(module, false, 51)))
            move(Lifecycle.Event.ON_PAUSE)
            pending.onPermissionResult()
            assertEquals(listOf(50), sent)
            move(Lifecycle.Event.ON_RESUME)
            assertEquals(listOf(50, 51), sent)
            move(Lifecycle.Event.ON_PAUSE)
            move(Lifecycle.Event.ON_RESUME)
            assertEquals(listOf(50, 51), sent)
            assertTrue(pending.offer(Subject.App(UpdateInfo(), 52)))
            pending.onPermissionResult()
            assertEquals(listOf(50, 51, 52), sent)
            move(Lifecycle.Event.ON_DESTROY)
        }
    }

    @Test
    fun testUnavailableFilePickerDoesNotPreventRetry() {
        assertFalse(launchSystemDialog { throw ActivityNotFoundException() })
        assertFalse(launchSystemDialog { throw SecurityException() })
        var launches = 0
        assertTrue(launchSystemDialog { launches++ })
        assertEquals(1, launches)
    }

    @Test
    fun testUnavailablePermissionPromptDeniesOnceAndAllowsRetry() {
        for (permission in listOf(WRITE_EXTERNAL_STORAGE, "android.permission.POST_NOTIFICATIONS")) {
            val results = mutableListOf<Boolean>()
            var attempts = 0
            val request = guardedPermissionRequest({ requested ->
                assertEquals(permission, requested)
                when (++attempts) {
                    1 -> throw ActivityNotFoundException()
                    2 -> throw SecurityException()
                    3 -> Unit
                    else -> error("Unexpected launcher failure")
                }
            }) { results.add(it) }
            request(permission)
            assertEquals(listOf(false), results)
            request(permission)
            assertEquals(listOf(false, false), results)
            request(permission)
            assertEquals(3, attempts)
            // A successful launch must wait for the system's permission result.
            assertEquals(listOf(false, false), results)
            assertThrows(IllegalStateException::class.java) { request(permission) }
            assertEquals(listOf(false, false), results)
        }
    }

    @Test
    fun testOutputPermissionFollowsStorageBackendAndInstallSource() {
        for (sdk in listOf(23, 25, 26, 29, 30, 35)) {
            val writes = if (sdk < 30) WRITE_EXTERNAL_STORAGE else null
            val installs = if (sdk >= 26) REQUEST_INSTALL_PACKAGES else null
            // Patches, logs and module downloads never need install-source approval.
            assertEquals(writes, missingOutputPermission(sdk, false) { false })
            assertNull(missingOutputPermission(sdk, false) {
                assertEquals(WRITE_EXTERNAL_STORAGE, it)
                true
            })
            // Recheck both permissions when returning from Android Settings.
            assertEquals(writes ?: installs, missingOutputPermission(sdk, true) { false })
            assertEquals(installs, missingOutputPermission(sdk, true) { it == WRITE_EXTERNAL_STORAGE })
            assertEquals(writes, missingOutputPermission(sdk, true) { it == REQUEST_INSTALL_PACKAGES })
            assertNull(missingOutputPermission(sdk, true) { true })
        }
    }

    @Test
    fun testCustomChannelCancellationAndSettingsRecreation() {
        val prefs = Config.prefs
        val channel = prefs.all[Config.Key.RELEASE_CHANNEL] as Int?
        val url = prefs.getString(Config.Key.CUSTOM_CHANNEL, null)
        val dir = prefs.getString(Config.Key.DOWNLOAD_DIR, null)
        val random = prefs.all[Config.Key.RAND_NAME] as Boolean?
        try {
            Config.updateChannel = Config.Value.BETA_CHANNEL
            Config.customChannelUrl = ""
            val vm = SettingsViewModel()
            assertFalse(vm.selectChannel(Config.Value.CUSTOM_CHANNEL))
            assertEquals(Config.Value.BETA_CHANNEL, Config.updateChannel)
            assertEquals(Config.Value.BETA_CHANNEL, SettingsViewModel().appSettings.value.channel)

            val custom = "https://example.invalid/updates/beta.json"
            vm.saveCustomUrl(" $custom ")
            vm.setDownloadDir("Kitsune downloads")
            vm.setRandomName(!vm.appSettings.value.randomName)
            val saved = vm.appSettings.value
            assertEquals(Config.Value.CUSTOM_CHANNEL, saved.channel)
            assertEquals(custom, saved.customUrl)
            assertEquals("Kitsune downloads", saved.downloadDir)
            assertEquals(Config.randName, saved.randomName)
            assertEquals(saved, SettingsViewModel().appSettings.value)

            Config.updateChannel = Config.Value.STABLE_CHANNEL
            vm.refreshAppSettings()
            assertEquals(Config.Value.STABLE_CHANNEL, vm.appSettings.value.channel)
        } finally {
            val edit = prefs.edit()
            if (channel == null) edit.remove(Config.Key.RELEASE_CHANNEL)
            else edit.putInt(Config.Key.RELEASE_CHANNEL, channel)
            if (random == null) edit.remove(Config.Key.RAND_NAME)
            else edit.putBoolean(Config.Key.RAND_NAME, random)
            edit.putString(Config.Key.CUSTOM_CHANNEL, url)
                .putString(Config.Key.DOWNLOAD_DIR, dir).commit()
            com.topjohnwu.magisk.core.Info.resetUpdate()
        }
    }

    @Test
    fun testDownloadPathRowIsReadable() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(runner)
        val automation = runner.uiAutomation
        val pkg = appContext.packageName
        returnToLauncher(device, automation)
        val component = MainActivity::class.java.cmp(pkg).flattenToString()
        val result = AutoCloseInputStream(automation.executeShellCommand(
            "am start -W -n $component -a ${Intent.ACTION_APPLICATION_PREFERENCES}"
        )).reader().use { it.readText() }
        val title = appContext.getString(CoreR.string.settings_download_path_title)
        val initial = Config.downloadDir
        val draft = if (initial == "Draft") "Draft2" else "Draft"
        try {
            val settings = By.selected(true).hasDescendant(By.text(appContext.getString(CoreR.string.settings)))
            assertTrue("Settings did not open: $result", device.wait(Until.hasObject(settings), 10000))
            assertSettingsRow(device, automation, pkg, title, MediaStoreUtils.fullPath(initial),
                appContext.getString(CoreR.string.settings_customization))
            assertHomeLabel(device, automation, pkg, title, click = true)
            val editor = By.pkg(pkg).clazz(android.widget.EditText::class.java)
            val field = checkNotNull(device.wait(Until.findObject(editor), 5000)) {
                "Download path editor is inaccessible"
            }
            // Input via accessibility works even on guests with no software keyboard.
            field.text = draft
            val dismiss = appContext.getString(android.R.string.cancel)
            val button = automation.activeDialogButton(pkg, draft, dismiss,
                android.os.SystemClock.uptimeMillis() + 10000)
            assertFalse("Download path editor is clipped", field.visibleBounds.isEmpty)
            assertTrue("Cancel touch was rejected at $button", device.click(button.centerX(), button.centerY()))
            assertTrue("Editor remained open after Cancel", device.wait(Until.gone(editor), 5000))
            assertEquals(initial, Config.downloadDir)
        } finally {
            if (Config.downloadDir == draft) Config.downloadDir = initial
            device.pressHome()
        }
    }

    @Test
    fun testExplicitShortcutReplacesPendingInstallAndPlainResumePreservesIt() {
        fun open(section: String) = Intent(Intent.ACTION_MAIN).putExtra(Const.Key.OPEN_SECTION, section)
        val install = PendingDestination().receive(open(Const.Nav.INSTALL))
        assertEquals(PendingDestination(Tab.HOME.ordinal, install = true), install)
        assertEquals(install, install.receive(Intent(Intent.ACTION_MAIN)))
        assertEquals(install, install.receive(open("unknown")))
        assertEquals(PendingDestination(Tab.HOME.ordinal), install.receive(open(Const.Nav.HOME)))
        assertEquals(PendingDestination(Tab.MODULES.ordinal), install.receive(open(Const.Nav.MODULES)))
        val settings = install.receive(open(Const.Nav.SETTINGS))
        assertEquals(PendingDestination(Tab.SETTINGS.ordinal), settings.receive(Intent(Intent.ACTION_MAIN)))
        assertEquals(settings, install.receive(open(Const.Nav.INSTALL).setAction(Intent.ACTION_APPLICATION_PREFERENCES)))
    }

    @Test
    fun testDialogActionWrapping() = assertDialogActionWrapping()

    @Test
    fun testActiveDialogRequiresMatchingForegroundTextAndButton() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(runner)
        val automation = runner.uiAutomation
        val pkg = appContext.packageName
        val component = MainActivity::class.java.cmp(pkg).flattenToString()
        val label = appContext.getString(CoreR.string.settings_color_mode)
        val dismiss = appContext.getString(android.R.string.cancel)
        returnToLauncher(device, automation)
        // Launcher cleanup can fail independently of a foreground dialog assertion.
        Closeable { returnToLauncher(device, automation) }.use {
            val launch = AutoCloseInputStream(automation.executeShellCommand(
                "am start -W -n $component -a ${Intent.ACTION_APPLICATION_PREFERENCES}"
            )).reader().use { it.readText() }
            assertTrue("Settings launch failed: $launch",
                launch.contains("Status: ok") || launch.contains("Status: timeout"))
            try {
                assertHomeLabel(device, automation, pkg, label, click = true)
            } catch (e: AssertionError) {
                throw AssertionError("Settings launch: $launch, foreground: ${device.currentPackageName}", e)
            }
            // The title and current choice also appear behind the dialog.
            val current = ThemeState.mode
            val option = appContext.getString(if (current.appearanceIndex == 2)
                CoreR.string.color_mode_light else CoreR.string.color_mode_dark)
            val button = automation.activeDialogButton(pkg, option, dismiss,
                android.os.SystemClock.uptimeMillis() + 10000)
            assertTrue("Active option is not visible", automation.awaitActiveText(pkg, option, 0))
            assertFalse("Another package matched the active option",
                automation.awaitActiveText("android", option, 0))
            assertFalse("Background text matched through the active dialog",
                automation.awaitActiveText(pkg, appContext.getString(CoreR.string.settings_customization), 0))
            assertTrue("Cancel touch was rejected at $button", device.click(button.centerX(), button.centerY()))
            assertTrue("Cancel remained visible after one touch at $button",
                device.wait(Until.gone(By.text(dismiss)), 5000))
            assertEquals(current, ThemeState.mode)
            assertHomeLabel(device, automation, pkg, label)
        }
    }

    @Test
    fun testSettingsSharesPendingReadAndAllowsRetryAfterFailure() {
        val runner = InstrumentationRegistry.getInstrumentation()
        var reads = 0
        val first = CompletableDeferred<HideStatus>()
        val vm = SettingsViewModel(readStatus = {
            if (++reads == 1) first.await() else initial
        })
        runner.runOnMainSync { repeat(25) { vm.refreshHide() } }
        assertEquals(1, reads)
        val error = HideFailure(7)
        runner.runOnMainSync { first.completeExceptionally(error) }
        assertEquals(SettingsViewModel.HideUiState(failure = error.messageRes), vm.hideState.value)
        runner.runOnMainSync { vm.refreshHide() }
        assertEquals(2, reads)
        assertEquals(SettingsViewModel.HideUiState(status = initial), vm.hideState.value)
    }

    @Test
    fun testFailedPolicyRefreshKeepsThePreviousChoiceReadOnly() {
        val runner = InstrumentationRegistry.getInstrumentation()
        var reads = 0
        var writes = 0
        val vm = SettingsViewModel(
            readStatus = {
                if (++reads == 2) throw HideFailure(7)
                initial
            },
            saveSetting = { _, _ -> writes++; initial }
        )
        runner.runOnMainSync {
            vm.refreshHide()
            vm.refreshHide()
            assertEquals(initial, vm.hideState.value.status)
            assertNotNull(vm.hideState.value.failure)
            vm.configureHide("test")
            assertEquals(0, writes)
            vm.refreshHide()
            assertEquals(SettingsViewModel.HideUiState(status = initial), vm.hideState.value)
        }
    }

    @Test
    fun testSettingsIgnoresLateResultsAfterSave() {
        val runner = InstrumentationRegistry.getInstrumentation()
        for (fail in listOf(false, true)) {
            var reads = 0
            var writes = 0
            val old = CompletableDeferred<HideStatus>()
            val saved = CompletableDeferred<HideStatus>()
            val vm = SettingsViewModel(
                readStatus = {
                    // Simulate a blocking read that returns even after cancellation.
                    if (++reads == 1) initial else withContext(NonCancellable) { old.await() }
                },
                saveSetting = { _, _ ->
                    writes++
                    saved.await()
                }
            )
            runner.runOnMainSync {
                vm.refreshHide()
                vm.refreshHide()
                vm.configureHide("test")
                vm.configureHide("test")
                repeat(25) { vm.refreshHide() }
            }
            assertEquals(2, reads)
            assertEquals(1, writes)
            assertTrue(vm.hideState.value.busy)
            val updated = initial.copy(rebootRequired = true)
            runner.runOnMainSync { saved.complete(updated) }
            runner.runOnMainSync {
                if (fail) old.completeExceptionally(HideFailure(7)) else old.complete(initial)
            }
            assertEquals(SettingsViewModel.HideUiState(status = updated), vm.hideState.value)
        }
    }

    @Test
    fun testMediumNavigationLabelContrastsWithItsSelectionIndicator() {
        fun checkIndicator(foreground: Color, background: Color) {
            val a = foreground.luminance()
            val b = background.luminance()
            val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
            assertTrue("Selected label contrast $ratio for $foreground on $background", ratio >= 4.5f)
        }
        for (palette in ManagerPalette.entries) {
            for (dark in listOf(false, true)) {
                val scheme = palette.colors(dark)
                checkIndicator(scheme.mediumBarForeground(), scheme.secondaryContainer)
            }
        }
        // System colors observed on an API 35 landscape guest.
        val scheme = ManagerPalette.NEXT.colors(false).copy(
            secondary = Color(0xff3c4255), secondaryContainer = Color(0xff6e7488),
            onSecondaryContainer = Color.White,
        )
        assertEquals(Color.White, scheme.mediumBarForeground())
        val lowContrast = scheme.copy(onSecondaryContainer = scheme.secondary)
        checkIndicator(lowContrast.mediumBarForeground(), lowContrast.secondaryContainer)
    }

    @Test
    fun testInitialDestinationUsesVisiblePagesAndFallsBackToHome() {
        for (tabs in listOf(Tab.entries.toList(), listOf(Tab.HOME, Tab.LOG, Tab.SETTINGS),
            listOf(Tab.SUPERUSER, Tab.HOME, Tab.LOG, Tab.SETTINGS))) {
            for (tab in Tab.entries) {
                val expected = if (tab in tabs) tab else Tab.HOME
                assertEquals(expected, tabs[tabs.pageFor(tab.ordinal)])
            }
            for (request in listOf(null, -1, Int.MAX_VALUE))
                assertEquals(Tab.HOME, tabs[tabs.pageFor(request)])
        }
    }

    @Test
    fun testNavigationKeepsOneRootAndOneTopEntry() {
        val navigator = Navigator(Route.Main)
        val route = Route.Flash(Const.Value.PATCH_FILE, "content://fixture/image")
        repeat(2) { navigator.push(route) }
        val next = Route.Flash(Const.Value.FLASH_ZIP, "content://fixture/other")
        val action = Route.Action("fixture", "Test")
        navigator.push(next)
        navigator.push(action)
        assertEquals(route, navigator.current())
        assertEquals(2, navigator.backStack.size)
        assertTrue(navigator.pop())
        navigator.push(action)
        navigator.push(next)
        assertEquals(action, navigator.current())
        assertTrue(navigator.pop())
        navigator.push(next)
        assertEquals(next, navigator.current())
        assertTrue(navigator.pop())
        assertTrue(!navigator.pop())
        assertEquals(Route.Main, navigator.current())
        assertEquals(Route.Main, Navigator.Saver.restore(emptyList<Route>())?.current())
    }

    private fun recreateDraft(draft: UrlDraft): UrlDraft {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(Bundle().apply { putParcelable("draft", draft) })
            parcel.setDataPosition(0)
            val state = checkNotNull(parcel.readBundle(UrlDraft::class.java.classLoader))
            @Suppress("DEPRECATION")
            checkNotNull(state.getParcelable<UrlDraft>("draft"))
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun testOversizedUpdateFeedCannotSubmitAPreviousChoiceOrATruncatedPrefix() {
        val original = "https://example.org/beta.json"
        val valid = UrlDraft().edit(original)
        assertEquals(original, valid.updateFeedUrl())
        val limit = "https://example.org/".padEnd(MAX_URL_LENGTH - "/stable.json".length, 'a') + "/stable.json"
        assertEquals(limit, valid.edit(limit).updateFeedUrl())
        val rejected = valid.edit(limit + "x")
        assertTrue(rejected.overflow)
        assertEquals(original, rejected.text)
        assertNull(rejected.updateFeedUrl())
        val restored = recreateDraft(rejected)
        assertEquals(rejected, restored)
        assertNull(restored.updateFeedUrl())
        assertNull(UrlDraft().edit(limit + "x").updateFeedUrl())
        assertNull(rejected.edit("http://example.org/beta.json").updateFeedUrl())
        assertNull(rejected.edit("https://example.org/unknown.json").updateFeedUrl())
        assertEquals(original, rejected.edit(" $original ").updateFeedUrl())
    }

    @Test
    fun testOversizedFirmwareUrlCannotSubmitThePreviousDraftAfterRecreation() {
        val original = "https://example.org/image?signature=abc"
        val valid = UrlDraft().edit(original)
        assertEquals(original, valid.firmwareUri().toString())
        val limit = original.padEnd(MAX_URL_LENGTH, 'x')
        assertEquals(limit, valid.edit(limit).firmwareUri().toString())
        val rejected = valid.edit(limit + "y")
        assertTrue(rejected.overflow)
        assertEquals(original, rejected.text)
        assertNull(rejected.firmwareUri())
        val restored = recreateDraft(rejected)
        assertTrue(restored.overflow)
        assertNull(restored.firmwareUri())
        assertNull(restored.edit("http://example.org/image").firmwareUri())
        assertNull(restored.edit("https://example.org").firmwareUri())
        val retry = "https://example.org/other"
        assertEquals(retry, restored.edit(" $retry ").firmwareUri().toString())
    }

    @Test
    fun testReleaseNotesSurviveCacheWriteFailureAndCancellationPropagates() = runBlocking {
        val root = File.createTempFile("release-notes-", ".test", appContext.cacheDir)
        try {
            // A file in place of the cache directory makes temporary creation fail.
            val cache = File(root, "123.md")
            val text = "Verified notes"
            assertEquals(text, cacheReleaseNotes(cache, text))
            assertEquals(text, loadInstallNotes(cache) { text })
            check(root.delete() && root.mkdir())
            // A directory at the destination fails publication after a successful write.
            check(cache.mkdir())
            val original = File(cache, "owner").apply { writeText("previous") }
            assertEquals(text, cacheReleaseNotes(cache, text))
            assertEquals("previous", original.readText())
            assertEquals(listOf(cache), root.listFiles()?.toList())
            check(original.delete() && cache.delete())
            try {
                loadInstallNotes(cache) { throw CancellationException("cancelled") }
                error("Cancellation was swallowed")
            } catch (e: CancellationException) {
                assertEquals("cancelled", e.message)
            }
            cache.writeText("")
            assertEquals(text, loadInstallNotes(cache) { text })
            assertEquals(text, cache.readText())
            assertEquals(text, loadInstallNotes(cache) { error("Already cached") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun testInstallChoicesSurviveRecreationWithoutOverwritingHiddenPresets() {
        val original = InstallChoices(Config.keepVerity, Config.keepEnc, Config.recovery)
        val edits = InstallChoices(!Config.keepVerity, !Config.keepEnc, !Config.recovery)
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(Bundle().apply { putParcelable("choices", edits) })
            parcel.setDataPosition(0)
            val state = checkNotNull(parcel.readBundle(InstallChoices::class.java.classLoader))
            @Suppress("DEPRECATION")
            val restored = checkNotNull(state.getParcelable<InstallChoices>("choices"))
            assertEquals(edits, restored)
            restored.applyVisible(false, true, false)
            assertEquals(original.keepVerity, Config.keepVerity)
            assertEquals(edits.keepEnc, Config.keepEnc)
            assertEquals(original.recovery, Config.recovery)
            restored.applyVisible(true, true, true)
            InstallChoices().applyVisible(true, true, true)
            assertEquals(edits, InstallChoices(Config.keepVerity, Config.keepEnc, Config.recovery))
        } finally {
            original.applyVisible(true, true, true)
            parcel.recycle()
        }
    }

    @Test
    fun testPickerCannotSubmitANetworkAddressOrAnOversizedSavedRoute() {
        for (value in listOf("file:///sdcard/Download/image", "content://picker/image", "content://provider")) {
            assertTrue(value, Uri.parse(value).isLocalPatchInput())
        }
        fun rejected(value: String) {
            assertFalse(value, Uri.parse(value).isLocalPatchInput())
        }
        rejected("https://example.org/image")
        rejected("http://example.org/image")
        rejected("content:///image")
        rejected("file://host/image")
        rejected("file:relative")
        rejected("image")
        val limit = "content://picker/".padEnd(MAX_URL_LENGTH, 'a')
        assertTrue(Uri.parse(limit).isLocalPatchInput())
        assertFalse(Uri.parse(limit + "b").isLocalPatchInput())
    }

    @Test
    fun testInstallNotesFollowHomeAndRemainAvailableOffline() = runBlocking {
        val cache = File.createTempFile("home-notes", ".md", appContext.cacheDir)
        try {
            val vm = InstallViewModel { cache }
            val verified = UpdateInfo(versionCode = BuildConfig.APP_VERSION_CODE, note = "Current notes",
                signedMetadata = "fixture", expiresAt = Long.MAX_VALUE)
            for (unavailable in listOf(null, verified.copy(versionCode = verified.versionCode + 1),
                verified.copy(signedMetadata = ""), verified.copy(expiresAt = 1))) {
                vm.loadNotes(unavailable)
                assertEquals("", vm.uiState.value.notes)
                assertEquals("", cache.readText())
            }
            vm.loadNotes(verified)
            assertEquals(verified.note, vm.uiState.value.notes)
            val offline = InstallViewModel { cache }
            offline.loadNotes(null)
            assertEquals(verified.note, offline.uiState.value.notes)
            val corrected = verified.copy(note = "Corrected notes", signedMetadata = "new fixture")
            for (invalid in listOf(corrected.copy(versionCode = verified.versionCode + 1),
                corrected.copy(signedMetadata = ""), corrected.copy(expiresAt = 1))) {
                offline.loadNotes(invalid)
                assertEquals(verified.note, offline.uiState.value.notes)
                assertEquals(verified.note, cache.readText())
            }
            offline.loadNotes(corrected)
            assertEquals(corrected.note, offline.uiState.value.notes)
            assertEquals(corrected.note, cache.readText())
            val restored = InstallViewModel { cache }
            restored.loadNotes(null)
            assertEquals(corrected.note, restored.uiState.value.notes)
            // A cold start with an old disk entry must prefer the live response too.
            cache.writeText(verified.note)
            val fresh = InstallViewModel { cache }
            fresh.loadNotes(corrected)
            assertEquals(corrected.note, fresh.uiState.value.notes)
            assertEquals(corrected.note, cache.readText())
        } finally {
            cache.delete()
        }
    }

    @Test
    fun testPickerResultSurvivesRecreationBeforeNavigationCollection() = runBlocking {
        val vm = InstallViewModel()
        val local = Uri.parse("content://fixture/image")
        val remote = Uri.parse("https://example.org/image")
        vm.onPatchFileSelected(local)
        assertEquals(InstallViewModel.Method.PATCH, vm.uiState.value.method)
        assertEquals(Route.Flash(Const.Value.PATCH_FILE, local.toString()),
            withTimeout(2000) { vm.navEvents.first() })
        vm.onDownloadUrlSelected(remote)
        assertEquals(InstallViewModel.Method.DOWNLOAD, vm.uiState.value.method)
        assertEquals(Route.Flash(Const.Value.DOWNLOAD, remote.toString()),
            withTimeout(2000) { vm.navEvents.first() })
    }

    @Test
    fun testModuleLabelSurvivesMissingProviderAndNamesItsSource() = runBlocking {
        val missing = Uri.parse("content://missing.example/test%0A%E2%80%AE.zip")
        assertEquals("test.zip (missing.example)", missing.moduleLabel())
        assertEquals("module.zip (missing.example)", Uri.parse("content://missing.example/").moduleLabel())
        assertEquals("a (2).zip", Uri.parse("file:///Download/a%20(2).zip").moduleLabel())
    }

    @Test
    fun testLogcatFallbackCannotClearTheRuntimeFile() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var failed = true
        val vm = LogViewModel(
            readLogs = {
                if (failed) throw java.io.IOException()
                RuntimeLog("fallback", fromFile = false) to emptyList()
            },
            clearFile = { error("Unexpected file clear") },
            clearHistory = { error("Unexpected history clear") },
        )
        withTimeout(5000) {
            instrumentation.runOnMainSync { vm.startLoading() }
            assertTrue(vm.uiState.first { !it.loading }.failed)
            failed = false
            instrumentation.runOnMainSync { vm.reload() }
            assertEquals("fallback", vm.uiState.first { !it.failed }.magiskLog)
            instrumentation.runOnMainSync { vm.clearMagiskLog() }
            assertEquals("fallback", vm.uiState.value.magiskLog)
        }
    }

    @Test
    fun testClearSupersedesAnOlderLogRefresh() = runBlocking {
        val runner = InstrumentationRegistry.getInstrumentation()
        val history = listOf(SuLog(0, 0, 0, "", "", "", 0, 0, "", "", 0))
        for (file in listOf(true, false)) {
            val reading = CompletableDeferred<Job>()
            val releaseOld = CompletableDeferred<Unit>()
            val refreshing = CompletableDeferred<Unit>()
            val releaseNew = CompletableDeferred<Unit>()
            var reads = 0
            var canClear = false
            val vm = LogViewModel(
                readLogs = {
                    when (++reads) {
                        1 -> RuntimeLog("visible", fromFile = true) to history
                        2 -> {
                            reading.complete(checkNotNull(currentCoroutineContext()[Job]))
                            // Simulate blocking work that finishes even after cancellation.
                            withContext(NonCancellable) { releaseOld.await() }
                            RuntimeLog("stale", fromFile = true) to history
                        }
                        else -> {
                            refreshing.complete(Unit)
                            releaseNew.await()
                            RuntimeLog("fresh", fromFile = true) to if (file) history else emptyList()
                        }
                    }
                },
                clearFile = { done -> done(canClear) },
                clearHistory = { check(canClear) },
            )
            fun clear() {
                if (file) vm.clearMagiskLog() else vm.clearLog()
            }
            try {
                withTimeout(5000) {
                    runner.runOnMainSync { vm.startLoading() }
                    val shown = vm.uiState.first { !it.loading }
                    runner.runOnMainSync { vm.startLoading() }
                    val old = reading.await()
                    runner.runOnMainSync { clear() }
                    assertEquals(shown, vm.uiState.value)
                    assertTrue(old.isActive)
                    runner.runOnMainSync {
                        canClear = true
                        clear()
                    }
                    refreshing.await()
                    val cleared = if (file) shown.copy(magiskLog = "", magiskLogEntries = emptyList())
                        else shown.copy(suLogs = emptyList())
                    assertEquals(cleared, vm.uiState.value)
                    releaseNew.complete(Unit)
                    val latest = vm.uiState.first { it.magiskLog == "fresh" }
                    releaseOld.complete(Unit)
                    old.join()
                    assertTrue(old.isCancelled)
                    assertEquals(latest, vm.uiState.value)
                    assertEquals(listOf("fresh"), latest.magiskLogEntries.map { it.message })
                    assertEquals(cleared.suLogs, latest.suLogs)
                }
            } finally {
                releaseNew.complete(Unit)
                releaseOld.complete(Unit)
            }
        }
    }

    @Test
    fun newRequestsStartAtOnceAndKeepExplicitDurations() {
        for (value in listOf(null, -1, Config.Value.TIMEOUT_LIST.size, Int.MAX_VALUE)) {
            assertEquals(-1L, Config.Value.TIMEOUT_LIST[requestDuration(value)])
        }
        for (saved in Config.Value.TIMEOUT_LIST.indices) assertEquals(saved, requestDuration(saved))
    }

    @Test
    fun testLegacyDarkPreferenceUsesOriginalDefaultPalette() {
        val prefs = appContext.getSharedPreferences("appearance-test", 0)
        prefs.edit().clear().apply()
        try {
            assertEquals(ManagerPalette.NEXT, ManagerPalette.fromPreferences(prefs))
            prefs.edit().putInt(Config.Key.DARK_THEME, 2).apply()
            assertEquals(ManagerPalette.PIPLUP, ManagerPalette.fromPreferences(prefs))
            prefs.edit().putInt(Config.Key.COLOR_MODE, 0).apply()
            assertEquals(ManagerPalette.NEXT, ManagerPalette.fromPreferences(prefs))
            prefs.edit().putInt(Config.Key.THEME_ORDINAL, ManagerPalette.AMOLED.ordinal).apply()
            assertEquals(ManagerPalette.AMOLED, ManagerPalette.fromPreferences(prefs))
        } finally {
            prefs.edit().clear().apply()
        }
    }

    @Test
    fun testAppearanceUsesStoredViewManagerValuesWithoutRewritingThem() {
        val prefs = appContext.getSharedPreferences("appearance-migration", 0)
        val original = listOf(
            ManagerPalette.PIPLUP, ManagerPalette.AMOLED, ManagerPalette.RAYQUAZA,
            ManagerPalette.ZAPDOS, ManagerPalette.CHARMELEON, ManagerPalette.MEW,
            ManagerPalette.SALAMENCE, ManagerPalette.FRAXURE
        )
        try {
            prefs.edit().clear().apply()
            assertEquals(ColorMode.MONET_SYSTEM, readColorMode(prefs))
            original.forEachIndexed { ordinal, palette ->
                prefs.edit().clear().putInt(Config.Key.THEME_ORDINAL, ordinal).apply()
                assertEquals(ColorMode.SYSTEM, readColorMode(prefs))
                for ((night, expected) in listOf(-1 to ColorMode.SYSTEM, 1 to ColorMode.LIGHT, 2 to ColorMode.DARK)) {
                    prefs.edit().putInt(Config.Key.DARK_THEME, night).apply()
                    val saved = prefs.all
                    assertEquals(palette, ManagerPalette.fromPreferences(prefs))
                    assertEquals(expected, readColorMode(prefs))
                    assertEquals(saved, prefs.all)
                }
                prefs.edit().putInt(Config.Key.COLOR_MODE, ColorMode.MONET_LIGHT.value).apply()
                assertEquals(ColorMode.MONET_LIGHT, readColorMode(prefs))
                assertEquals(palette, ManagerPalette.fromPreferences(prefs))
            }
            prefs.edit().putInt(Config.Key.THEME_ORDINAL, Int.MAX_VALUE).apply()
            assertEquals(ManagerPalette.NEXT, ManagerPalette.fromPreferences(prefs))
        } finally {
            prefs.edit().clear().apply()
        }
    }

    @Test
    fun testLegacyLocaleDefersToPlatformAfterImport() {
        val prefs = appContext.getSharedPreferences("locale-migration-test", 0)
        val selections = mutableListOf<Locale>()
        try {
            prefs.edit().putString(Config.Key.LOCALE, "fr").apply()
            migrateLegacyLocale(prefs, null) { selections.add(it) }
            // The platform language can subsequently be reset to the system default.
            migrateLegacyLocale(prefs, null) { selections.add(it) }
            assertEquals(listOf(Locale.FRENCH), selections)

            prefs.edit().putString(Config.Key.LOCALE, "fr").apply()
            migrateLegacyLocale(prefs, Locale.GERMAN) { selections.add(it) }
            migrateLegacyLocale(prefs, null) { selections.add(it) }
            assertEquals(listOf(Locale.FRENCH), selections)
        } finally {
            prefs.edit().clear().apply()
        }
    }
}
