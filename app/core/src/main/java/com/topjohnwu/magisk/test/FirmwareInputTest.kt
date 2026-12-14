package com.topjohnwu.magisk.test

import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.core.tasks.PatchFileClassifier
import com.topjohnwu.magisk.core.tasks.TarProcessor
import com.topjohnwu.magisk.core.utils.DataChannel
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

@Keep
@RunWith(AndroidJUnit4::class)
class FirmwareInputTest {
    @Test
    fun testTarProcessor() = runBlocking(Dispatchers.IO) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File.createTempFile("odin", ".work", cache)
        check(dir.delete() && dir.mkdir())
        try {
            val files = linkedMapOf(
                "boot.img" to ByteArray(4096) { 13 },
                "init_boot.img" to ByteArray(8192) { 19 },
                "extra.bin" to byteArrayOf(1, 2, 3)
            )
            val source = File(dir, "input.tar")
            TarArchiveOutputStream(source.outputStream()).use { out ->
                for ((name, bytes) in files) {
                    out.putArchiveEntry(TarArchiveEntry(name).also { it.size = bytes.size.toLong() })
                    out.write(bytes)
                    out.closeArchiveEntry()
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val original = digest.digest(source.readBytes())
            val output = ByteArrayOutputStream()
            val working = FileSystemManager.getLocal().getFile(dir.path)
            val tar = TarProcessor(working, output, mutableListOf(), mutableListOf())
            val selected = DataChannel.File(source.inputStream().channel).use { channel ->
                PatchFileClassifier(channel).use { file ->
                    assertEquals(PatchFileClassifier.Type.Tar, file.type)
                    tar.start(file.openStream())
                }
            }
            assertEquals("init_boot.img", selected.name)
            assertArrayEquals(files.getValue(selected.name), selected.readBytes())
            val replacement = ByteArray(2048) { 42 }
            val modified = working.getChildFile("modified.img")
            modified.writeBytes(replacement)
            tar.finish(modified)
            files[selected.name] = replacement
            TarArchiveInputStream(output.toByteArray().inputStream()).use { reader ->
                while (true) {
                    val entry = reader.nextEntry ?: break
                    assertArrayEquals(files.remove(entry.name), reader.readBytes())
                }
            }
            assertEquals(0, files.size)
            assertArrayEquals(original, digest.digest(source.readBytes()))
        } finally {
            dir.deleteRecursively()
        }
    }
}
