package com.topjohnwu.magisk.core.download

import com.topjohnwu.magisk.core.Const
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DownloadJobsTest {
    @Test
    fun aColdProcessSkipsTransfersStillOwnedByAndroid() {
        val scheduled = mutableSetOf(Const.ID.DOWNLOAD_JOB_ID, Const.ID.CHECK_UPDATE_JOB_ID)
        val first = DownloadJobIds()
        repeat(2) { assertTrue(first.schedule(null, scheduled::contains, scheduled::add)) }
        val restarted = DownloadJobIds()
        assertTrue(restarted.schedule(null, scheduled::contains, scheduled::add))
        assertEquals(5, scheduled.size)
        assertEquals(3, scheduled.count { it >= DownloadJobIds.FIRST })
    }

    @Test
    fun rejectionDoesNotReplaceTheRunningTransferOrRetryInTheBackground() {
        val ids = DownloadJobIds()
        val running = mutableSetOf<Int>()
        assertTrue(ids.schedule(null, running::contains, running::add))
        var attempts = 0
        assertFalse(ids.schedule(null, running::contains) { id ->
            attempts++
            assertFalse(id in running)
            false
        })
        assertEquals(1, attempts)
        assertEquals(1, running.size)
        assertTrue(ids.schedule(null, running::contains, running::add))
        assertEquals(2, running.size)
    }

    @Test
    fun repeatedManagerRequestSharesTheJobWhileModulesRemainIndependent() {
        val ids = DownloadJobIds()
        val pending = mutableSetOf<Int>()
        fun enqueue(version: Int?) =
            ids.schedule(version, pending::contains, pending::add)

        assertTrue(enqueue(42))
        val scheduled = pending.single()
        assertTrue(enqueue(42))
        assertEquals(setOf(scheduled), pending)
        val owner = Job()
        pending.clear()
        assertTrue(ids.begin(42, scheduled, owner))
        assertTrue(enqueue(42))
        assertTrue(pending.isEmpty())
        assertFalse(ids.begin(42, null, Job()))
        assertFalse(ids.begin(42, null, owner))
        assertTrue(enqueue(null))
        assertTrue(enqueue(null))
        assertTrue(enqueue(43))
        assertEquals(3, pending.size)
        ids.finish(42, owner)
        assertTrue(enqueue(42))
        assertEquals(4, pending.size)
    }

    @Test
    fun concurrentManagerStartsHaveOnlyOneOwner() {
        val ids = DownloadJobIds()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val claims = List(2) {
                pool.submit<Boolean> {
                    assertTrue(start.await(5, TimeUnit.SECONDS))
                    ids.begin(42, null, Job())
                }
            }
            start.countDown()
            assertEquals(1, claims.count { it.get(5, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun droppedOrRejectedManagerJobDoesNotBlockRetry() {
        val ids = DownloadJobIds()
        val pending = mutableSetOf<Int>()
        assertTrue(ids.schedule(42, pending::contains, pending::add))
        val dropped = pending.single()
        pending.clear()
        assertFalse(ids.schedule(42, pending::contains) { false })
        assertTrue(ids.schedule(42, pending::contains, pending::add))
        assertTrue(dropped != pending.single())
    }

    @Test
    fun cancelledManagerCannotReleaseTheRetryWhileItsReadIsStillBlocked() {
        val ids = DownloadJobIds()
        val stopped = Job()
        val retry = Job()
        assertTrue(ids.begin(42, null, stopped))
        stopped.cancel()
        assertFalse(ids.begin(42, null, stopped))
        assertTrue(ids.begin(42, null, retry))
        ids.cancel(stopped)
        ids.finish(42, stopped)
        assertTrue(ids.isRunning(42))
        assertFalse(ids.begin(42, null, Job()))
        ids.finish(42, retry)
        assertFalse(ids.isRunning(42))
    }

    @Test
    fun attachFailureReleasesOnlyTheAffectedVersion() {
        val ids = DownloadJobIds()
        val service = Job()
        assertTrue(ids.begin(42, null, service))
        assertTrue(ids.begin(43, null, service))
        ids.finish(43, service)
        assertTrue(ids.isRunning(42))
        assertTrue(ids.begin(43, null, service))
        ids.cancel(service)
        assertFalse(ids.isRunning(42))
        assertFalse(ids.isRunning(43))
    }

    @Test
    fun stoppedWorkersCannotFinishLaterExecutionsOrCancelOtherJobs() {
        val stopped = mutableListOf<Any>()
        val sessions = DownloadSessions<Any> { stopped.add(it) }
        val first = Any()
        val second = Any()
        val replacement = Any()
        assertTrue(sessions.start(10, first))
        assertTrue(sessions.start(11, second))
        assertFalse(sessions.start(10, replacement))
        sessions.stop(10)
        sessions.stop(10)
        assertEquals(listOf(first), stopped)
        assertTrue(sessions.start(10, replacement))
        assertFalse(sessions.finish(10, first))
        assertTrue(sessions.finish(11, second))
        assertFalse(sessions.finish(11, second))
        sessions.stopAll()
        sessions.stopAll()
        assertEquals(listOf(first, replacement), stopped)
        assertFalse(sessions.finish(10, replacement))
    }
}
