package com.topjohnwu.magisk.test

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.UserManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.RuntimeIdentity
import com.topjohnwu.magisk.core.ktx.browserLink
import com.topjohnwu.magisk.core.ktx.toastContext
import com.topjohnwu.magisk.core.su.canAnswerRequest
import com.topjohnwu.magisk.core.utils.LocaleSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@Keep
@RunWith(AndroidJUnit4::class)
class BuildInfoTest : BaseTest {
    @Test
    fun launcherUsesTheOriginalKitsuneLabel() {
        val pm = appContext.packageManager
        val launch = checkNotNull(pm.getLaunchIntentForPackage(appContext.packageName))
        assertTrue(launch.hasCategory(Intent.CATEGORY_LAUNCHER))
        val activity = pm.getActivityInfo(checkNotNull(launch.component), 0)
        assertEquals("Kitsune Mask", activity.loadLabel(pm).toString())
        assertEquals("Kitsune Mask", appContext.applicationInfo.loadLabel(pm).toString())
        assertEquals("KitsuneMagisk Next", appContext.getString(R.string.magisk))
    }

    @Test
    @Suppress("DEPRECATION")
    fun onlyExpiredToastWindowsAreRetiredOnAndroid71() {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.N_MR1) {
            assertSame(appContext, appContext.toastContext())
            return
        }
        runBlocking(Dispatchers.Main) {
            var attempts = 0
            val failure = WindowManager.BadTokenException("Retired window")
            val windows = object : WindowManager by appContext.getSystemService(WindowManager::class.java)!! {
                override fun addView(view: View, params: ViewGroup.LayoutParams) {
                    when (++attempts) {
                        1, 2 -> throw failure
                        3 -> throw SecurityException("Restricted window")
                    }
                }
            }
            val caller = object : ContextWrapper(appContext) {
                override fun getApplicationContext(): Context = this
                override fun getSystemService(name: String): Any? =
                    if (name == WINDOW_SERVICE) windows else super.getSystemService(name)
            }
            // Follow Toast.TN through the real inflated view, without adding a system window.
            val context = caller.toastContext()
            val toast = Toast.makeText(context, R.string.settings, Toast.LENGTH_SHORT)
            val view = checkNotNull(toast.view)
            assertSame(context.applicationContext, view.context.applicationContext)
            val manager = view.context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.TYPE_TOAST)
            manager.addView(view, params)
            assertEquals(1, attempts)
            params.type = WindowManager.LayoutParams.TYPE_APPLICATION
            assertSame(failure, assertThrows(WindowManager.BadTokenException::class.java) {
                manager.addView(view, params)
            })
            params.type = WindowManager.LayoutParams.TYPE_TOAST
            assertThrows(SecurityException::class.java) { manager.addView(view, params) }
            manager.addView(view, params)
            assertEquals(4, attempts)
        }
    }

    @Test
    fun homeLinksCannotResolveToThePrivateRequestActivity() {
        val link = checkNotNull(browserLink("https://github.com/Jordan231111/KitsuneMagisk"))
        assertTrue(link.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(Intent.ACTION_VIEW, link.action)
        val local = Intent(link).setPackage(appContext.packageName)
        assertTrue(appContext.packageManager.queryIntentActivities(local, 0).isEmpty())
        assertNull(browserLink("intent://not-a-web-link"))
        assertNull(browserLink("file:///not-a-web-link"))
        assertNull(browserLink("https:///missing-host"))
    }

    @Test
    fun packagedLabelsUseTheRequestedLocaleAndNameTheApp() {
        fun localized(tag: String) = appContext.createConfigurationContext(
            Configuration(appContext.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(tag))
            }
        )
        val english = localized("en").getString(R.string.system_mode_unverified_files)
        val name = "org.example.test"
        val choices = LocaleSetting.available
        val labels = choices.names
        assertEquals(choices.tags.size, labels.size)
        assertEquals("", choices.tags.first())
        assertEquals(appContext.getString(R.string.system_default), labels.first())
        assertTrue("Serbian scripts resolved to the same translation",
            localized("sr").getString(R.string.settings) != localized("sr-Latn").getString(R.string.settings))
        fun checkLabels(tag: String) {
            val index = choices.tags.indexOf(tag)
            assertTrue("Missing language option for $tag", index > 0 && labels[index].isNotBlank())
            val context = localized(tag)
            val warning = context.getString(R.string.system_mode_unverified_files)
            assertTrue("Missing recovery message for $tag", warning.isNotBlank() && warning != english)
            assertTrue("Unnamed access switch for $tag", name in context.getString(R.string.su_access_named, name))
            assertTrue("Unnamed denial for $tag", name in context.getString(R.string.su_snack_deny, name))
        }
        // Avoid the optimized vararg array that failed before the first check on API 23.
        checkLabels("ar")
        checkLabels("de")
        checkLabels("hi")
        checkLabels("ml")
        checkLabels("pt-PT")
        checkLabels("sr")
        checkLabels("sr-Latn")
        checkLabels("sw")
        checkLabels("ta")
        checkLabels("ur")
        checkLabels("zh-TW")
    }

    @Test
    fun testPackagedIdentity() {
        val json = appContext.assets.open("build-info.json").bufferedReader().use { it.readText() }
        assertEquals(BuildConfig.BUILD_INFO_JSON, json.trim())
        val identity = RuntimeIdentity.parse(json)
        assertNotNull(identity)
        assertTrue(identity!!.matchesApp)
        assertEquals(BuildConfig.APP_VERSION_CODE, identity.appVersionCode)
        assertEquals("0.1.1", identity.productVersion)
        assertEquals(BuildConfig.MAGISK_COMPAT_VERSION_CODE, identity.compatVersionCode)
        assertEquals(31034, BuildConfig.APP_VERSION_CODE)
        assertEquals(31100, BuildConfig.MAGISK_COMPAT_VERSION_CODE)
        assertEquals("31.1", JSONObject(json).getString("upstream_version"))
        assertEquals("0972f67d97f9b6302b67c5171283330c74114b4a", JSONObject(json).getString("upstream_commit"))
    }

    @Test
    fun testSystemUserModeMatchesPlatform() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertEquals(UserManager.isHeadlessSystemUserMode(), Info.isHeadlessSystemUser)
        } else {
            // Exercise the property fallback on pre-31 guests too.
            assertEquals(android.os.Process.myUid() / 100000, com.topjohnwu.magisk.core.Const.USER_ID)
            assertEquals(com.topjohnwu.magisk.core.ktx.getProperty(
                "ro.fw.mu.headless_system_user", "false") in setOf("1", "true"), Info.isHeadlessSystemUser)
        }
    }

    @Test
    fun testConsentStaysInTheInteractiveUser() {
        val user = android.os.Process.myUid() / 100000
        if (Info.isHeadlessSystemUser) {
            assertFalse(canAnswerRequest(0))
            assertFalse(canAnswerRequest(user + 1))
            if (user > 0) assertTrue(canAnswerRequest(user))
        } else {
            assertTrue(canAnswerRequest(user))
        }
    }

    @Test
    fun testProtocolAndBuildMatching() {
        val json = JSONObject(BuildConfig.BUILD_INFO_JSON)
        json.put("build_id", "0".repeat(64))
        assertTrue(RuntimeIdentity.parse(json.toString())!!.isCompatible)
        assertFalse(RuntimeIdentity.parse(json.toString())!!.matchesApp)
        json.put("protocol_version", BuildConfig.PROTOCOL_VERSION + 1)
        assertFalse(RuntimeIdentity.parse(json.toString())!!.isCompatible)
        assertNull(RuntimeIdentity.parse("legacy version output"))
        json.put("build_id", "invalid")
        assertNull(RuntimeIdentity.parse(json.toString()))
    }
}
