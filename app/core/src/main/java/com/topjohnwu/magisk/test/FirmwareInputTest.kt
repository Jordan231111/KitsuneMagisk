package com.topjohnwu.magisk.test

import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.tasks.FileInputControl
import com.topjohnwu.magisk.core.tasks.FlashZip
import com.topjohnwu.magisk.core.tasks.MagiskInstallImpl
import com.topjohnwu.magisk.core.tasks.PatchFileClassifier
import com.topjohnwu.magisk.core.tasks.TarProcessor
import com.topjohnwu.magisk.core.tasks.cleanupInstallationFiles
import com.topjohnwu.magisk.core.tasks.copyProviderInput
import com.topjohnwu.magisk.core.tasks.withInputCancellation
import com.topjohnwu.magisk.core.utils.DataChannel
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.security.MessageDigest
import okhttp3.OkHttpClient

@Keep
@RunWith(AndroidJUnit4::class)
class FirmwareInputTest {
    @Test
    fun imageStaysPendingUntilTheCompletedFileIsPublished() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val name = "kitsune-${java.util.UUID.randomUUID()}.tar"
        // On Android 10 and earlier exercise the same filesystem path in the
        // private test directory, without requiring a storage permission.
        val scoped = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val pending = if (scoped) MediaStoreUtils.stageOutput(name, "")
            else MediaStoreUtils.stageLocalOutput(context.cacheDir, name, "")
        val input = "short archive fixture".toByteArray()
        var saved: MediaStoreUtils.UriFile? = null
        try {
            val uri = pending.staging.uri
            checkNotNull(resolver.openOutputStream(uri, "rwt")).use { it.write(input) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val column = MediaStore.MediaColumns.IS_PENDING
                checkNotNull(resolver.query(uri, arrayOf(column), null, null, null)).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
            } else {
                assertTrue(pending.staging.toString().endsWith(".partial"))
                assertFalse(File(context.cacheDir, name).exists())
            }
            val output = pending.publish()
            saved = output
            assertTrue(pending.discard())
            assertTrue(output.toString(), output.toString().endsWith("/$name"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val column = MediaStore.MediaColumns.IS_PENDING
                checkNotNull(resolver.query(output.uri, arrayOf(column), null, null, null)).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
            }
            checkNotNull(resolver.openInputStream(output.uri)).use { assertArrayEquals(input, it.readBytes()) }
        } finally {
            assertTrue(pending.discard())
            saved?.let { assertTrue(it.delete()) }
        }
    }

    private fun session(operation: suspend () -> Boolean) =
        object : MagiskInstallImpl(mutableListOf(), mutableListOf()) {
            override suspend fun operations() = operation()
        }

    @Test
    fun cancelClosesAStalledTlsHandshake() = runBlocking(Dispatchers.IO) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val url = "https://127.0.0.1:${server.localPort}/firmware"
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            val requests = DataChannel.Http.Requests()
            val control = FileInputControl()
            val input = async {
                control.read {
                    withInputCancellation(requests::cancel) {
                        DataChannel.Http(client, url, requests).use { fail("No response was sent") }
                    }
                }
            }
            try {
                server.accept().use { peer ->
                    peer.soTimeout = 5000
                    val stream = peer.getInputStream()
                    assertEquals("Expected a TLS handshake", 22, stream.read())
                    assertTrue(control.canCancel.value)
                    control.cancel()
                    val buffer = ByteArray(4096)
                    while (stream.read(buffer) != -1) { /* drain the rest of ClientHello */ }
                    withTimeout(5000) { input.join() }
                    assertTrue(input.isCancelled)
                    assertFalse(control.canCancel.value)
                }
            } finally {
                input.cancelAndJoin()
            }
        }
    }

    @Test
    fun cancelWhileProviderIsSilentReleasesInstallerBeforeWriterCloses() = runBlocking(Dispatchers.IO) {
        val control = FileInputControl()
        val idle = CompletableDeferred<Unit>()
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        val output = ByteArrayOutputStream()
        writer.use {
            ParcelFileDescriptor.AutoCloseInputStream(reader).use { stream ->
                val poll = arrayOf(StructPollfd().apply {
                    fd = stream.fd
                    events = OsConstants.POLLIN.toShort()
                })
                val running = async {
                    session {
                        control.read {
                            copyProviderInput(stream, output) { timeout ->
                                val ready = Os.poll(poll, timeout) > 0
                                if (!ready) idle.complete(Unit)
                                ready
                            }
                            control.beforePatch()
                            error("A cancelled read reached patching")
                        }
                    }.exec()
                }
                try {
                    withTimeout(10_000) { idle.await() }
                    assertTrue(control.canCancel.value)
                    assertFalse(session { error("Competing session started") }.exec())
                    control.cancel()
                    withTimeout(5_000) { running.join() }
                    assertTrue(running.isCancelled)
                    assertEquals(0, output.size())
                    assertFalse(control.canCancel.value)
                    assertTrue(session { true }.exec())
                } finally {
                    running.cancel()
                }
            }
        }
    }

    @Test
    fun cancellationReleasesInstallerForRetry() = runBlocking(Dispatchers.IO) {
        val entered = CompletableDeferred<Unit>()
        val running = async {
            session {
                entered.complete(Unit)
                awaitCancellation()
            }.exec()
        }
        try {
            withTimeout(10_000) { entered.await() }
            assertFalse(session { error("Competing session started") }.exec())
        } finally {
            running.cancelAndJoin()
        }
        assertTrue(running.isCancelled)
        assertTrue(session { true }.exec())
    }

    @Test
    fun modulePreparationRespectsActiveSessionAndCleansUpAfterFailure() = runBlocking(Dispatchers.IO) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "flash")
        val output = mutableListOf<String>()
        var launches = 0
        fun attempt() = FlashZip(Uri.parse("content://missing.example/test.zip"), output, mutableListOf()) {
            launches++
            false
        }
        assertTrue(session {
            assertTrue(dir.mkdir())
            val marker = File(dir, "owner")
            try {
                marker.writeText("active")
                assertFalse(attempt().exec())
                assertEquals("active", marker.readText())
            } finally {
                marker.delete()
                dir.delete()
            }
            true
        }.exec())
        assertFalse(attempt().exec())
        assertEquals("A missing input must never reach the installer", 0, launches)
        assertFalse("Failed preparation left a workspace", dir.exists())
        assertTrue(session { true }.exec())
    }

    @Test
    fun cleanupFailuresWarnWithoutChangingTheInstallerResult() = runBlocking(Dispatchers.IO) {
        val warnings = mutableListOf<String>()
        var launches = 0
        for (success in listOf(true, false)) {
            val result = session {
                try {
                    launches++
                    success
                } finally {
                    cleanupInstallationFiles(warnings) {
                        if (success) throw IOException("Shell disconnected")
                        false
                    }
                }
            }.exec()
            assertEquals(success, result)
        }
        assertEquals(2, launches)
        assertEquals(2, warnings.size)
        assertTrue(warnings.all { it.contains("temporary installation files") })
        val original = IOException("Interrupted input")
        try {
            session {
                try {
                    throw original
                } finally {
                    cleanupInstallationFiles(warnings) { throw SecurityException("Storage unavailable") }
                }
            }.exec()
            fail("Failed operation reported success")
        } catch (e: IOException) {
            assertTrue(e === original)
        }
        assertEquals(3, warnings.size)
        assertTrue(session { true }.exec())
    }

    @Test
    fun failureReleasesInstallerForRetry() = runBlocking(Dispatchers.IO) {
        val failure = IOException("Interrupted input")
        try {
            session { throw failure }.exec()
            fail("Failed operation reported success")
        } catch (e: IOException) {
            assertEquals(failure.message, e.message)
        }
        assertFalse(session { false }.exec())
        assertTrue(session { true }.exec())
    }

    @Test
    fun rejectAmbiguousAndDamagedTarInputsBeforePatching() = runBlocking(Dispatchers.IO) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File.createTempFile("odin-invalid", ".work", cache)
        check(dir.delete() && dir.mkdir())
        try {
            val working = FileSystemManager.getLocal().getFile(dir.path)
            fun archive(vararg entries: Pair<String, String>): ByteArray {
                val bytes = ByteArrayOutputStream()
                TarArchiveOutputStream(bytes).use { out ->
                    for ((name, content) in entries) {
                        val data = content.toByteArray()
                        out.putArchiveEntry(TarArchiveEntry(name).also { it.size = data.size.toLong() })
                        out.write(data)
                        out.closeArchiveEntry()
                    }
                }
                return bytes.toByteArray()
            }
            suspend fun reject(input: ByteArray, reason: String) {
                val tar = TarProcessor(working, ByteArrayOutputStream(), mutableListOf(), mutableListOf())
                try {
                    tar.start(input.inputStream())
                    fail("Accepted invalid TAR input: $reason")
                } catch (error: IOException) {
                    assertEquals(reason, error.message)
                }
            }
            for (part in listOf("boot", "init_boot")) {
                val entry = "$part.img"
                for (suffix in listOf("", ".lz4")) {
                    reject(archive(entry to "first", entry + suffix to "second"), "Multiple $part images in TAR")
                    assertEquals("first", File(dir, entry).readText())
                }
            }
            reject(archive("boot.img" to ""), "Empty image in TAR")
            reject(archive("vbmeta.img" to "entry", "vbmeta.img.lz4" to "duplicate"),
                "Invalid or duplicate TAR metadata")
            val damaged = archive("boot.img" to "original")
            // Change only the mode field without updating the header checksum.
            damaged[104] = if (damaged[104] == 48.toByte()) 49 else 48
            reject(damaged, "Invalid TAR header checksum")
            val pair = archive("boot.img" to "original", "other.bin" to "data")
            // The second header follows a 512-byte header and one padded data record.
            for (end in listOf(1024, 1025, 1279, 1535, 2048, 2559)) {
                reject(pair.copyOf(end), "Missing or truncated TAR record")
            }
            val tar = TarProcessor(working, ByteArrayOutputStream(), mutableListOf(), mutableListOf())
            tar.start(pair.inputStream())
            val empty = working.getChildFile("empty.img")
            empty.writeBytes(byteArrayOf())
            try {
                tar.finish(empty)
                fail("A zero-byte replacement must not be published")
            } catch (error: IOException) {
                assertEquals("Empty output image in TAR", error.message)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tarMetadataStreamsItsRemainderAndCleansUpAfterBrokenCompression() = runBlocking(Dispatchers.IO) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File.createTempFile("odin-metadata", ".work", cache)
        check(dir.delete() && dir.mkdir())
        val working = FileSystemManager.getLocal().getFile(dir.path)
        val previous = Info.patchBootVbmeta
        fun pending() = checkNotNull(cache.listFiles()).filter { it.name.startsWith("archive-metadata-") }.toSet()
        val baseline = pending()
        try {
            val metadata = ByteArray(1_048_591) { (it * 31).toByte() }
            val packed = ByteArrayOutputStream().also { bytes ->
                FramedLZ4CompressorOutputStream(bytes).use { it.write(metadata) }
            }.toByteArray()
            for (mode in listOf("plain", "compressed", "truncated")) {
                val data = when (mode) {
                    "plain" -> metadata
                    "compressed" -> packed
                    else -> packed.copyOf(packed.size / 2)
                }
                val member = if (mode == "plain") "vbmeta.img" else "vbmeta.img.lz4"
                val source = ByteArrayOutputStream()
                TarArchiveOutputStream(source).use { writer ->
                    for ((name, bytes) in listOf(member to data, "boot.img" to byteArrayOf(42))) {
                        writer.putArchiveEntry(TarArchiveEntry(name).also { it.size = bytes.size.toLong() })
                        writer.write(bytes)
                        writer.closeArchiveEntry()
                    }
                }
                val out = ByteArrayOutputStream()
                val tar = TarProcessor(working, out, mutableListOf(), mutableListOf())
                if (mode == "truncated") {
                    try {
                        tar.start(source.toByteArray().inputStream())
                        fail("Accepted a truncated compressed metadata entry")
                    } catch (_: IOException) {
                        assertEquals(baseline, pending())
                    }
                    continue
                }
                val selected = tar.start(source.toByteArray().inputStream())
                assertEquals(baseline, pending())
                tar.finish(selected)
                TarArchiveInputStream(out.toByteArray().inputStream()).use { reader ->
                    assertEquals("vbmeta.img", reader.nextEntry.name)
                    val result = reader.readBytes()
                    assertEquals(metadata.size, result.size)
                    assertArrayEquals(metadata.copyOfRange(256, metadata.size), result.copyOfRange(256, result.size))
                    assertEquals("boot.img", reader.nextEntry.name)
                    assertArrayEquals(byteArrayOf(42), reader.readBytes())
                }
            }
        } finally {
            Info.patchBootVbmeta = previous
            dir.deleteRecursively()
        }
    }

    @Test
    fun selectedRecoveryPreservesOtherTarMembersAndAcceptsATrailer() = runBlocking(Dispatchers.IO) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File.createTempFile("odin-recovery", ".work", cache)
        check(dir.delete() && dir.mkdir())
        val previous = Config.recovery
        try {
            Config.recovery = true
            val files = linkedMapOf(
                "init_boot.img" to "original init", "recovery.img" to "old recovery",
                "boot.img.bak" to "boot notes", "userdata.img.notes" to "unrelated",
                "vbmeta.img.txt" to "notes", "recovery.img.old" to "backup"
            )
            val bytes = ByteArrayOutputStream()
            TarArchiveOutputStream(bytes).use { output ->
                for ((name, content) in files) {
                    val data = content.toByteArray()
                    output.putArchiveEntry(TarArchiveEntry(name).also { it.size = data.size.toLong() })
                    output.write(data)
                    output.closeArchiveEntry()
                }
            }
            val trailer = MessageDigest.getInstance("MD5").digest(bytes.toByteArray())
                .joinToString("") { "%02x".format(it) } + "  fixture.tar\n"
            bytes.write(trailer.toByteArray())
            val working = FileSystemManager.getLocal().getFile(dir.path)
            val output = ByteArrayOutputStream()
            val tar = TarProcessor(working, output, mutableListOf(), mutableListOf())
            val target = tar.start(bytes.toByteArray().inputStream())
            assertEquals("recovery.img", target.name)
            val replacement = working.getChildFile("new.img")
            replacement.writeText("replacement")
            tar.finish(replacement)
            files["recovery.img"] = "replacement"
            TarArchiveInputStream(output.toByteArray().inputStream()).use { reader ->
                while (true) {
                    val member = reader.nextEntry ?: break
                    assertEquals(files.remove(member.name), reader.readBytes().decodeToString())
                }
            }
            assertTrue(files.isEmpty())
        } finally {
            Config.recovery = previous
            dir.deleteRecursively()
        }
    }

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
