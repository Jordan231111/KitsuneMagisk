package com.topjohnwu.magisk.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class PolicyRemovalTest {
    private val finishes = AtomicInteger()
    private val failures = mutableListOf<Exception>()

    private fun receive(timeoutMillis: Long = 5_000L, delete: suspend () -> Unit) =
        removePolicyForBroadcast(
            delete = delete,
            finish = { finishes.incrementAndGet() },
            reportFailure = { failures.add(it) },
            timeoutMillis = timeoutMillis,
        )

    @Test
    fun delayedRemovalKeepsBroadcastUntilConfirmation() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val confirmed = CompletableDeferred<Unit>()
        val job = receive {
            entered.complete(Unit)
            confirmed.await()
        }
        try {
            withTimeout(5_000) { entered.await() }
            assertEquals(0, finishes.get())
            assertFalse(job.isCompleted)
        } finally {
            confirmed.complete(Unit)
        }
        withTimeout(5_000) { job.join() }
        assertEquals(1, finishes.get())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun failedRemovalReportsOnceAndFinishes() = runBlocking {
        val failure = IOException("Unable to confirm deletion")
        val job = receive { throw failure }
        withTimeout(5_000) { job.join() }
        assertFalse(job.isCancelled)
        val reported = failures.single()
        assertEquals(IOException::class.java, reported.javaClass)
        assertEquals(failure.message, reported.message)
        // Coroutine stack-trace recovery may wrap the original IOException.
        assertTrue(reported === failure || reported.cause === failure)
        assertEquals(1, finishes.get())
    }

    @Test
    fun timeoutFinishesWithoutWaitingForAnUnresponsiveWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val job = receive(timeoutMillis = 1_000) {
            withContext(NonCancellable) {
                entered.complete(Unit)
                release.await()
                returned.complete(Unit)
            }
        }
        try {
            withTimeout(5_000) {
                entered.await()
                job.join()
            }
            assertFalse(returned.isCompleted)
            assertEquals(1, finishes.get())
            assertTrue(failures.single() is TimeoutException)
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { returned.await() }
        assertEquals(1, finishes.get())
        assertEquals(1, failures.size)
    }
}
