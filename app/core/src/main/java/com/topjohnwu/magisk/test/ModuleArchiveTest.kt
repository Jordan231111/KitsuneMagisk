package com.topjohnwu.magisk.test

import android.net.Uri
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.core.tasks.FlashZip
import com.topjohnwu.magisk.core.tasks.verifyStoredModuleEntries
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Keep
@RunWith(AndroidJUnit4::class)
class ModuleArchiveTest {
    @Test fun managerRejectsDamagedStoredEntryBeforeStaging() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("module-archive-", ".zip", cache)
        try {
            val payload = "Ordinary module ZIP fixture"
            val bytes = payload.toByteArray()
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("module.prop"))
                zip.write("id=fixture\n".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("payload with spaces.txt").apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(bytes) }.value
                })
                zip.write(bytes)
                zip.closeEntry()
            }
            verifyStoredModuleEntries(file)
            val archive = file.readBytes()
            val offset = archive.toString(Charsets.ISO_8859_1).indexOf(payload)
            check(offset >= 0)
            archive[offset] = 0
            file.writeBytes(archive)
            val console = mutableListOf<String>()
            assertFalse(FlashZip(Uri.fromFile(file), console, mutableListOf()).exec())
            assertTrue(console.contains("! Module ZIP is damaged or unreadable"))
        } finally {
            file.delete()
        }
        Unit
    }
}
