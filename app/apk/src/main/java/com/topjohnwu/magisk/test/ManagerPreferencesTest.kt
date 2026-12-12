package com.topjohnwu.magisk.test

import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.model.HideFailure
import com.topjohnwu.magisk.core.model.HideStatus
import com.topjohnwu.magisk.core.utils.migrateLegacyLocale
import com.topjohnwu.magisk.ui.ManagerPalette
import com.topjohnwu.magisk.ui.settings.SettingsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@Keep
@RunWith(AndroidJUnit4::class)
class ManagerPreferencesTest {
    private val appContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val initial = HideStatus(
        ready = true, enabled = false, mode = "hide", configuredMode = "hide",
        rebootRequired = false, engine = "logcat", configuredProvider = "core"
    )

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
