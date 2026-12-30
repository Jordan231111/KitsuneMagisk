package com.topjohnwu.magisk.test

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Bundle
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.StubApk
import com.topjohnwu.magisk.core.App
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.core.model.SystemModeStatus
import com.topjohnwu.magisk.core.model.su.SuPolicy
import com.topjohnwu.magisk.core.su.SuCallbackHandler
import com.topjohnwu.magisk.core.utils.RootUtils
import com.topjohnwu.magisk.view.Notifications
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils.fastCmd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

// Only the disposable alternate manager has a separate payload. Exercise
// authorization directly without modifying visibility settings or UID grants.
@Keep
@RunWith(AndroidJUnit4::class)
class BootstrapAuthorizationTest : BaseTest {
    @Test fun missingPayloadDeniesNewRequest() = checkDenial(false)
    @Test fun malformedPayloadDeniesNewRequest() = checkDenial(true)

    private fun request(): Pair<Int, String> {
        // A new client is essential. An existing shell cannot prove that a
        // second request rechecked the manager identity.
        val child = ProcessBuilder("su", "-c", "id -u").start()
        return try {
            val result = runBlocking {
                withTimeoutOrNull(10000L) { runInterruptible(Dispatchers.IO) { child.waitFor() } }
            }
            checkNotNull(result) { "Timed out waiting for an authorization decision" }
            result to child.inputStream.bufferedReader().use { it.readText().trim() }
        } finally {
            child.destroy()
        }
    }

    private fun checkDenial(malformed: Boolean) {
        check(appContext.packageName == "repackaged.${BuildConfig.APP_PACKAGE_NAME}")
        val muMuBoot = InstrumentationRegistry.getArguments().getString("disposableMuMuBoot")
        if (muMuBoot == null) {
            check(Info.isEmulator)
        } else {
            // MuMu has no QEMU flags. Bind the test to the disposable guest's current boot.
            BaseTest.prerequisite()
            check(Info.isSystemMode && fastCmd("getprop init.svc.nemuinit") == "running")
            check(UUID.fromString(muMuBoot).toString() == fastCmd("cat /proc/sys/kernel/random/boot_id"))
        }
        val payload = StubApk.current(appContext)
        val original = Os.lstat(payload.path)
        check(OsConstants.S_ISREG(original.st_mode) && original.st_uid == Os.getuid())
        val saved = File(payload.parentFile, "authorization-${UUID.randomUUID()}.saved")
        assertEquals(0 to "0", request())
        Os.rename(payload.path, saved.path)
        val denied = try {
            if (malformed) {
                check(payload.createNewFile())
                payload.writeBytes(byteArrayOf(0))
            }
            request()
        } finally {
            Os.rename(saved.path, payload.path)
        }
        val restored = Os.lstat(payload.path)
        assertEquals(original.st_dev, restored.st_dev)
        assertEquals(original.st_ino, restored.st_ino)
        assertEquals(original.st_size, restored.st_size)
        assertEquals("Expected a new SU denial, got $denied", OsConstants.EACCES, denied.first)
        assertEquals("A denied command must not execute", "", denied.second)
        assertEquals(0 to "0", request())
    }
}

@Keep
@RunWith(AndroidJUnit4::class)
class MagiskAppTest : BaseTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun before() = BaseTest.prerequisite()
    }

    @Test
    fun testStartupAcceptsADelayedShellWithoutReplacingTheMainSession() {
        val main = Shell.getShell()
        // A plain app-UID process reproduces a slow handshake without requesting root.
        AppContext.startupShellBuilder().build(
            "/system/bin/sh", "-c", "sleep 3 && exec /system/bin/sh"
        ).use { delayed ->
            assertEquals(android.os.Process.myUid().toString(), fastCmd(delayed, "id -u"))
        }
        assertTrue("The existing session must stay active", Shell.getShell() === main)
    }

    @Test
    fun testPreferenceTransferFinishesBeforeRestart() {
        val prefs = appContext.getSharedPreferences("migration-write-test", Context.MODE_PRIVATE)
        val bundle = Bundle().apply {
            putInt(Config.Key.RELEASE_CHANNEL, Config.Value.BETA_CHANNEL)
            putInt(Config.Key.THEME_ORDINAL, 7)
            putBoolean(Config.Key.SAFETY, false)
            putString(Config.Key.LOCALE, "en")
            putString(Config.Key.SU_AUTO_RESPONSE, "2")
            putBoolean(Config.Key.SU_TAPJACK, false)
        }
        assertTrue(prefs.edit().clear().commit())
        try {
            val failing = object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    return object : SharedPreferences.Editor by prefs.edit() {
                        override fun commit() = false
                        override fun apply() = error("An asynchronous write can outlive the manager")
                    }
                }
            }
            assertFalse(Config.importPreferences(failing, bundle))
            assertTrue(Config.importPreferences(prefs, bundle))
            assertEquals(Config.Value.BETA_CHANNEL, prefs.getInt(Config.Key.RELEASE_CHANNEL, -1))
            assertEquals(7, prefs.getInt(Config.Key.THEME_ORDINAL, -1))
            assertFalse(prefs.getBoolean(Config.Key.SAFETY, true))
            assertEquals("en", prefs.getString(Config.Key.LOCALE, null))
            assertFalse(prefs.contains(Config.Key.SU_AUTO_RESPONSE))
            assertFalse(prefs.contains(Config.Key.SU_TAPJACK))
            bundle.putInt(Config.Key.THEME_ORDINAL, 1)
            assertTrue(Config.importPreferences(prefs, bundle))
            assertEquals(7, prefs.getInt(Config.Key.THEME_ORDINAL, -1))
        } finally {
            assertTrue(prefs.edit().clear().commit())
        }
    }

    @Test
    fun testResolvingRootServiceLeavesApplicationStateUntouched() {
        val active = Info.stub
        val placeholder = MagiskAppTest::class.java
        val data = StubApk.Data().apply {
            classToComponent = HashMap()
            rootService = placeholder
        }
        App(data.getObject())
        assertSame(RootUtils::class.java, data.rootService)
        assertEquals(placeholder.name, data.classToComponent[RootUtils::class.java.name])
        assertSame(active, Info.stub)
    }

    @Test
    fun testBuildIdentity() {
        assertEquals(BuildConfig.BUILD_INFO_JSON, fastCmd("magisk --version-json"))
        assertEquals(BuildConfig.BUILD_INFO_JSON, fastCmd("magisk --daemon-version-json"))
        assertEquals(BuildConfig.MAGISK_COMPAT_VERSION_CODE.toString(), fastCmd("magisk -V"))
    }

    @Test
    fun testSystemModeStatusWithOnlyTheBoundService() {
        val actual = ManagerDiagnostics.systemStateWithShell {
            throw AssertionError("Reading status tried to open a fresh shell")
        }
        assertTrue("Bound service rejected the verified manager", actual != ManagerDiagnostics.UNAUTHORIZED)
        // The update/recovery lane supplies the expected state before confirming the new boot.
        InstrumentationRegistry.getArguments().getString("expectedSystemModeStatus")?.let {
            assertEquals(it, actual)
        }
    }

    @Test
    fun testSystemModeStatusReadsAnUnconfirmedReceipt() {
        val fixture = File(appContext.cacheDir, "system-mode-status-${UUID.randomUUID()}")
        val adb = File(fixture, "adb")
        val state = File(adb, "kitsune/system-mode")
        val init = File(fixture, "init")
        val receipt = File(state, "transaction.env")
        fun status() = SystemModeStatus.read(adb, init, Os.getuid())
        val committed = "SCHEMA_VERSION=1\nSTATE=COMMITTED\nPRIOR_STATE=BOOT_VERIFIED\n"
        try {
            assertTrue(init.mkdirs())
            assertEquals("ABSENT", status())
            File(init, "magisk.rc").writeText("")
            assertEquals(ManagerDiagnostics.MISSING_RECEIPT, status())
            assertTrue(state.mkdirs())
            for (dir in listOf(adb, state.parentFile!!, state)) Os.chmod(dir.path, 448) // 0700
            assertEquals("UNKNOWN", status())
            receipt.writeText(committed)
            Os.chmod(receipt.path, 384) // 0600
            assertEquals("COMMITTED", status())
            receipt.appendText("PRIOR_STATE=UNINSTALLED\n")
            assertEquals("UNKNOWN", status())
            receipt.writeText(committed + "INVALID\n")
            assertEquals("UNKNOWN", status())
            receipt.writeText(committed + "PADDING=" + "x".repeat(65536) + "\n")
            assertEquals("UNKNOWN", status())
            assertTrue(receipt.delete())
            val other = File(fixture, "other").apply { writeText(committed) }
            Os.symlink(other.path, receipt.path)
            assertEquals("UNKNOWN", status())
            assertTrue(receipt.delete())
            assertTrue(state.delete())
            Os.symlink(fixture.path, state.path)
            try {
                assertEquals("UNKNOWN", status())
            } finally {
                state.delete()
            }
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test
    fun testZygisk() {
        assertTrue("Zygisk should be enabled", Info.isZygiskEnabled)
    }

    @Test
    fun testRootIsAvailableOnTheApplicationPath() {
        val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
        try {
            val result = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals("The application PATH must expose MagiskSU", 0, process.waitFor())
            assertTrue("The verified manager must retain root: $result", result.contains("uid=0"))
        } finally {
            process.destroy()
        }
    }

    @Test
    fun testSuNotifications() {
        // Exercise both notifications on every API, including pre-O builders.
        val normal = SuCallbackHandler.message(AppContext, true, "Kitsune test", false)
        val denied = SuCallbackHandler.message(AppContext, false, "Kitsune test", false)
        val warning = SuCallbackHandler.message(AppContext, false, "Kitsune test", true)
        assertTrue(normal.contains("Kitsune test"))
        assertTrue(warning.startsWith("$denied\n") && warning.length > denied.length + 1)
        Notifications.suNotification(true, normal)
        Notifications.suNotification(false, warning)
    }

    @Test
    fun testSuRequest() {
        // Bypass the need to actually show a dialog
        Config.suAutoResponse = Config.Value.SU_AUTO_ALLOW
        Config.prefs.edit().commit()

        // Inject an undetermined + mute logging policy for ADB shell
        val policy = SuPolicy(
            uid = 2000,
            logging = false,
            notification = false,
            until = 0L
        )
        runBlocking {
            ServiceLocator.policyDB.replace(policy)
        }

        val filter = IntentFilter(Intent.ACTION_VIEW)
        filter.addCategory(Intent.CATEGORY_DEFAULT)
        val monitor = instrumentation.addMonitor(filter, null, false)

        // Try to call su from ADB shell
        val caller = AutoCloseInputStream(uiAutomation.executeShellCommand("id -u"))
            .reader().use { it.readText().trim() }
        assertTrue("Unexpected UiAutomation UID: $caller", caller == "0" || caller == "2000")
        val su = fastCmd("magisk --path") + "/su"
        val cmd = if (caller == "0") {
            // Some vendor images, like API 23, execute automation commands as
            // root. Drop to shell first so the inner request exercises policy.
            "$su -s $su 2000 -c id"
        } else {
            "$su -c id"
        }
        try {
            AutoCloseInputStream(uiAutomation.executeShellCommand(cmd)).reader().use {
                // Include the bounded cold-framework launch attempts in this wait.
                // Stay below the daemon's seventy-second response deadline.
                val suRequest = monitor.waitForActivityWithTimeout(TimeUnit.SECONDS.toMillis(60))
                assertNotNull("SuRequestActivity is not launched", suRequest)
                assertTrue(
                    "Cannot grant root permission from shell",
                    it.readText().contains("uid=0")
                )
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }

        // Check that the database is updated
        runBlocking {
            // A completed request must have a durable daemon-owned policy.
            var observed = ServiceLocator.policyDB.fetch(2000)
            withTimeoutOrNull(TimeUnit.SECONDS.toMillis(10)) {
                while (observed?.policy != SuPolicy.ALLOW) {
                    delay(50)
                    observed = ServiceLocator.policyDB.fetch(2000)
                }
            }
            val policy = observed
                ?: throw AssertionError("PolicyDB is invalid")
            assertEquals("Policy for shell is incorrect", SuPolicy.ALLOW, policy.policy)
        }
    }
}
