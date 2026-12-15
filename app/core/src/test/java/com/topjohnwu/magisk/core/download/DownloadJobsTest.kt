package com.topjohnwu.magisk.core.download

import com.topjohnwu.magisk.core.Const
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadJobsTest {
    @Test
    fun aColdProcessSkipsTransfersStillOwnedByAndroid() {
        val scheduled = mutableSetOf(Const.ID.DOWNLOAD_JOB_ID, Const.ID.CHECK_UPDATE_JOB_ID)
        val first = DownloadJobIds()
        repeat(2) { assertTrue(first.schedule(scheduled::contains, scheduled::add)) }
        val restarted = DownloadJobIds()
        assertTrue(restarted.schedule(scheduled::contains, scheduled::add))
        assertEquals(5, scheduled.size)
        assertEquals(3, scheduled.count { it >= DownloadJobIds.FIRST })
    }

    @Test
    fun rejectionDoesNotReplaceTheRunningTransferOrRetryInTheBackground() {
        val ids = DownloadJobIds()
        val running = mutableSetOf<Int>()
        assertTrue(ids.schedule(running::contains, running::add))
        var attempts = 0
        assertFalse(ids.schedule(running::contains) { id ->
            attempts++
            assertFalse(id in running)
            false
        })
        assertEquals(1, attempts)
        assertEquals(1, running.size)
        assertTrue(ids.schedule(running::contains, running::add))
        assertEquals(2, running.size)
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
