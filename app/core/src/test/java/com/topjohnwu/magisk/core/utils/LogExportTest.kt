package com.topjohnwu.magisk.core.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class LogExportTest {
    @Test
    fun exportsOneFileEvenWhenModuleNameHasSeparators() = runBlocking {
        val bytes = ByteArrayOutputStream()
        val path = MediaStoreUtils.writeLog("A/B\\C\n_action.log", { it to bytes }) {
            it.write("ready\n")
        }
        assertEquals("A_B_C__action.log", path)
        assertEquals("ready\n", bytes.toString("UTF-8"))
    }

    @Test
    fun failuresWhileOpeningWritingOrClosingNeverReportSuccess() = runBlocking {
        assertNull(MediaStoreUtils.writeLog("log", { throw SecurityException() }) {})
        assertNull(MediaStoreUtils.writeLog("log", { throw IllegalArgumentException() }) {})
        val output = ByteArrayOutputStream()
        assertNull(MediaStoreUtils.writeLog("log", { it to output }) { throw IOException() })
        val full = object : ByteArrayOutputStream() {
            override fun close(): Unit = throw IOException("full")
        }
        assertNull(MediaStoreUtils.writeLog("log", { it to full }) { it.write("data") })
        assertEquals("log", MediaStoreUtils.writeLog("log", { it to output }) { it.write("retry") })
    }

    @Test
    fun cancellationLeavesTheCallerCancelled() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                MediaStoreUtils.writeLog("log", { it to ByteArrayOutputStream() }) {
                    throw CancellationException()
                }
            }
        }
    }
}
