package com.topjohnwu.magisk.core.utils

import com.topjohnwu.magisk.core.tasks.MagiskInstallImpl.TransferProgress
import com.topjohnwu.magisk.core.tasks.copyProviderInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class ProgressStreamTest {
    @Test
    fun displayedRatesMatchIndependentFileSizesAndDurations() = runBlocking {
        val source = File.createTempFile("transfer-source", ".img")
        val target = File.createTempFile("transfer-target", ".img")
        val console = mutableListOf<String>()
        var clock = 0L
        val block = ByteArray(1024 * 1024) { (it * 13).toByte() }
        val progress = TransferProgress(block.size * 2L, console, this, { clock })
        try {
            source.outputStream().use { it.write(block); it.write(block) }
            progress.input(source.inputStream()).use { input ->
                progress.output(target.outputStream()).use { output ->
                    assertEquals(source.length(), input.copyTo(output))
                    clock = 1000
                }
                clock = 2000
            }
            assertEquals(source.length(), target.length())
            val read = "\rRead : %.2f MiB · %.2f MiB/s (%.1f%%)".format(2.0, 1.0, 100.0)
            val write = "\nWrite: %.2f MiB · %.2f MiB/s".format(2.0, 2.0)
            assertEquals(read + write, console.last())
        } finally {
            progress.stopRefresh()
            source.delete()
            target.delete()
        }
    }

    @Test
    fun blockedTransferRefreshesEachRateOnceWithoutAnotherByte() {
        val console = mutableListOf<String>()
        val waits = mutableListOf<Long>()
        val mib = 1_048_576L
        var now = 0L
        runBlocking {
            val progress = TransferProgress(0, console, this, { now }) { interval ->
                check(waits.size < 2) { "Timer kept polling after both rates expired" }
                waits.add(interval)
                now += interval
            }
            val output = progress.output(ByteArrayOutputStream())
            now = 1000
            progress.payloadRead(mib, 4 * mib)
            now = 1500
            output.progressEmitter(3 * mib)
            // No further callbacks while both streams are blocked.
        }
        assertEquals(listOf(1501L, 500L), waits)
        val read = "\rRead : %.2f MiB · %.2f MiB/s (%.1f%%)".format(1.0, 0.0, 25.0)
        assertEquals(4, console.size)
        assertEquals(read + "\nWrite: %.2f MiB · %.2f MiB/s".format(3.0, 2.0), console[2])
        assertEquals(read + "\nWrite: %.2f MiB · %.2f MiB/s".format(3.0, 0.0), console[3])
    }

    @Test
    fun stoppingRefreshPreventsLateProgressOverTheNextPhase() {
        val console = mutableListOf<String>()
        var now = 0L
        runBlocking {
            val armed = CompletableDeferred<Unit>()
            val wake = CompletableDeferred<Unit>()
            val progress = TransferProgress(0, console, this, { now }) {
                armed.complete(Unit)
                wake.await()
            }
            now = 1000
            progress.payloadRead(1_048_576, 2_097_152)
            withTimeout(5000) { armed.await() }
            progress.stopRefresh()
            console.add("Next phase")
            now = 4000
            wake.complete(Unit)
        }
        assertEquals(2, console.size)
        assertEquals("Next phase", console.last())
    }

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
