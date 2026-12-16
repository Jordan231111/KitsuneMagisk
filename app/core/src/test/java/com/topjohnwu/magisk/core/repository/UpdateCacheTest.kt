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
