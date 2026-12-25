package com.topjohnwu.magisk.test

import android.util.AtomicFile
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.appendLineOnMain
import com.topjohnwu.magisk.terminal.appendOnMain
import com.topjohnwu.magisk.terminal.runSuCommand
import com.topjohnwu.magisk.terminal.terminalCommand
import com.topjohnwu.magisk.ui.flash.CompletedFile
import com.topjohnwu.magisk.ui.flash.FileCompletionStore
import com.topjohnwu.magisk.ui.flash.FlashViewModel
import com.topjohnwu.magisk.ui.flash.FlashViewModel.State
import com.topjohnwu.magisk.ui.flash.runTerminalOperation
import com.topjohnwu.magisk.ui.module.ActionViewModel
import com.topjohnwu.magisk.ui.module.moduleActionCommand
import com.topjohnwu.magisk.ui.terminal.TerminalScroll
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import com.topjohnwu.magisk.core.R as CoreR

@Keep
@RunWith(AndroidJUnit4::class)
class TerminalTest : BaseTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun before() = BaseTest.prerequisite()
    }

    @Test
    fun readOnlyInputIsNotFlashingAndCannotMaskAResult() {
        assertEquals(CoreR.string.loading, State.FLASHING.statusLabel(reading = true))
        assertEquals(CoreR.string.flashing, State.FLASHING.statusLabel(reading = false))
        for (result in listOf(State.CANCELLED, State.FAILED, State.SUCCESS)) {
            assertEquals(result.resultLabel, result.statusLabel(reading = true))
            assertEquals(result.resultLabel, result.statusLabel(reading = false))
        }
    }

    @Test
    fun testCommandStatusAndTty() {
        val terminal = TerminalEmulator(80, 24, 8, 16, null)
        assertTrue("Command must have a terminal", runSuCommand(terminal, "test -t 1"))
        assertTrue("Module actions need standalone ash", runSuCommand(terminal,
            "test \"\$ASH_STANDALONE\" = 1 && PATH=/missing sh -c 'test -t 1'"))
        assertFalse("Nonzero command status must fail", runSuCommand(terminal, "exit 37"))
        assertFalse("A signal must fail", runSuCommand(terminal, "sh -c 'kill -TERM \$\$'"))
    }
}

@Keep
@RunWith(AndroidJUnit4::class)
class TerminalCommandTest : BaseTest {
    @Test
    fun fileCompletionsSurviveOnlyForTheirOwnOperation() {
        val dir = File.createTempFile("completion", ".test", appContext.cacheDir)
        check(dir.delete() && dir.mkdir())
        try {
            val file = File(dir, "file-result")
            fun store() = FileCompletionStore(AtomicFile(file))
            val completed = CompletedFile(State.SUCCESS, "magisk_patched-31026_aB123 (2).tar")
            assertNull(store().read("first"))
            store().save("first", completed)
            assertEquals(completed, store().read("first"))
            assertNull(store().read("another"))
            store().save("other", CompletedFile(State.CANCELLED, "magisk_patched.img"))
            assertNull(store().read("first"))
            assertEquals(CompletedFile(State.CANCELLED, null), store().read("other"))
            for (unsafe in listOf("/user/directory/magisk_patched.img", "https://example.org/file",
                "unrelated.img", "magisk_patched.img\n")) {
                store().save("last", CompletedFile(State.SUCCESS, unsafe))
                assertEquals(CompletedFile(State.SUCCESS, null), store().read("last"))
                assertFalse(file.readBytes().decodeToString().contains(unsafe))
            }
            file.writeBytes(file.readBytes().dropLast(1).toByteArray())
            assertNull(store().read("last"))
            store().save("last", CompletedFile(State.FAILED, null))
            file.appendText("unexpected")
            assertNull(store().read("last"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun completedFileResultsSurviveRestorationWithoutReplayingAnOperation() {
        for (action in listOf(Const.Value.PATCH_FILE, Const.Value.DOWNLOAD, Const.Value.FLASH_ZIP)) {
            for (saved in listOf(null, State.FLASHING, State.SUCCESS, State.CANCELLED, State.FAILED)) {
                val vm = FlashViewModel()
                vm.flashAction = action
                val expected = if (action == Const.Value.FLASH_ZIP || saved == null || saved == State.FLASHING)
                    State.FAILED else saved
                instrumentation.runOnMainSync {
                    vm.onEmulatorCreated(TerminalEmulator(80, 24, 8, 16, null))
                    vm.recoverAfterProcessDeath(saved)
                    vm.recoverAfterProcessDeath(State.SUCCESS)
                    vm.startFlashing()
                }
                assertEquals(expected, vm.flashState.value)
                assertFalse(vm.canCancelInput.value)
                assertFalse(vm.showReboot.value)
            }
        }
    }

    @Test
    fun silentActionsReportTheirResultAndCannotReplay() = runBlocking {
        val launches = AtomicInteger()
        for (success in listOf(false, true)) {
            val vm = ActionViewModel { _, _ ->
                launches.incrementAndGet()
                success
            }
            vm.actionId = "action.test"
            instrumentation.runOnMainSync {
                vm.onEmulatorCreated(TerminalEmulator(80, 24, 8, 16, null))
                vm.startRunAction()
                vm.startRunAction()
            }
            val state = withTimeout(5000) {
                vm.actionState.first { it != ActionViewModel.State.RUNNING }
            }
            assertEquals(if (success) ActionViewModel.State.SUCCESS else ActionViewModel.State.FAILED, state)
            assertEquals(if (success) CoreR.string.done else CoreR.string.failure, state.resultLabel)
            instrumentation.runOnMainSync { vm.startRunAction() }
        }
        val restored = ActionViewModel { _, _ ->
            launches.incrementAndGet()
            true
        }
        restored.actionId = "action.test"
        instrumentation.runOnMainSync {
            restored.onEmulatorCreated(TerminalEmulator(80, 24, 8, 16, null))
            restored.recoverAfterProcessDeath()
            restored.startRunAction()
        }
        assertEquals(ActionViewModel.State.FAILED, restored.actionState.value)
        assertEquals(2, launches.get())
    }

    @Test
    fun terminalSetupFailureIsReportedAndCancellationPropagates() = runBlocking {
        assertFalse(runTerminalOperation { throw IllegalStateException("Shell unavailable") })
        try {
            runTerminalOperation { throw CancellationException("Cancelled") }
            fail("Cancellation must reach the caller")
        } catch (_: CancellationException) {
            // The screen was closed while preparing the operation.
        }
    }

    @Test
    fun testActionAcceptsOnlyOneModuleDirectory() {
        val work = File.createTempFile("module-action", ".dir", appContext.cacheDir)
        check(work.delete() && work.mkdir())
        try {
            val module = File(work, "modules/action.test")
            check(module.mkdirs())
            File(module, "action.sh").writeText("exit 37")
            File(work, "action.sh").writeText("echo wrong > wrong-directory")
            fun execute(id: String): Int {
                // Redirect only the module root. Neither fixture runs with elevated access.
                val command = checkNotNull(moduleActionCommand(id)).replace("/data/adb/modules/", "./modules/")
                val process = ProcessBuilder("/system/bin/sh", "-c", command).directory(work).start()
                return process.waitFor()
            }
            assertEquals(37, execute("action.test"))
            assertTrue(execute("missing") != 0)
            assertFalse(File(work, "wrong-directory").exists())
        } finally {
            work.deleteRecursively()
        }
        for (invalid in listOf("", ".", "..", "../.", "a/b", "a b", "a\nb")) {
            assertNull(moduleActionCommand(invalid))
        }
    }

    @Test
    fun smallScrollEventsAccumulateAndStopAtTheTranscriptBounds() {
        val scroll = TerminalScroll()
        repeat(8) { assertEquals(2f, scroll.consume(2f, 16f, 2), 0f) }
        assertEquals(-1, scroll.topRow)
        assertEquals(16f, scroll.consume(40f, 16f, 2), 0f)
        assertEquals(-2, scroll.topRow)
        assertEquals(0f, scroll.consume(8f, 16f, 2), 0f)
        scroll.consume(0f, 16f, 1)
        assertEquals(-1, scroll.topRow)
        assertEquals(-16f, scroll.consume(-34f, 16f, 1), 0f)
        assertEquals(0, scroll.topRow)
        scroll.consume(12f, 16f, 2)
        scroll.jump(0, 16f)
        scroll.consume(4f, 16f, 2)
        assertEquals(0, scroll.topRow)
    }

    @Test
    fun horizontalBoundsFollowOutputAndViewportChanges() {
        val scroll = TerminalScroll()
        scroll.updateWidth(10, 8f, 96f)
        assertEquals(0f, scroll.consumeX(-12f), 0f)
        scroll.updateWidth(14, 8f, 96f)
        assertEquals(32f, scroll.maxScrollX, 0f)
        assertEquals(-4.5f, scroll.consumeX(-4.5f), 0f)
        assertEquals(-27.5f, scroll.consumeX(-40f), 0f)
        scroll.updateWidth(14, 8f, 120f)
        assertEquals(8f, scroll.scrollX, 0f)
        scroll.jumpToX(20f)
        assertEquals(8f, scroll.scrollX, 0f)
        scroll.updateWidth(14, 6f, 120f)
        assertEquals(0f, scroll.scrollX, 0f)
        scroll.updateWidth(40, 6f, 120f)
        scroll.jumpToX(60f)
        scroll.updateWidth(2, 6f, 120f)
        assertEquals(0f, scroll.scrollX, 0f)
    }

    @Test
    fun mainThreadAppendDoesNotOvertakeQueuedBytes() {
        val terminal = TerminalEmulator(80, 24, 8, 16, null)
        val updates = mutableListOf<String>()
        val producer = Thread {
            val bytes = "second\r\n".toByteArray()
            terminal.appendOnMain(bytes, bytes.size)
        }
        var inline = false
        var queued = false
        instrumentation.runOnMainSync {
            terminal.onScreenUpdate = { updates.add(terminal.screen.transcriptText) }
            terminal.appendLineOnMain("first")
            inline = updates == listOf("first")
            // Keep the UI callback open until the worker has enqueued its bytes.
            producer.start()
            producer.join(2000)
            queued = !producer.isAlive
            terminal.appendLineOnMain("third")
        }
        instrumentation.runOnMainSync { terminal.onScreenUpdate = null }
        assertTrue("An idle UI append must be immediate", inline)
        assertTrue("A worker must not block on rendering", queued)
        assertEquals(listOf("first", "first\nsecond", "first\nsecond\nthird"), updates)
    }

    @Test
    fun terminalSizeTracksBothAxesAcrossResize() {
        val emulator = TerminalEmulator(80, 24, 8, 16, null)
        assertEquals(80 to 24, emulator.windowSize())
        emulator.resize(92, 12, 8, 16)
        assertEquals(92 to 12, emulator.windowSize())
    }

    @Test
    fun testStandaloneShellAndQuotedStatusPath() {
        val busybox = File(appContext.applicationInfo.nativeLibraryDir, "libbusybox.so")
        val result = File.createTempFile("action ' status", ".txt", appContext.cacheDir)
        try {
            for (code in listOf(0, 37)) {
                result.writeText("pending")
                val command = terminalCommand(
                    busybox.path, 80, 24,
                    "test \"\$ASH_STANDALONE\" = 1 && PATH=/missing sh -c 'exit $code'",
                    result.path
                )
                val process = ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true).apply { environment().remove("SHELL") }.start()
                process.outputStream.close()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                assertEquals(output, 0, process.waitFor())
                assertEquals(output, code.toString(), result.readText())
            }
        } finally {
            result.delete()
        }
    }
}
