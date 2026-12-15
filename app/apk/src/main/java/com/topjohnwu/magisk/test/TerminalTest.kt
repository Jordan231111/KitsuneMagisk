package com.topjohnwu.magisk.test

import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.runSuCommand
import com.topjohnwu.magisk.terminal.terminalCommand
import com.topjohnwu.magisk.ui.module.moduleActionCommand
import com.topjohnwu.magisk.ui.terminal.TerminalScroll
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

@Keep
@RunWith(AndroidJUnit4::class)
class TerminalTest : BaseTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun before() = BaseTest.prerequisite()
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
