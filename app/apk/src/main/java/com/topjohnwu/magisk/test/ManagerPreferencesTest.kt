package com.topjohnwu.magisk.test

import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.cmp
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.model.HideFailure
import com.topjohnwu.magisk.core.model.HideStatus
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.core.utils.migrateLegacyLocale
import com.topjohnwu.magisk.ui.MainActivity
import com.topjohnwu.magisk.ui.ManagerPalette
import com.topjohnwu.magisk.ui.install.InstallViewModel
import com.topjohnwu.magisk.ui.navigation.Navigator
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.ui.settings.SettingsViewModel
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import com.topjohnwu.magisk.core.R as CoreR

@Keep
@RunWith(AndroidJUnit4::class)
class ManagerPreferencesTest {
    private val appContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val initial = HideStatus(
        ready = true, enabled = false, mode = "hide", configuredMode = "hide",
        rebootRequired = false, engine = "logcat", configuredProvider = "core"
    )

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
        try {
            val settings = By.selected(true).hasDescendant(By.text(appContext.getString(CoreR.string.settings)))
            assertTrue("Settings did not open: $result", device.wait(Until.hasObject(settings), 10000))
            assertSettingsRow(device, automation, pkg,
                appContext.getString(CoreR.string.settings_download_path_title),
                MediaStoreUtils.fullPath(Config.downloadDir),
                appContext.getString(CoreR.string.settings_customization))
        } finally {
            device.pressHome()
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
    fun testNavigationKeepsOneRootAndOneTopEntry() {
        val navigator = Navigator(Route.Main)
        val route = Route.Flash(Const.Value.PATCH_FILE, "content://fixture/image")
        repeat(2) { navigator.push(route) }
        assertEquals(2, navigator.backStack.size)
        assertTrue(navigator.pop())
        assertTrue(!navigator.pop())
        assertEquals(Route.Main, navigator.current())
        assertEquals(Route.Main, Navigator.Saver.restore(emptyList<Route>())?.current())
    }

    @Test
    fun testPickerResultSurvivesRecreationBeforeNavigationCollection() = runBlocking {
        val vm = InstallViewModel(ServiceLocator.networkService)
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
