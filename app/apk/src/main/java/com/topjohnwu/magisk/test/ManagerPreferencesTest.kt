package com.topjohnwu.magisk.test

import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.utils.migrateLegacyLocale
import com.topjohnwu.magisk.ui.ManagerPalette
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@Keep
@RunWith(AndroidJUnit4::class)
class ManagerPreferencesTest {
    private val appContext get() = InstrumentationRegistry.getInstrumentation().targetContext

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
