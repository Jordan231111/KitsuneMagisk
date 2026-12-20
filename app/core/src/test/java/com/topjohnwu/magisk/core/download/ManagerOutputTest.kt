package com.topjohnwu.magisk.core.download

import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

class ManagerOutputTest {
    private val root = createTempDirectory("manager-output").toFile()
    private val downloads = root.resolve("downloads").apply { mkdir() }
    private val original = downloads.resolve("manager.apk").apply { writeText("previous") }
    private val source = root.resolve("verified.apk").apply { writeText("complete") }
    private fun create(name: String) = MediaStoreUtils.stageLocalOutput(downloads, name, "")

    @After
    fun cleanup() {
        try {
            assertEquals("previous", original.readText())
            assertEquals("complete", source.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun simultaneousCopiesReserveDistinctFilesBeforeOpening() = runBlocking {
        val ready = CountDownLatch(2)
        val transfers = listOf(source, root.resolve("second.apk").apply { writeText("another") }).map { apk ->
            async(Dispatchers.IO) {
                val saved = MediaStoreUtils.writeOutput(original.name, ::create) { file ->
                    assertTrue(file.toString().endsWith(".partial"))
                    ready.countDown()
                    assertTrue(ready.await(10, TimeUnit.SECONDS))
                    copyManager(apk, apk.length()) { File(file.toString()).outputStream() }
                }
                val file = File(saved.toString())
                assertEquals(apk.readText(), file.readText())
                file.name
            }
        }
        assertEquals(setOf("manager (1).apk", "manager (2).apk"), transfers.map { it.await() }.toSet())
    }

    @Test
    fun abandonedCopyCannotAppearAsAnApkOrBeReusedByARetry() = runBlocking {
        // A killed writer does not run discard().
        val abandoned = File(create(original.name).staging.toString()).apply { writeText("unfinished") }
        val saved = MediaStoreUtils.writeOutput(original.name, ::create) { file ->
            copyManager(source, source.length(), revalidate = {
                assertEquals(listOf(original), downloads.listFiles()!!.filter { it.extension == "apk" })
            }) { File(file.toString()).outputStream() }
        }
        assertEquals("unfinished", abandoned.readText())
        assertEquals("manager (1).apk", File(saved.toString()).name)
        assertEquals("complete", File(saved.toString()).readText())
    }

    @Test
    fun failedRevalidationAfterCloseDiscardsTheCompletedCopy() {
        assertThrows(IOException::class.java) {
            runBlocking {
                MediaStoreUtils.writeOutput(original.name, ::create) { file ->
                    copyManager(source, source.length(), revalidate = {
                        assertEquals("complete", File(file.toString()).readText())
                        assertTrue(file.toString().endsWith(".partial"))
                        throw IOException("Channel changed")
                    }) { File(file.toString()).outputStream() }
                }
            }
        }
        assertEquals(listOf(original), downloads.listFiles()!!.toList())
    }

    @Test
    fun openFailureShortCopyAndCloseFailureKeepPreviousManager() {
        assertThrows(SecurityException::class.java) {
            runBlocking {
                MediaStoreUtils.writeOutput(original.name, ::create) {
                    copyManager(source, source.length()) { throw SecurityException("denied") }
                }
            }
        }
        assertThrows(IOException::class.java) {
            runBlocking {
                MediaStoreUtils.writeOutput(original.name, ::create) { file ->
                    copyManager(source, source.length() + 1) { File(file.toString()).outputStream() }
                }
            }
        }
        assertThrows(IOException::class.java) {
            runBlocking {
                MediaStoreUtils.writeOutput(original.name, ::create) { file ->
                    copyManager(source, source.length()) {
                        object : FilterOutputStream(File(file.toString()).outputStream()) {
                            override fun close() {
                                super.close()
                                throw IOException("storage full")
                            }
                        }
                    }
                }
            }
        }
        assertEquals(listOf(original), downloads.listFiles()!!.toList())
    }

    @Test
    fun cancellationAfterCloseDiscardsOnlyThisCopy() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                val job = coroutineContext[Job]!!
                MediaStoreUtils.writeOutput(original.name, ::create) { file ->
                    copyManager(source, source.length()) { File(file.toString()).outputStream() }
                    job.cancel()
                }
            }
        }
        assertEquals(listOf(original), downloads.listFiles()!!.toList())
    }
}
