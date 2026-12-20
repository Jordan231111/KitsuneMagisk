package com.topjohnwu.magisk.core

import com.topjohnwu.magisk.core.download.DownloadSessions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class TransferLifecycleTest {
    private class MainQueue : CoroutineDispatcher() {
        private val callbacks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            callbacks.addLast(block)
        }

        fun drain() {
            while (callbacks.isNotEmpty()) callbacks.removeFirst().run()
        }
    }

    @Test
    fun periodicCompletionBelongsOnlyToTheCurrentExecution() {
        val checks = DownloadSessions<Job> { it.cancel() }
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val main = MainQueue()
        val id = Const.ID.CHECK_UPDATE_JOB_ID
        val finished = mutableListOf<String>()
        try {
            checks.startPeriodicCheck(id, scope, main, { finished.add("stopped") }) {}
            checks.stop(id)
            main.drain()
            assertTrue(finished.isEmpty())

            checks.startPeriodicCheck(id, scope, main, { finished.add("replaced") }) {}
            checks.startPeriodicCheck(id, scope, main, { finished.add("current") }) {}
            assertTrue(finished.isEmpty())
            main.drain()
            assertEquals(listOf("current"), finished)

            checks.startPeriodicCheck(id, scope, main, { finished.add("destroyed") }) {}
            checks.stopAll()
            main.drain()
            assertEquals(listOf("current"), finished)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stoppingAnActivePeriodicCheckCancelsWorkWithoutFinishingTheJob() {
        val checks = DownloadSessions<Job> { it.cancel() }
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val main = MainQueue()
        val id = Const.ID.CHECK_UPDATE_JOB_ID
        var cancelled = false
        var finished = false
        try {
            checks.startPeriodicCheck(id, scope, main, { finished = true }) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            checks.stop(id)
            main.drain()
            assertTrue(cancelled)
            assertEquals(false, finished)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun earlierCompletionAndRejectedStartsCannotStopANewerTransfer() {
        var active = 0
        val stopped = mutableListOf<Int>()
        var detached = 0
        val transfers = ForegroundTransfers({ active == 0 }, stopped::add) { detached++ }
        transfers.start(1) { active++; true }
        active-- // completion queued by the first worker
        transfers.start(2) { active++; true }
        transfers.finishIfIdle()
        transfers.start(3) { false } // duplicate
        assertThrows(SecurityException::class.java) {
            transfers.start(4) { throw SecurityException("notification denied") }
        }
        assertTrue(stopped.isEmpty())
        assertEquals(0, detached)
        active--
        transfers.finishIfIdle()
        transfers.finishIfIdle()
        assertEquals(listOf(4), stopped)
        assertEquals(1, detached)
    }

    @Test
    fun invalidOrFailedFirstStartStopsOnlyIfAndroidAcceptsItsId() {
        val stopped = mutableListOf<Int>()
        var detached = 0
        val transfers = ForegroundTransfers({ true }, { id ->
            stopped.add(id)
            id != 1 // another start has already been requested but has not arrived
        }) { detached++ }
        transfers.start(1) { false }
        assertEquals(0, detached)
        assertThrows(IllegalStateException::class.java) {
            transfers.start(2) { throw IllegalStateException("cannot attach") }
        }
        assertEquals(listOf(1, 2), stopped)
        assertEquals(1, detached)
        transfers.start(3) { false }
        assertEquals(listOf(1, 2, 3), stopped)
        assertEquals(2, detached)
        transfers.start(4) { true }
        transfers.clear()
        transfers.finishIfIdle()
        assertEquals(listOf(1, 2, 3), stopped)
        assertEquals(2, detached)
    }
}
