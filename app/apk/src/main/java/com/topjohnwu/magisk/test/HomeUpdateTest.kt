package com.topjohnwu.magisk.test

import android.content.Intent
import android.graphics.Point
import android.os.SystemClock
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.annotation.Keep
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.Until
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.RuntimeIdentity
import com.topjohnwu.magisk.core.cmp
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.ui.MainActivity
import com.topjohnwu.magisk.ui.home.SafeModeSelection
import com.topjohnwu.magisk.ui.home.SetupWarning
import com.topjohnwu.magisk.ui.home.matchesOffer
import com.topjohnwu.magisk.ui.home.stackCoreAction
import com.topjohnwu.magisk.ui.runtimeWarning
import com.topjohnwu.magisk.update.UpdateClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.topjohnwu.magisk.core.R as CoreR

@Keep
@RunWith(AndroidJUnit4::class)
class HomeUpdateTest : BaseTest {
    private fun SemanticsNode.scrollToAppCard(): Boolean {
        val index = config.getOrNull(SemanticsProperties.IndexForKey)?.invoke("app") ?: -1
        if (index >= 0) return config.getOrNull(SemanticsActions.ScrollToIndex)?.action?.invoke(index) == true
        return children.any { it.scrollToAppCard() }
    }

    @Test fun setupWaitsForRestoredDialogsAndOnlyRemembersTheSameWarning() {
        val warning = SetupWarning(1, "running")
        assertFalse(warning.shouldShow(null, busy = true))
        assertTrue(warning.shouldShow(null, busy = false))
        val dismissed = warning.dismissalId
        assertFalse(SetupWarning(1, "running").shouldShow(dismissed, busy = false))
        assertTrue(SetupWarning(2, "running").shouldShow(dismissed, busy = false))
        assertTrue(SetupWarning(1, "new").shouldShow(dismissed, busy = false))
        assertTrue(SetupWarning(1, null).shouldShow(null, busy = false))
        assertFalse(SetupWarning(0, "running").shouldShow(null, busy = false))
    }

    @Test fun latePermissionCannotSubstituteAnotherManagerOffer() {
        val approved = UpdateInfo(versionCode = 31030, link = "https://example.org/app.apk",
            signedMetadata = "old fixture", channel = "beta", expiresAt = 101, note = "Release notes")
        val pending = approved.copy(note = "")
        for (selection in listOf(approved, pending)) {
            assertTrue(selection.matchesOffer(approved.copy(), now = 100))
            assertTrue(!selection.matchesOffer(approved, now = 101))
            assertTrue(!selection.matchesOffer(null, now = 100))
            for (newer in listOf(approved.copy(signedMetadata = "new fixture"),
                approved.copy(channel = "stable"), approved.copy(versionCode = 31031),
                approved.copy(link = "https://example.org/other.apk"))) {
                assertTrue(!selection.matchesOffer(newer, now = 100))
            }
        }
        val missing = approved.copy(signedMetadata = "")
        assertTrue(!missing.matchesOffer(missing, now = 100))
    }

    @Test fun homeReservesRoomForTheTitleAndAction() {
        // 320 dp viewport, 16 dp outer gutters and 18 dp card padding on each side.
        assertTrue(stackCoreAction(252f, 2f))
        assertTrue(stackCoreAction(252f, 1f))
        assertTrue(stackCoreAction(324f, 1.3f))
        assertTrue(!stackCoreAction(324f, 1f))
        assertTrue(!stackCoreAction(640f, 2f))
    }

    @Test fun homeRefreshKeepsRotationAndTabReturnSeparateFromChannelChanges() {
        val actions = mutableListOf<String>()
        val refresh = com.topjohnwu.magisk.ui.home.HomeRefresh(
            start = { actions.add("start") }, replace = { actions.add("replace") }
        )
        refresh.visible(1)
        refresh.visible(1)
        refresh.hidden(recreating = true)
        refresh.visible(1)
        assertEquals(listOf("replace"), actions)
        refresh.hidden(recreating = false)
        refresh.visible(1)
        assertEquals(listOf("replace", "start"), actions)
        // A changed selection must replace the slow old check even after rotation.
        refresh.hidden(recreating = true)
        refresh.visible(2)
        refresh.visible(3)
        assertEquals(listOf("replace", "start", "replace", "replace"), actions)
    }

    @Test fun safeModeRequiresConfirmedStateAndRecoversAfterWriteFailure() = runBlocking {
        var writes = 0
        var failures = 0
        var enabled = false
        val pending = CompletableDeferred<Unit>()
        val selection = SafeModeSelection(this, read = { enabled }, write = {
            writes++
            if (writes == 1) {
                pending.await()
                throw IOException("write rejected")
            }
            enabled = it
        }, onFailure = { failures++ })
        selection.toggle()
        selection.refresh()
        yield()
        assertEquals(SafeModeSelection.State.OFF, selection.state.value)
        selection.toggle()
        selection.toggle()
        selection.refresh()
        yield()
        assertEquals(1, writes)
        assertEquals(SafeModeSelection.State.SAVING, selection.state.value)
        pending.complete(Unit)
        yield()
        assertEquals(SafeModeSelection.State.UNKNOWN, selection.state.value)
        assertEquals(1, failures)
        selection.refresh()
        yield()
        selection.toggle()
        yield()
        assertEquals(SafeModeSelection.State.ON, selection.state.value)
        assertEquals(2, writes)
        enabled = false
        selection.refresh()
        yield()
        assertEquals(SafeModeSelection.State.OFF, selection.state.value)
    }

    @Test fun unsupportedRuntimeExplainsTheActualMismatch() {
        val code = Const.Version.MIN_VERCODE
        val identity = RuntimeIdentity.parse(BuildConfig.BUILD_INFO_JSON)!!
        assertNull(appContext.runtimeWarning(Info.Env()))
        assertNull(appContext.runtimeWarning(Info.Env(code = code)))
        assertNull(appContext.runtimeWarning(Info.Env(code = code, identity = identity.copy(buildId = "other"))))
        val old = appContext.runtimeWarning(Info.Env(code = code - 1))
        assertEquals(appContext.getString(CoreR.string.unsupport_magisk_msg, Const.Version.MIN_VERSION), old?.second)
        val other = identity.copy(applicationId = "org.example.manager")
        assertEquals(appContext.getString(CoreR.string.unsupport_package_msg),
            appContext.runtimeWarning(Info.Env(code = code, identity = other))?.second)
        val newer = identity.copy(protocolVersion = BuildConfig.PROTOCOL_VERSION + 1)
        assertEquals(appContext.getString(CoreR.string.unsupport_protocol_msg),
            appContext.runtimeWarning(Info.Env(code = code, identity = newer))?.second)
    }

    private fun tabCenter(pkg: String, label: String): Point {
        val deadline = SystemClock.uptimeMillis() + 10000
        val selector = By.text(label).pkg(pkg)
        while (true) {
            val remaining = deadline - SystemClock.uptimeMillis()
            check(remaining > 0) { "No stable tab for $label" }
            val tab = checkNotNull(device.wait(Until.findObject(selector), remaining)) { "Missing tab $label" }
            try {
                return tab.visibleCenter
            } catch (stale: StaleObjectException) {
                // Compose can replace the tab on return to Home. Only retry
                // the lookup, never a tap that could already have been sent.
                if (SystemClock.uptimeMillis() >= deadline) throw stale
                uiAutomation.refreshWindow()
            }
        }
    }

    private fun pressBackAfterTransition() {
        // A newly displayed activity can still be behind a pending app switch
        // on Android 9. The input dispatcher drops Back during that interval.
        device.waitForIdle(1500)
        // pressBack also requires a window-content event within one second.
        // Check key delivery here and the actual destination at each call site.
        assertTrue("Android rejected the Back event", device.pressKeyCode(KeyEvent.KEYCODE_BACK))
    }

    private fun awaitSelectedTab(label: String): Boolean {
        // During a pager animation Android 12L can still return the previously
        // selected tab from its accessibility cache. Require the new selection
        // to persist across fresh snapshots before sending the next input.
        val selected = By.selected(true).hasDescendant(By.text(label))
        val deadline = SystemClock.uptimeMillis() + 10000
        var selectedSince: Long? = null
        do {
            uiAutomation.refreshWindow()
            if (device.hasObject(selected)) {
                val now = SystemClock.uptimeMillis()
                val start = selectedSince ?: now
                if (now - start >= 250) return true
                selectedSince = start
            } else {
                selectedSince = null
            }
            SystemClock.sleep(75)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }

    @Test fun installDialogSurvivesRecreationButDismissalDoesNotReplayIt() {
        val pkg = appContext.packageName
        val component = MainActivity::class.java.cmp(pkg).flattenToString()
        val close = By.pkg(pkg).desc(appContext.getString(android.R.string.cancel))
        val home = By.selected(true).hasDescendant(By.text(appContext.getString(CoreR.string.section_home)))
        fun recreate() {
            var previous: MainActivity? = null
            instrumentation.runOnMainSync {
                previous = AppContext.foregroundActivity as? MainActivity
                previous?.recreate()
            }
            checkNotNull(previous)
            val deadline = SystemClock.uptimeMillis() + 15000
            do {
                var replaced = false
                instrumentation.runOnMainSync {
                    val current = AppContext.foregroundActivity
                    replaced = current is MainActivity && current !== previous
                }
                if (replaced) return
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < deadline)
            error("Home did not resume after recreation")
        }
        try {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            val result = AutoCloseInputStream(uiAutomation.executeShellCommand(
                "am start -W -f $flags -n $component -a ${Intent.ACTION_MAIN} " +
                    "-c ${Intent.CATEGORY_LAUNCHER} --es ${Const.Key.OPEN_SECTION} ${Const.Nav.INSTALL}"
            )).reader().use { it.readText() }
            assertTrue(result, device.wait(Until.hasObject(close), 30000))
            recreate()
            assertTrue("Lost Install dialog", device.wait(Until.hasObject(close), 10000))
            pressBackAfterTransition()
            assertTrue(device.wait(Until.gone(close), 10000))
            assertTrue(device.wait(Until.hasObject(home), 10000))
            recreate()
            assertTrue("Dismissed dialog reopened", device.wait(Until.hasObject(home), 10000))
            assertNull(device.findObject(close))
        } finally {
            device.pressHome()
        }
    }

    @Test fun backReturnsToHomeBeforeLeavingTheManager() {
        val pkg = appContext.packageName
        val component = MainActivity::class.java.cmp(pkg).flattenToString()
        val home = appContext.getString(CoreR.string.section_home)
        val settings = appContext.getString(CoreR.string.settings_customization)
        try {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            val result = AutoCloseInputStream(uiAutomation.executeShellCommand(
                "am start -W -f $flags -n $component -a ${Intent.ACTION_APPLICATION_PREFERENCES}"
            )).reader().use { it.readText() }
            assertTrue("Could not open Settings: $result", uiAutomation.awaitActiveText(pkg, settings, 30000))
            pressBackAfterTransition()
            assertTrue("Back from Settings did not select Home", awaitSelectedTab(home))
            val logs = appContext.getString(CoreR.string.logs)
            val point = tabCenter(pkg, logs)
            assertTrue("Logs tab tap was rejected", device.click(point.x, point.y))
            assertTrue("Logs did not open", awaitSelectedTab(logs))
            pressBackAfterTransition()
            assertTrue("Back from Logs did not select Home", awaitSelectedTab(home))
            pressBackAfterTransition()
            assertTrue("Back from Home did not leave the manager", device.wait(Until.gone(By.pkg(pkg)), 10000))
        } finally {
            device.pressHome()
        }
    }

    @Test fun failedCheckExplainsRecoveryAndOffersRefresh() {
        val prefs = Config.prefs
        val channel = prefs.all[Config.Key.RELEASE_CHANNEL] as Int?
        val url = prefs.getString(Config.Key.CUSTOM_CHANNEL, null)
        val component = MainActivity::class.java.cmp(appContext.packageName).flattenToString()
        try {
            Config.updateChannel = Config.Value.CUSTOM_CHANNEL
            Config.customChannelUrl = "invalid:stable.json"
            Info.resetUpdate()
            // Discard a warm Home view model and any lookup already running under the previous channel.
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            val result = AutoCloseInputStream(uiAutomation.executeShellCommand(
                "am start -f $flags -n $component -a ${Intent.ACTION_MAIN} -c ${Intent.CATEGORY_LAUNCHER} " +
                    "--es ${Const.Key.OPEN_SECTION} ${Const.Nav.HOME}"
            )).reader().use { it.readText() }
            val home = By.selected(true).hasDescendant(By.text(appContext.getString(CoreR.string.section_home)))
            assertTrue("Could not open Home: $result", device.wait(Until.hasObject(home), 30000))
            val refresh = appContext.getString(CoreR.string.manager_refresh)
            val unavailable = appContext.getString(CoreR.string.update_unavailable)
            var anchored = false
            instrumentation.runOnMainSync {
                val content = AppContext.foregroundActivity?.findViewById<ViewGroup>(android.R.id.content)
                    ?: return@runOnMainSync
                anchored = content.descendants.filterIsInstance<RootForTest>().any {
                    it.semanticsOwner.rootSemanticsNode.scrollToAppCard()
                }
            }
            assertTrue("Home has no App list item", anchored)
            assertHomeLabel(device, uiAutomation, appContext.packageName, unavailable)
            // Selecting a new source triggers its own lookup. Require a second
            // independent failure after Refresh, so the first cannot satisfy it.
            val retryUrl = "https://home-update.invalid/unknown.json"
            val retryError = assertThrows(IOException::class.java) { UpdateClient.channelForUrl(retryUrl) }
            val changed = CountDownLatch(1)
            val failed = CountDownLatch(1)
            val observer = object : Timber.Tree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    if (t is IOException && t.message == retryError.message) {
                        if (changed.count > 0) changed.countDown() else failed.countDown()
                    }
                }
            }
            Timber.plant(observer)
            try {
                Config.customChannelUrl = retryUrl
                assertTrue("Home ignored the channel change", changed.await(10, TimeUnit.SECONDS))
                assertHomeLabel(device, uiAutomation, appContext.packageName, unavailable)
                assertEquals("Home retried the rejection before Refresh", 1L, failed.count)
                assertHomeLabel(device, uiAutomation, appContext.packageName, refresh, click = true)
                assertTrue("Refresh did not recheck the selected URL", failed.await(10, TimeUnit.SECONDS))
            } finally {
                Timber.uproot(observer)
            }
            assertHomeLabel(device, uiAutomation, appContext.packageName, unavailable)
        } finally {
            val edit = prefs.edit()
            if (channel == null) edit.remove(Config.Key.RELEASE_CHANNEL)
            else edit.putInt(Config.Key.RELEASE_CHANNEL, channel)
            edit.putString(Config.Key.CUSTOM_CHANNEL, url).commit()
            Info.resetUpdate()
            device.pressBack()
            device.pressHome()
        }
    }
}
