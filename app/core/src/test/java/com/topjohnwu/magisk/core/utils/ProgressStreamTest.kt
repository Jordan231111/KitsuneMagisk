package com.topjohnwu.magisk.core.utils

import com.topjohnwu.magisk.core.tasks.copyProviderInput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class ProgressStreamTest {
    @Test
    fun transferRatesUseIndependentClocksAndExpireWhenIdle() {
        val mib = 1_048_576L
        val read = TransferMeter(100)
        val written = TransferMeter(2100)
        read.update(2 * mib, 1100)
        read.update(6 * mib, 2100)
        written.update(mib, 2600)
        assertEquals(2.6, read.rate(2600), 0.00001)
        assertEquals(2.0, written.rate(2600), 0.00001)
        assertEquals(false, read.update(6 * mib, 4000))
        assertEquals(0.0, read.rate(4101), 0.0)
        assertEquals(2.0, written.rate(4101), 0.0)
        read.update(7 * mib, 6100)
        assertEquals(0.25, read.rate(6100), 0.00001)
        read.update(8 * mib, 7100)
        assertEquals(0.475, read.rate(7100), 0.00001)
    }

    @Test
    fun unknownSizeProviderCountsOnlyBytesCopiedAcrossAnIdlePoll() = runBlocking {
        val content = ByteArray(1_048_579) { (it * 23).toByte() }
        val target = ByteArrayOutputStream()
        var read = 0L
        var written = 0L
        var polls = 0
        ProgressInputStream(content.inputStream()) { read = it }.use { input ->
            ProgressOutputStream(target) { written = it }.use { output ->
                copyProviderInput(input, output) { ++polls != 2 }
            }
        }
        assertEquals(4, polls)
        assertEquals(content.size.toLong(), read)
        assertEquals(read, written)
        assertArrayEquals(content, target.toByteArray())
    }

    @Test
    fun callbacksInOneTickAndShortFinalReadsDoNotLoseBytes() {
        val meter = TransferMeter(100)
        meter.update(2_147_483_648L, 100)
        assertEquals(0.0, meter.rate(100), 0.0)
        meter.update(4_294_967_296L, 1100)
        assertEquals(4096.0, meter.rate(1100), 0.00001)
        meter.update(4_294_967_303L, 1100)
        assertEquals(4_294_967_303L, meter.bytes)
        meter.update(4_294_967_300L, 1200)
        assertEquals(0.0, meter.rate(1200), 0.0)
        meter.update(0, 1300)
        assertEquals(0.0, meter.rate(1300), 0.0)
    }

    @Test
    fun readsAndSkipsCountExactlyOnce() {
        val samples = mutableListOf<Long>()
        val stream = ProgressInputStream(byteArrayOf(1, 2, 3, 4).inputStream()) { samples.add(it) }
        stream.use {
            assertEquals(1, it.read())
            assertEquals(1L, it.skip(1))
            assertEquals(2, it.read(ByteArray(5)))
            assertEquals(-1, it.read())
        }
        stream.close()
        assertEquals(4L, samples.last())
    }

    @Test
    fun allWriteOverloadsCountActualBytes() {
        val output = ByteArrayOutputStream()
        val samples = mutableListOf<Long>()
        ProgressOutputStream(output) { samples.add(it) }.use {
            it.write(1)
            it.write(byteArrayOf(2, 3))
            it.write(byteArrayOf(0, 4, 5), 1, 2)
        }
        assertEquals(5L, samples.last())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), output.toByteArray())
    }
}
