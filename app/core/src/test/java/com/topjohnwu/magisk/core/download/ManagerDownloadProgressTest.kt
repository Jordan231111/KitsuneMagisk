package com.topjohnwu.magisk.core.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ManagerDownloadProgressTest {
    private val downloads = ManagerDownloadProgress()

    @Test
    fun byteCountersCannotOverflowOrFinishEarly() {
        assertEquals(0, transferPermille(12, -1))
        assertEquals(0, transferPermille(0, 0))
        assertEquals(500, transferPermille(3L shl 30, 6L shl 30))
        assertEquals(999, transferPermille(Long.MAX_VALUE - 1, Long.MAX_VALUE))
        assertEquals(1000, transferPermille(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(1000, transferPermille(3000, 2000))
    }

    @Test
    fun aNewObserverSeesCurrentProgressUntilVerificationEnds() = runBlocking {
        assertNull(downloads.percent.value)
        downloads.track(Job()) { report ->
            assertEquals(0, downloads.percent.value)
            report(1, 4)
            assertEquals(25, downloads.percent.first())
            report(4, 4)
            assertEquals(100, downloads.percent.value)
        }
        assertNull(downloads.percent.value)
    }

    @Test
    fun failuresAndCancellationClearProgressAndPropagate() {
        for (failure in listOf(IOException("invalid signature"), CancellationException())) {
            val thrown = assertThrows(failure.javaClass) {
                runBlocking {
                    downloads.track(Job()) { report ->
                        report(9, 10)
                        throw failure
                    }
                }
            }
            assertEquals(failure.message, thrown.message)
            assertNull(downloads.percent.value)
        }
    }

    @Test
    fun stoppedServiceCannotOverwriteANewerTransfer() = runBlocking {
        val stopped = Job()
        downloads.track(stopped) { old ->
            old(1, 2)
            downloads.track(Job()) { newer ->
                newer(1, 5)
                old(3, 4)
                assertEquals(20, downloads.percent.value)
                stopped.cancel()
                downloads.cancel(stopped)
                old(4, 4)
                assertEquals(20, downloads.percent.value)
            }
            assertNull(downloads.percent.value)
        }
        assertNull(downloads.percent.value)
    }

    @Test
    fun finishingTheNewestTransferRevealsTheRemainingOne() = runBlocking {
        val owner = Job()
        downloads.track(owner) { first ->
            downloads.track(owner) { second ->
                first(3, 4)
                second(2, 5)
                assertEquals(40, downloads.percent.value)
            }
            assertEquals(75, downloads.percent.value)
            owner.cancel()
            downloads.cancel(owner)
            assertNull(downloads.percent.value)
        }
    }
}
