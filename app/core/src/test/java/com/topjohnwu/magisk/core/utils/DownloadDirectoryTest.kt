package com.topjohnwu.magisk.core.utils

import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.createTempDirectory

class DownloadDirectoryTest {
    private val storage = createTempDirectory("download-path").toFile()
    private val downloads = storage.resolve("Download")

    @After
    fun cleanup() {
        storage.deleteRecursively()
    }

    @Test
    fun imagePublicationReservesTheFinalNameOnlyAfterWriting() {
        val folder = downloads.resolve("firmware")
        val first = MediaStoreUtils.stageLocalOutput(downloads, "image.tar", "firmware")
        val second = MediaStoreUtils.stageLocalOutput(downloads, "image.tar", "firmware")
        val partial = File(first.staging.toString())
        val other = File(second.staging.toString())
        assertTrue(partial != other && partial.name.endsWith(".partial") && other.name.endsWith(".partial"))
        partial.writeText("incomplete")
        other.writeText("aborted")
        assertFalse(folder.resolve("image.tar").exists())
        val previous = folder.resolve("image.tar").apply { writeText("original") }
        partial.appendText(" then completed")
        val saved = first.publish()
        assertEquals(folder.resolve("image (1).tar"), File(saved.toString()))
        assertFalse(partial.exists())
        assertThrows(IllegalStateException::class.java) { first.publish() }
        assertTrue(first.discard())
        assertEquals("incomplete then completed", File(saved.toString()).readText())
        assertTrue(second.discard())
        assertFalse(other.exists())
        assertThrows(IllegalStateException::class.java) { second.publish() }
        assertEquals("original", previous.readText())
    }

    @Test
    fun failedRenamePreservesThePreviousFileAndReleasesOnlyTheReservation() {
        val previous = MediaStoreUtils.createLocalOutput(downloads, "boot.img").file
        previous.writeText("previous")
        val pending = MediaStoreUtils.stageLocalOutput(downloads, "boot.img", "")
        val staging = File(pending.staging.toString())
        assertTrue(staging.delete())
        assertThrows(IOException::class.java) { staging.publishReplacing(previous) }
        assertThrows(IOException::class.java) { pending.publish() }
        assertEquals("previous", previous.readText())
        assertEquals(listOf(previous), downloads.listFiles()!!.toList())
    }

    @Test
    fun repeatedDownloadsKeepTheExtensionAndTheOriginalAtTheByteLimit() {
        val name = "a".repeat(251) + ".zip"
        val original = MediaStoreUtils.createLocalOutput(downloads, name).file
        assertEquals(name, original.name)
        original.writeText("previous")
        for (i in 1..10) {
            val pending = MediaStoreUtils.stageLocalOutput(downloads, name, "")
            val temporary = File(pending.staging.toString())
            temporary.writeText("completed $i")
            val published = File(pending.publish().toString())
            val suffix = " ($i).zip"
            assertEquals("a".repeat(255 - suffix.length) + suffix, published.name)
            assertEquals("completed $i", published.readText())
            assertFalse(temporary.exists())
        }
        assertEquals("previous", original.readText())
        assertEquals(11, downloads.listFiles()!!.size)
    }

    @Test
    fun longNamesKeepWholeCodePointsAndBudgetForTheEncodedExtension() {
        val prefix = "界".repeat(82)
        val name = prefix + "🦊" + "x".repeat(20) + ".图"
        val first = MediaStoreUtils.createLocalOutput(downloads, name).file
        val second = MediaStoreUtils.createLocalOutput(downloads, name).file
        assertEquals(prefix + "🦊x.图", first.name)
        assertEquals("$prefix (1).图", second.name)
        assertThrows(IOException::class.java) {
            MediaStoreUtils.createLocalOutput(downloads, "x." + "界".repeat(85))
        }
        assertEquals(setOf(first, second), downloads.listFiles()!!.toSet())
    }

    @Test
    fun failedImagePublicationRemovesOnlyTheNewReservation() {
        val pending = MediaStoreUtils.stageLocalOutput(downloads, "image.img", "")
        val previous = downloads.resolve("image.img").apply { writeText("do not replace") }
        assertTrue(File(pending.staging.toString()).delete())
        assertThrows(IOException::class.java) { pending.publish() }
        assertEquals(listOf(previous), downloads.listFiles()!!.toList())
        assertEquals("do not replace", previous.readText())
    }

    @Test
    fun publishedImageSurvivesFailedOrCancelledPathLookup() {
        val image = MediaStoreUtils.createLocalOutput(downloads, "image (1).tar")
        image.file.writeText("completed")
        // Both handles refer to the same row. Its original path is no longer usable.
        val staging = object : MediaStoreUtils.UriFile by image {
            override fun toString() = ".pending-image.tar"
        }
        val mismatch = MediaStoreUtils.PublicationStateMismatch()
        for (failure in listOf(IOException(), SecurityException(), CancellationException(), mismatch)) {
            var lookedUp = false
            val pending = MediaStoreUtils.PendingOutput(staging, lookup = {
                lookedUp = true
                throw failure
            }) { image }
            try {
                if (failure is CancellationException || failure === mismatch) {
                    assertEquals(failure, assertThrows(failure.javaClass) { pending.publish() })
                } else {
                    assertEquals(image.toString(), pending.publish().toString())
                }
            } finally {
                assertTrue(pending.discard())
            }
            assertTrue(lookedUp)
            assertEquals("completed", image.file.readText())
            assertThrows(IllegalStateException::class.java) { pending.publish() }
        }
    }

    @Test
    fun rejectedPublicationStillDiscardsStagingWithoutLookingUpThePath() {
        val staging = MediaStoreUtils.createLocalOutput(downloads, ".pending-image.tar")
        val pending = MediaStoreUtils.PendingOutput(staging, lookup = { throw AssertionError("Not published") }) {
            throw IOException("Publication failed")
        }
        assertThrows(IOException::class.java) { pending.publish() }
        assertTrue(pending.discard())
        assertFalse(staging.file.exists())
    }

    @Test
    fun historicalSuffixesKeepNamesAndUseTheSameCollisionPolicy() {
        for (suffix in listOf("", ".", "/", "//./")) {
            assertEquals("", MediaStoreUtils.directorySuffix(suffix))
        }
        val empty = MediaStoreUtils.createLocalOutput(downloads, "default.log", "")
        assertEquals(downloads.resolve("default.log").path, empty.toString())
        val name = "Kitsune downloads/東京/Build #2"
        val nested = downloads.resolve(name)
        val pref = "/Kitsune downloads//東京/./Build #2/"
        assertEquals(name, MediaStoreUtils.directorySuffix(pref))
        val first = MediaStoreUtils.createLocalOutput(downloads, "report.log", pref)
        assertEquals(nested.resolve("report.log").path, first.toString())
        File(first.toString()).writeText("original")
        val second = MediaStoreUtils.createLocalOutput(downloads, "report.log", name)
        assertEquals(nested.resolve("report (1).log").path, second.toString())
        assertEquals("original", File(first.toString()).readText())
        assertEquals("..archive/ folder ", MediaStoreUtils.directorySuffix("..archive/ folder "))
    }

    @Test
    fun invalidPreferencesCannotCreateDirectoriesEvenIfTheyBypassSettings() {
        val overlong = List(17) { "a".repeat(250) }.joinToString("/")
        for (suffix in listOf("..", "../elsewhere", "safe/../../outside", "/./../Download2",
            "nested\\..\\outside", "Bad\u0000Folder", "a\nb", "a".repeat(256), "界".repeat(86), overlong)) {
            assertNull(MediaStoreUtils.directorySuffix(suffix))
            assertThrows(IOException::class.java) {
                MediaStoreUtils.createLocalOutput(downloads, "report.log", suffix)
            }
        }
        assertTrue(storage.listFiles()!!.isEmpty())
        assertEquals("界".repeat(85), MediaStoreUtils.directorySuffix("界".repeat(85)))
        assertEquals("a".repeat(255), MediaStoreUtils.directorySuffix("a".repeat(255)))
    }

    @Test
    fun directoryRedirectsCannotEscapeDownloads() {
        val sibling = storage.resolve("Download2").apply { mkdir() }
        val nested = downloads.resolve("redirect")
        assertTrue(downloads.mkdir())
        Files.createSymbolicLink(nested.toPath(), sibling.toPath())
        try {
            for (suffix in listOf("redirect/child", "redirect/child/nested")) {
                assertThrows(IOException::class.java) {
                    MediaStoreUtils.createLocalOutput(downloads, "report.log", suffix)
                }
                assertFalse(sibling.resolve("child").exists())
            }
        } finally {
            Files.delete(nested.toPath())
        }
        assertTrue(downloads.delete())
        Files.createSymbolicLink(downloads.toPath(), sibling.toPath())
        try {
            assertThrows(IOException::class.java) {
                MediaStoreUtils.createLocalOutput(downloads, "report.log", "")
            }
            assertTrue(sibling.listFiles()!!.isEmpty())
        } finally {
            Files.delete(downloads.toPath())
        }
    }

    @Test
    fun existingFileCannotBeUsedAsDirectoryAndRetryWorks() {
        assertTrue(downloads.mkdir())
        val old = downloads.resolve("occupied").apply { writeText("original") }
        assertThrows(IOException::class.java) {
            MediaStoreUtils.createLocalOutput(downloads, "report.log", "occupied")
        }
        assertEquals("original", old.readText())
        val output = MediaStoreUtils.createLocalOutput(downloads, "report.log", "other")
        assertTrue(File(output.toString()).isFile)
    }
}
