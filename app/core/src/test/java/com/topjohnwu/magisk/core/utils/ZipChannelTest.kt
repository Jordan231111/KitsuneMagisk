package com.topjohnwu.magisk.core.utils

import com.topjohnwu.magisk.core.tasks.PatchFileClassifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class ZipChannelTest {
    @Test
    fun testZipChannelEntries() {
        val zip = buildZip(
            ZipItem("dir/", ByteArray(0), ZipEntry.STORED),
            ZipItem("dir/boot.img", testData(1000, 1), ZipEntry.STORED),
            ZipItem("dir/sub/", ByteArray(0), ZipEntry.STORED),
            ZipItem("payload.bin", testData(2000, 2), ZipEntry.DEFLATED),
        )
        val source = ByteArrayChannel(zip)
        ZipChannel(source).use { zc ->
            assertEquals(
                "Directories should be excluded",
                listOf("dir/boot.img", "payload.bin"),
                zc.entries.map { it.name }
            )
            assertNotNull("getEntry should find files", zc.getEntry("payload.bin"))
            assertNull("getEntry should return null for missing files", zc.getEntry("missing"))
            assertEquals("dir/boot.img", zc.find { it.name.endsWith("boot.img") }?.name)
            assertNull(zc.find { it.name.endsWith(".zip") })
        }
        assertTrue("ZipChannel should not close the source channel", source.isOpen)
    }

    @Test
    fun testZipChannelStored() {
        // Larger than all DataChannel cache thresholds
        val data = testData(3 * 1024 * 1024 + 123, 3)
        val zip = buildZip(
            ZipItem("first.txt", "hello".toByteArray(), ZipEntry.DEFLATED),
            ZipItem("image.img", data, ZipEntry.STORED),
        )
        ZipChannel(ByteArrayChannel(zip)).use { zc ->
            val entry = zc.getEntry("image.img")!!

            // Random access through open()
            zc.open(entry).use { ch ->
                assertEquals("Channel size mismatch", data.size.toLong(), ch.size())
                for (offset in listOf(0, 1, 4095, 16 * 1024, 700 * 1024, data.size - 100)) {
                    for (len in listOf(1, 100, 64 * 1024, 600 * 1024)) {
                        val n = minOf(len, data.size - offset)
                        val buf = ByteBuffer.allocate(n)
                        assertEquals(n, ch.read(buf, offset.toLong()))
                        assertArrayEquals(
                            "Random read mismatch at $offset+$n",
                            data.copyOfRange(offset, offset + n),
                            buf.array()
                        )
                    }
                }
                assertEquals("Read beyond EOF", -1, ch.read(ByteBuffer.allocate(1), data.size.toLong()))
                ch.stream().use { assertArrayEquals("Channel stream mismatch", data, it.readBytes()) }
                ch.slice(1000, 5000).stream().use {
                    assertArrayEquals("Slice mismatch", data.copyOfRange(1000, 6000), it.readBytes())
                }
            }

            // Sequential access through openStream()
            zc.openStream(entry).use { assertArrayEquals("Stream mismatch", data, it.readBytes()) }
        }
    }

    @Test
    fun testZipChannelDeflated() {
        val random = testData(2 * 1024 * 1024, 4)
        val text = "Magisk ".repeat(100000).toByteArray()
        val zip = buildZip(
            ZipItem("random.bin", random, ZipEntry.DEFLATED),
            ZipItem("text.txt", text, ZipEntry.DEFLATED),
        )
        ZipChannel(ByteArrayChannel(zip)).use { zc ->
            for ((name, data) in listOf("random.bin" to random, "text.txt" to text)) {
                val entry = zc.getEntry(name)!!
                assertEquals("Uncompressed size mismatch", data.size.toLong(), entry.size)
                zc.openStream(entry).use {
                    assertArrayEquals("Decompressed $name mismatch", data, it.readBytes())
                }
                assertThrows("open() should reject compressed entries", IOException::class.java) {
                    zc.open(entry)
                }
            }
            // Text compresses well, make sure it is really compressed
            assertTrue(zc.getEntry("text.txt")!!.compressedSize < text.size / 10)
        }
    }

    @Test
    fun testZipChannelEmptyEntry() {
        val zip = buildZip(
            ZipItem("empty.stored", ByteArray(0), ZipEntry.STORED),
            ZipItem("empty.deflated", ByteArray(0), ZipEntry.DEFLATED),
        )
        ZipChannel(ByteArrayChannel(zip)).use { zc ->
            val stored = zc.getEntry("empty.stored")!!
            assertThrows(IOException::class.java) { zc.open(stored) }
            zc.openStream(stored).use { assertEquals(0, it.readBytes().size) }
            zc.openStream(zc.getEntry("empty.deflated")!!).use { assertEquals(0, it.readBytes().size) }
        }
    }

    @Test
    fun testZipChannelNested() {
        val boot = testData(512 * 1024, 5)
        val payload = testData(256 * 1024, 6)
        val inner = buildZip(
            ZipItem("init_boot.img", boot, ZipEntry.DEFLATED),
            ZipItem("payload.bin", payload, ZipEntry.STORED),
        )
        val outer = buildZip(
            ZipItem("README", "readme".toByteArray(), ZipEntry.DEFLATED),
            ZipItem("device/image-device-1234.zip", inner, ZipEntry.STORED),
        )
        ZipChannel(ByteArrayChannel(outer)).use { zc ->
            val innerEntry = zc.find { it.name.endsWith(".zip") }!!
            zc.open(innerEntry).use { innerChannel ->
                ZipChannel(innerChannel).use { izc ->
                    assertEquals(listOf("init_boot.img", "payload.bin"), izc.entries.map { it.name })
                    izc.openStream(izc.getEntry("init_boot.img")!!).use {
                        assertArrayEquals("Nested deflated entry mismatch", boot, it.readBytes())
                    }
                    izc.open(izc.getEntry("payload.bin")!!).use { ch ->
                        val buf = ByteBuffer.allocate(1000)
                        ch.read(buf, 5000)
                        assertArrayEquals(
                            "Nested stored entry mismatch",
                            payload.copyOfRange(5000, 6000),
                            buf.array()
                        )
                    }
                }
                assertTrue("Inner ZipChannel should not close its source", innerChannel.isOpen)
            }
        }
    }

    @Test
    fun testZipChannelInvalid() {
        assertThrows(IOException::class.java) {
            ZipChannel(ByteArrayChannel(testData(4096, 7)))
        }
    }

    private class ZipItem(val name: String, val data: ByteArray, val method: Int)

    private fun buildZip(vararg items: ZipItem): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (item in items) {
                val entry = ZipEntry(item.name)
                entry.method = item.method
                if (item.method == ZipEntry.STORED) {
                    // STORED entries require size and CRC to be set beforehand
                    entry.size = item.data.size.toLong()
                    entry.compressedSize = item.data.size.toLong()
                    entry.crc = CRC32().apply { update(item.data) }.value
                }
                zip.putNextEntry(entry)
                zip.write(item.data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun testData(size: Int, seed: Long) = ByteArray(size).also { Random(seed).nextBytes(it) }

    // An in-memory DataChannel
    private class ByteArrayChannel(
        private val data: ByteArray,
        startOffset: Long = 0,
        size: Long = data.size.toLong(),
    ) : DataChannel(startOffset, size) {
        override fun slice(offset: Long, sliceSize: Long): DataChannel {
            require(offset >= 0 && sliceSize >= 0 && offset + sliceSize <= size)
            return ByteArrayChannel(data, startOffset + offset, sliceSize)
        }

        override fun stream(offset: Long, sliceSize: Long): InputStream {
            val len = minOf(offset + sliceSize, size) - offset
            return ByteArrayInputStream(data, (startOffset + offset).toInt(), len.toInt())
        }
    }

    @Test
    fun classifyNestedFactoryImageAndPreferInitBoot() {
        val init = testData(8192, 42)
        val inner = buildZip(
            ZipItem("boot.img", testData(8192, 3), ZipEntry.STORED),
            ZipItem("folder/init_boot.img", init, ZipEntry.DEFLATED)
        )
        val factory = buildZip(ZipItem("device/image-model.zip", inner, ZipEntry.STORED))
        PatchFileClassifier(ByteArrayChannel(factory)).use {
            assertEquals(PatchFileClassifier.Type.BootZip, it.type)
            assertEquals("device/image-model.zip/folder/init_boot.img", it.entryPath)
            assertArrayEquals(init, it.openStream().use { input -> input.readBytes() })
        }
    }

    @Test
    fun rejectsEquallyPreferredFactoryCandidatesInEitherOrder() {
        val first = testData(8192, 1)
        val second = testData(8192, 2)
        val inner = buildZip(ZipItem("boot.img", first, ZipEntry.STORED))
        for ((a, b) in listOf(
            ZipItem("one/init_boot.img", first, ZipEntry.STORED) to
                ZipItem("two/init_boot.img", second, ZipEntry.DEFLATED),
            ZipItem("boot.img", first, ZipEntry.DEFLATED) to
                ZipItem("other/boot.img", second, ZipEntry.STORED),
            ZipItem("one/image-model.zip", inner, ZipEntry.STORED) to
                ZipItem("two/image-model.zip", inner, ZipEntry.STORED)
        )) {
            for (zip in listOf(buildZip(a, b), buildZip(b, a))) {
                assertThrows(IOException::class.java) { PatchFileClassifier(ByteArrayChannel(zip)) }
            }
        }
    }

    @Test
    fun rejectsDuplicateOtaNamesInLocalAndCentralHeaders() {
        val payload = ZipItem("payload.bin", testData(2048, 2), ZipEntry.STORED)
        val duplicate = ZipItem("payload.bak", testData(2048, 3), ZipEntry.STORED)
        // ZipOutputStream rejects duplicate names, so change both headers without shifting offsets.
        fun rename(zip: ByteArray, old: String, new: String) =
            zip.toString(Charsets.ISO_8859_1).replace(old, new).toByteArray(Charsets.ISO_8859_1)
        for (zip in listOf(buildZip(payload, duplicate), buildZip(duplicate, payload))) {
            val ambiguous = rename(zip, "payload.bak", "payload.bin")
            assertThrows(IOException::class.java) { PatchFileClassifier(ByteArrayChannel(ambiguous)) }
        }
        val name = "META-INF/com/android/metadata"
        val archive = buildZip(payload, ZipItem(name, byteArrayOf(1), ZipEntry.STORED),
            ZipItem("META-INF/com/android/metadatb", byteArrayOf(2), ZipEntry.STORED))
        val ambiguous = rename(archive, "META-INF/com/android/metadatb", name)
        PatchFileClassifier(ByteArrayChannel(ambiguous)).use { file ->
            assertThrows(IOException::class.java) { file.otaMetadata() }
        }
    }

    @Test
    fun classifiesRawPayloadTarAndRecoveryImages() {
        for ((type, offset, magic) in listOf(
            Triple(PatchFileClassifier.Type.RawFile, 0, "ANDROID!"),
            Triple(PatchFileClassifier.Type.PayloadBin, 0, "CrAU"),
            Triple(PatchFileClassifier.Type.Tar, 257, "ustar"),
            Triple(PatchFileClassifier.Type.RecoveryGpt, 512, "EFI PART"),
        )) {
            val image = ByteArray(2048)
            magic.toByteArray().copyInto(image, offset)
            PatchFileClassifier(ByteArrayChannel(image)).use {
                assertEquals(type, it.type)
                assertEquals(image.size.toLong(), it.rawSize)
                assertArrayEquals(image, it.openStream().use { input -> input.readBytes() })
            }
        }
    }

    @Test
    fun rejectsNestedArchivesBeyondTheLimitAndCompressedRandomAccess() {
        var zip = buildZip(ZipItem("boot.img", testData(2048, 13), ZipEntry.STORED))
        repeat(4) { zip = buildZip(ZipItem("image-test.zip", zip, ZipEntry.STORED)) }
        assertThrows(IOException::class.java) { PatchFileClassifier(ByteArrayChannel(zip)) }
        val ota = buildZip(ZipItem("payload.bin", testData(2048, 4), ZipEntry.DEFLATED))
        PatchFileClassifier(ByteArrayChannel(ota)).use { file ->
            assertEquals(PatchFileClassifier.Type.PayloadBin, file.type)
            assertThrows(IOException::class.java) { file.openChannel() }
        }
    }

    @Test
    fun recoveryArchiveRequiresOneRecognizedImage() {
        val data = testData(8192, 7)
        val disk = ZipItem("android-desktop_signed_recovery_image.bin", data, ZipEntry.DEFLATED)
        val nested = ZipItem("folder/recovery_image.bin", data, ZipEntry.STORED)
        for (item in listOf(disk, nested)) {
            PatchFileClassifier(ByteArrayChannel(buildZip(item))).use { file ->
                assertEquals(PatchFileClassifier.Type.RecoveryGpt, file.type)
                assertArrayEquals(data, file.openStream().use { it.readBytes() })
            }
        }
        for (input in listOf(
            buildZip(disk, nested), buildZip(nested, disk),
            buildZip(ZipItem("notrecovery_image.bin", data, ZipEntry.STORED))
        )) {
            assertThrows(IOException::class.java) { PatchFileClassifier(ByteArrayChannel(input)) }
        }
    }

    @Test
    fun rejectsTruncatedOrDamagedEntries() {
        val source = buildZip(ZipItem("boot.img", testData(8192, 9), ZipEntry.STORED))
        source[100] = (source[100].toInt() xor 1).toByte()
        assertThrows(IOException::class.java) {
            PatchFileClassifier(ByteArrayChannel(source)).use { file ->
                file.openStream().use { it.readBytes() }
            }
        }
        assertThrows(IOException::class.java) { PatchFileClassifier(ByteArrayChannel(source.copyOf(512))) }
    }
}
