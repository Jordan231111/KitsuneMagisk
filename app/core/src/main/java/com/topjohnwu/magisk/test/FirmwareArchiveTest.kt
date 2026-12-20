package com.topjohnwu.magisk.test

import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.tasks.OtaPayloadExtractor
import com.topjohnwu.magisk.core.tasks.PatchFileClassifier
import com.topjohnwu.magisk.core.tasks.RecoveryGptProcessor
import com.topjohnwu.magisk.core.tasks.TarProcessor
import com.topjohnwu.magisk.core.utils.DataChannel
import com.topjohnwu.superuser.nio.ExtendedFile
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

private const val FACTORY_IMAGE_URL =
    "https://dl.google.com/dl/android/aosp/yogi-cd1a.261005.003.b1-factory-90f36052.zip"
private const val OTA_IMAGE_URL =
    "https://dl.google.com/dl/android/aosp/yogi-ota-cd1a.261005.003.b1-7d7d9988.zip"
private const val TAR_IMAGE_URL =
    "https://github.com/topjohnwu/magisk-files/releases/download/files/AP_F968B_trimmed.tar"
private const val AL_RECOVERY_URL =
    "https://dl.google.com/device/recovery/mica-user/16471258/recovery.zip"
private const val INIT_BOOT_SIZE = 8388608L
private const val INIT_BOOT_SHA256 =
    "01ef3679b997989281309e1c0ad96c433da206b822b8db8408f8b474f71405b8"
private const val TAR_INIT_BOOT_SHA256 =
    "bd4b3629fd483701395540ed207e3d64cf51757d9a63a967d24ba8da86ae026c"

private const val AL_INIT_BOOT_SHA256 =
    "20fe3b6572a7b400ad6491c759d3baa3231cdd9961d43476ae64e7f43380329f"
private const val AL_VENDOR_BOOT_SHA256 =
    "a400d6b0a542eb226443d8f82a6c4b26eafe9e212955c668631b4bb9962c8059"

@Keep
@RunWith(AndroidJUnit4::class)
class FirmwareArchiveTest : BaseTest {
    private lateinit var archiveDirectory: File
    private lateinit var outFile: File

    @Before
    fun setup() {
        archiveDirectory = File.createTempFile("archive-", ".work", appContext.cacheDir)
        check(archiveDirectory.delete() && archiveDirectory.mkdir())
        outFile = File(archiveDirectory, "test_init_boot.img")
    }

    @After
    fun teardown() {
        if (::archiveDirectory.isInitialized) check(archiveDirectory.deleteRecursively())
    }

    // Classify the file at url, and extract the boot image with the extractor
    private fun testZipExtraction(
        url: String,
        expectedType: PatchFileClassifier.Type,
        extract: suspend (PatchFileClassifier, MutableList<String>, MutableList<String>) -> Unit,
    ) = runBlocking(Dispatchers.IO) {
        val console = mutableListOf<String>()
        val logs = mutableListOf<String>()

        try {
            DataChannel.Http(ServiceLocator.okhttp, url).use { channel ->
                PatchFileClassifier(channel).use { file ->
                    assertEquals("Unexpected file type", expectedType, file.type)
                    extract(file, console, logs)
                }
            }
        } catch (e: Exception) {
            System.err.println("Console:\n" + console.joinToString("\n"))
            System.err.println("Logs:\n" + logs.joinToString("\n"))
            throw e
        }

        assertTrue("Extracted init_boot.img should exist", outFile.exists())
        assertEquals("Extracted file size should be $INIT_BOOT_SIZE bytes", INIT_BOOT_SIZE, outFile.length())

        val actualSha256 = calculateSha256(outFile)
        assertEquals("Checksum mismatch for extracted init_boot.img", INIT_BOOT_SHA256, actualSha256)
    }

    @Test
    fun testFactoryZipExtraction() =
        testZipExtraction(FACTORY_IMAGE_URL, PatchFileClassifier.Type.BootZip) { file, _, _ ->
            file.openStream().use { input -> outFile.outputStream().use { input.copyTo(it) } }
        }

    @Test
    fun testOtaZipExtraction() =
        testZipExtraction(OTA_IMAGE_URL, PatchFileClassifier.Type.PayloadBin) { file, console, logs ->
            OtaPayloadExtractor(outFile, console, logs).extract(file.openChannel())
        }

    @Test
    fun testTarProcessor() = runBlocking(Dispatchers.IO) {
        val workingDir = FileSystemManager.getLocal().getFile(archiveDirectory.path)
        val console = mutableListOf<String>()
        val logs = mutableListOf<String>()

        try {
            FileOutputStream("/dev/null").buffered(1024 * 1024).use { outStream ->
                val tar = TarProcessor(workingDir, outStream, console, logs)
                val bootImage = DataChannel.Http(ServiceLocator.okhttp, TAR_IMAGE_URL).use { channel ->
                    PatchFileClassifier(channel).use { file ->
                        assertEquals("Unexpected file type", PatchFileClassifier.Type.Tar, file.type)
                        tar.start(file.openStream())
                    }
                }

                assertTrue("Extracted init_boot.img should exist", bootImage.exists())
                assertEquals("Extracted file size should be $INIT_BOOT_SIZE bytes", INIT_BOOT_SIZE, bootImage.length())

                val actualSha256 = calculateSha256(bootImage)
                assertEquals("Checksum mismatch for extracted init_boot.img", TAR_INIT_BOOT_SHA256, actualSha256)

                tar.finish(bootImage)
            }
        } catch (e: Exception) {
            System.err.println("Console:\n" + console.joinToString("\n"))
            System.err.println("Logs:\n" + logs.joinToString("\n"))
            throw e
        }
    }

    @Test
    fun testRecoveryGptProcessor() = runBlocking(Dispatchers.IO) {
        val original = MessageDigest.getInstance("SHA-256")
        val copied = MessageDigest.getInstance("SHA-256")
        val prepared = DigestOutputStream(FileOutputStream("/dev/null"), copied).use { output ->
            RecoveryGptProcessor.prepareArchiveIn(
                archiveDirectory,
                openSource = {
                    val source = DataChannel.Http(ServiceLocator.okhttp, AL_RECOVERY_URL)
                    try {
                        // Inspect the ZIP directory independently without expanding the image twice.
                        source.slice(0, source.size()).use { probe ->
                            PatchFileClassifier(probe).use { file ->
                                assertEquals(PatchFileClassifier.Type.RecoveryGpt, file.type)
                                assertEquals(19_230_966_272L, file.size)
                            }
                        }
                        source
                    } catch (failure: Throwable) {
                        source.close()
                        throw failure
                    }
                },
                copyTo = output,
                observeSource = original
            )
        }
        prepared.use {
            val sourceDigest = original.digest()
            assertArrayEquals("Recovery image changed", sourceDigest, copied.digest())
            assertEquals(19_230_966_272L, it.size)
            assertEquals(sourceDigest.joinToString("") { b -> "%02x".format(b) }, it.sha256)
            assertEquals(INIT_BOOT_SIZE, it.initBoot.length())
            assertEquals(AL_INIT_BOOT_SHA256, calculateSha256(it.initBoot))
            assertEquals(AL_VENDOR_BOOT_SHA256, calculateSha256(it.vendorBoot))
        }
        assertTrue("Temporary recovery inputs remained", archiveDirectory.listFiles()?.isEmpty() == true)
    }

    private fun calculateSha256(file: File): String =
        file.inputStream().use { calculateSha256(it) }

    private fun calculateSha256(file: ExtendedFile): String =
        file.newInputStream().use { calculateSha256(it) }

    private fun calculateSha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var bytesRead: Int
        while (input.read(buffer).also { bytesRead = it } != -1) {
            digest.update(buffer, 0, bytesRead)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
