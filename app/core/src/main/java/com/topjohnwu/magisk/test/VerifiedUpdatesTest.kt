package com.topjohnwu.magisk.test

import android.app.job.JobScheduler
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.JobService
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.core.repository.UpdateCache
import com.topjohnwu.magisk.core.repository.VerifiedUpdates
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URL

@Keep
@RunWith(AndroidJUnit4::class)
class VerifiedUpdatesTest {
    @Test fun backgroundChecksStayScheduledAcrossBootUntilDisabled() {
        val scheduler = checkNotNull(AppContext.getSystemService(JobScheduler::class.java))
        val original = Config.checkUpdate
        fun scheduled() = scheduler.allPendingJobs.find { it.id == Const.ID.CHECK_UPDATE_JOB_ID }
        try {
            Config.checkUpdate = true
            JobService.schedule(AppContext)
            assertEquals(true, scheduled()?.isPersisted)
            Config.checkUpdate = false
            assertNull(scheduled())
        } finally {
            Config.checkUpdate = original
        }
    }

    @Test fun channelSwitchDuringLookupKeepsTheNewSelection() = runBlocking {
        val cache = UpdateCache()
        val beta = CompletableDeferred<UpdateInfo>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            cache.fetch(false) { beta.await() }
        }

        cache.clear()
        val stable = UpdateInfo(channel = "stable", expiresAt = Long.MAX_VALUE)
        assertSame(stable, cache.fetch(false) { stable })
        beta.complete(stable.copy(channel = "beta"))
        assertSame(stable, pending.await())
        assertSame(stable, cache.current)
    }

    @Test fun simultaneousReadersShareSuccessAndRejectionButAllowRetry() = runBlocking {
        val valid = UpdateInfo(versionCode = 31026, expiresAt = Long.MAX_VALUE)
        for (response in listOf(valid, null)) {
            val cache = UpdateCache()
            val pending = CompletableDeferred<UpdateInfo?>()
            var calls = 0
            val readers = List(3) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    cache.fetch(false) {
                        calls++
                        pending.await()
                    }
                }
            }
            pending.complete(response)
            for (reader in readers) assertSame(response, reader.await())
            assertEquals(1, calls)
            assertSame(response, cache.current)
            assertSame(valid, cache.fetch(false) {
                calls++
                valid
            })
            assertEquals(if (response == null) 2 else 1, calls)
        }
    }

    @Test fun cancelledLookupReleasesReadersAndForcedChecksStillFetch() = runBlocking {
        val cache = UpdateCache()
        val pending = CompletableDeferred<UpdateInfo?>()
        val owner = async(start = CoroutineStart.UNDISPATCHED) { cache.fetch(false) { pending.await() } }
        val next = UpdateInfo(versionCode = 31026, expiresAt = Long.MAX_VALUE)
        val reader = async(start = CoroutineStart.UNDISPATCHED) { cache.fetch(false) { next } }
        owner.cancel()
        owner.join()
        assertSame(next, reader.await())
        val newer = next.copy(versionCode = 31027)
        assertSame(newer, cache.fetch(true) { newer })
        assertSame(newer, cache.current)
    }

    @Test fun freshChecksSeeANewerReleaseAndDoNotNotifyFromCacheOnFailure() = runBlocking {
        val cache = UpdateCache()
        val previous = UpdateInfo(versionCode = 31024, expiresAt = Long.MAX_VALUE)
        val next = previous.copy(versionCode = 31025)
        cache.fetch(false) { previous }
        assertSame(previous, cache.fetch(false) { error("Unexpected cache miss") })
        assertSame(next, cache.fetch(true) { next })
        assertNull(cache.fetch(true) { null })
        assertSame(next, cache.current)

        cache.clear()
        cache.fetch(false) { next.copy(expiresAt = 1) }
        assertNull(cache.current)
        assertSame(next, cache.fetch(false) { next })
    }

    private fun checkResponseCleanup(consume: Boolean, interrupted: Boolean = false) {
        var cancellations = 0
        var closes = 0
        val body = object : ResponseBody() {
            private val content = object : ForwardingSource(Buffer().writeUtf8("test")) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (interrupted) throw InterruptedIOException("expected interruption")
                    return super.read(sink, byteCount)
                }

                override fun close() {
                    closes++
                    super.close()
                }
            }.buffer()

            override fun contentType(): MediaType? = null
            override fun contentLength() = 4L
            override fun source() = content
        }
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { cancellations++ }
        }).addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()
        val connection = VerifiedUpdates.Connection(URL("https://example.invalid/"), client)
        assertEquals(200, connection.responseCode)
        if (consume) {
            try {
                connection.inputStream.use { assertEquals("test", it.reader().readText()) }
                if (interrupted) fail("The read interruption must propagate")
            } catch (e: InterruptedIOException) {
                if (!interrupted) throw e
            }
        }
        connection.disconnect()
        connection.disconnect()
        assertEquals("The body must have one cleanup owner", 1, closes)
        assertEquals("A completed response must not cancel a pooled call", 0, cancellations)
    }

    @Test
    fun testConsumedResponseIsNotCancelled() = checkResponseCleanup(true)

    @Test
    fun testUnreadResponseIsClosedOnce() = checkResponseCleanup(false)

    @Test
    fun testInterruptedResponseIsClosedOnce() = checkResponseCleanup(true, true)

    @Test
    fun testFailedExecutionIsNotCancelledAgain() {
        var cancellations = 0
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { cancellations++ }
        }).addInterceptor { throw IOException("expected test failure") }.build()
        val connection = VerifiedUpdates.Connection(URL("https://example.invalid/"), client)
        try {
            connection.responseCode
            fail("The failed exchange must propagate its error")
        } catch (_: IOException) {
            connection.disconnect()
            connection.disconnect()
        }
        assertEquals(0, cancellations)
    }
}
