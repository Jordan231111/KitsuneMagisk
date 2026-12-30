package com.topjohnwu.magisk.core.repository

import com.topjohnwu.magisk.core.model.UpdateInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCacheTest {
    @Test
    fun queuedReadersShareTheFailureButNotTheNextAttempt() = runBlocking {
        val cache = UpdateCache()
        val pending = CompletableDeferred<Unit>()
        val error = java.io.IOException("offline")
        val rejected = mutableListOf<Exception>()
        var calls = 0
        val readers = List(3) {
            async(start = CoroutineStart.UNDISPATCHED) {
                cache.fetch(false, onFailure = { rejected.add(it) }) {
                    calls++
                    pending.await()
                    throw error
                }
            }
        }
        pending.complete(Unit)
        readers.forEach { assertNull(it.await()) }
        assertEquals(1, calls)
        assertEquals(listOf(error, error, error), rejected)
        val next = UpdateInfo(versionCode = 31034, expiresAt = Long.MAX_VALUE)
        assertSame(next, cache.fetch(false, onFailure = { throw it }) { next })
    }

    @Test
    fun aSlowHomeCheckCannotRetryOrReplaceTheNewChannel() = runBlocking {
        for (response in listOf(null, UpdateInfo(channel = "beta", expiresAt = Long.MAX_VALUE))) {
            val cache = UpdateCache()
            val original = cache.revision.value
            val held = CompletableDeferred<Unit>()
            var requests = 0
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                cache.fetch(false, original) {
                    requests++
                    held.await()
                    UpdateInfo(channel = "stable", expiresAt = Long.MAX_VALUE)
                }
            }
            cache.clear()
            val current = cache.revision.value
            assertTrue(current != original)
            val replacement = async(start = CoroutineStart.UNDISPATCHED) {
                cache.fetch(false, current) {
                    requests++
                    response
                }
            }
            assertTrue("Changing channels waited for the old feed", replacement.isCompleted)
            assertSame(response, replacement.await())
            held.complete(Unit)
            assertNull(pending.await())
            assertNull(cache.fetch(false, original) { error("Stale observer issued another request") })
            assertSame(response, cache.current)
            assertEquals(2, requests)
        }
    }
}
