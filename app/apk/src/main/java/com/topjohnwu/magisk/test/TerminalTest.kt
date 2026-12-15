package com.topjohnwu.magisk.test

import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.runSuCommand
import com.topjohnwu.magisk.terminal.terminalCommand
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import com.topjohnwu.magisk.ui.module.moduleActionDirectory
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
        assertEquals("/data/adb/modules/action.test", moduleActionDirectory("action.test"))
        for (invalid in listOf("", ".", "..", "../.", "a/b", "a b", "a\nb")) {
            assertNull(moduleActionDirectory(invalid))
        }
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
