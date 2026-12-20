package com.topjohnwu.magisk.core.utils

import com.topjohnwu.magisk.core.utils.MediaStoreUtils.sanitizeDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import kotlin.io.path.createTempDirectory

class LogExportTest {
    private val directory = createTempDirectory("log-export").toFile()
    private val original = directory.resolve("app.log").apply { writeText("previous") }

    private fun create(name: String) = MediaStoreUtils.stageLocalOutput(directory, name, "")
    private fun open(file: MediaStoreUtils.UriFile) = File(file.toString()).outputStream()

    @After
    fun cleanup() {
        try {
            assertEquals("previous", original.readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun moduleLabelsAreSingleLineAndKeepVisibleUnicode() {
        assertEquals("It’s O'Brien.zip", "  It’s O'Brien\n\r\u001b\u202e\u2066.zip ".sanitizeDisplayName())
        assertEquals("one two", "one\u2028 \u2029two".sanitizeDisplayName())
        assertEquals("🐾".repeat(100), "🐾".repeat(101).sanitizeDisplayName())
        assertEquals("", "\u0000\udb40\udc41".sanitizeDisplayName())
    }

    @Test
    fun exportsOneFileEvenWhenModuleNameHasSeparators() = runBlocking {
        val path = MediaStoreUtils.writeLog("A/B\\C\n_action.log", ::create, ::open) {
            it.write("ready\n")
        }
        val saved = directory.resolve("A_B_C__action.log")
        assertEquals(saved.path, path)
        assertEquals("ready\n", saved.readText())
    }

    @Test
    fun failuresWhileOpeningWritingOrClosingNeverReportSuccess() = runBlocking {
        assertNull(MediaStoreUtils.writeLog("app.log", { throw SecurityException() }) {})
        assertNull(MediaStoreUtils.writeLog("app.log", ::create, { throw IllegalArgumentException() }) {})
        assertNull(MediaStoreUtils.writeLog("app.log", ::create, ::open) {
            it.write("partial")
            throw IOException()
        })
        fun full(file: MediaStoreUtils.UriFile) = object : FilterOutputStream(open(file)) {
            override fun close() {
                super.close()
                throw IOException("full")
            }
        }
        assertNull(MediaStoreUtils.writeLog("app.log", ::create, ::full) { it.write("data") })
        assertEquals(listOf(original), directory.listFiles()!!.toList())
        val retry = MediaStoreUtils.writeLog("app.log", ::create, ::open) { it.write("retry") }
        val saved = directory.resolve("app (1).log")
        assertEquals(saved.path, retry)
        assertEquals("retry", saved.readText())
    }

    @Test
    fun cancellationLeavesTheCallerCancelled() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                MediaStoreUtils.writeLog("app.log", ::create, ::open) {
                    it.write("partial")
                    throw CancellationException()
                }
            }
        }
        assertEquals(listOf(original), directory.listFiles()!!.toList())
    }
}
