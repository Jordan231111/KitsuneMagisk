package com.topjohnwu.magisk.core.download

import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.zip.ZipFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

class ModuleDownloadTest {
    private val root = createTempDirectory("module-download").toFile()
    private val cache = root.resolve("cache").apply { mkdir() }
    private val downloads = root.resolve("downloads").apply { mkdir() }
    private val previous = downloads.resolve("module.zip").apply { writeText("previous") }

    @After
    fun cleanup() {
        try {
            assertEquals("previous", previous.readText())
            assertTrue(cache.list()!!.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun archive(id: String) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use {
            it.putNextEntry(ZipEntry("module.prop"))
            it.write("id=$id".toByteArray())
            it.closeEntry()
            it.putNextEntry(ZipEntry("META-INF/com/google/android/update-binary"))
            it.write("old".toByteArray())
            it.closeEntry()
        }
    }.toByteArray()

    private suspend fun download(
        source: InputStream = archive("test").inputStream(),
        directory: File = cache,
        open: (File) -> OutputStream = { it.outputStream() }
    ) = withDownloadedModule(source, directory) { archive ->
        val saved = MediaStoreUtils.writeOutput(previous.name, { MediaStoreUtils.stageLocalOutput(downloads, it, "") }) { file ->
            packageModule(archive, { "installer".toByteArray().inputStream() }) { open(File(file.toString())) }
        }
        File(saved.toString())
    }

    private fun checkZip(file: File, id: String) {
        ZipFile.Builder().setFile(file).get().use { zip ->
            fun text(name: String) = zip.getInputStream(zip.getEntry(name)).use { String(it.readBytes()) }
            assertEquals("id=$id", text("module.prop"))
            assertEquals("installer", text("META-INF/com/google/android/update-binary"))
            assertEquals("#MAGISK\n", text("META-INF/com/google/android/updater-script"))
        }
    }

    @Test
    fun overlappingResponsesKeepSeparateArchiveContents() = runBlocking {
        // Both streams finish writing before either transfer can open its ZIP.
        val staged = CountDownLatch(2)
        val transfers = listOf("first", "second").associateWith { id ->
            async(Dispatchers.IO) {
                download(object : ByteArrayInputStream(archive(id)) {
                    override fun close() {
                        staged.countDown()
                        assertTrue(staged.await(10, TimeUnit.SECONDS))
                    }
                })
            }
        }
        transfers.forEach { (id, transfer) -> checkZip(transfer.await(), id) }
        assertEquals(3, downloads.list()!!.size)
    }

    @Test
    fun moduleGetsItsFinalNameOnlyAfterClosingTheArchive() = runBlocking {
        val other = downloads.resolve("module (1).zip")
        val saved = download { file ->
            assertTrue(file.name.endsWith(".partial"))
            object : FilterOutputStream(file.outputStream()) {
                override fun close() {
                    super.close()
                    assertEquals(listOf(previous), downloads.listFiles()!!.filter { it.extension == "zip" })
                    other.writeText("another download")
                }
            }
        }
        assertEquals("another download", other.readText())
        assertEquals("module (2).zip", saved.name)
        checkZip(saved, "test")
    }

    @Test
    fun inputFailuresCloseResponseAndCreateNoOutput() {
        var closed = false
        val source = object : ByteArrayInputStream(archive("broken")) {
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { runBlocking { download(source, directory = previous) } }
        assertTrue(closed)
        val lateFailure = object : ByteArrayInputStream(archive("broken")) {
            override fun close(): Unit = throw IOException("truncated response")
        }
        assertThrows(IOException::class.java) { runBlocking { download(lateFailure) } }
        assertThrows(IOException::class.java) { runBlocking { download("invalid".toByteArray().inputStream()) } }
        assertEquals(listOf(previous), downloads.listFiles()!!.toList())
    }

    @Test
    fun outputErrorsRemoveOnlyTheNewFileAndAllowRetry() {
        assertThrows(SecurityException::class.java) {
            runBlocking { download { throw SecurityException("access denied") } }
        }
        assertThrows(IOException::class.java) {
            runBlocking {
                download { file ->
                    object : FilterOutputStream(file.outputStream()) {
                        override fun write(b: Int): Unit = throw IOException("write failed")
                    }
                }
            }
        }
        assertThrows(IOException::class.java) {
            runBlocking {
                download { file ->
                    object : FilterOutputStream(file.outputStream()) {
                        override fun close() {
                            super.close()
                            throw IOException("full")
                        }
                    }
                }
            }
        }
        assertEquals(listOf(previous), downloads.listFiles()!!.toList())
        checkZip(runBlocking { download() }, "test")
    }

    @Test
    fun cancellationBeforePublicationRemovesFinalizedOutput() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                val job = coroutineContext[Job]!!
                download { file ->
                    object : FilterOutputStream(file.outputStream()) {
                        override fun close() {
                            super.close()
                            job.cancel()
                        }
                    }
                }
            }
        }
        assertEquals(listOf(previous), downloads.listFiles()!!.toList())
    }
}
