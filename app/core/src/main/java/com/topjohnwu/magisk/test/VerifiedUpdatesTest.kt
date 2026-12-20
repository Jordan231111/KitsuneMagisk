package com.topjohnwu.magisk.test

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.os.Build
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.JobService
import com.topjohnwu.magisk.core.download.DownloadEngine
import com.topjohnwu.magisk.core.download.Subject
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
    @Test fun networkAndPersistentUpdateJobPermissionsArePresent() {
        for (permission in listOf(
            android.Manifest.permission.ACCESS_NETWORK_STATE,
            android.Manifest.permission.RECEIVE_BOOT_COMPLETED
        )) {
            assertEquals(permission, android.content.pm.PackageManager.PERMISSION_GRANTED,
                AppContext.checkSelfPermission(permission))
        }
    }

    @Test fun rejectedUpdateCheckCanRetryWithoutReplacingAnExistingJob() {
        var attempts = 0
        var submitted: JobInfo? = null
        assertEquals(false, JobService.ensureUpdateCheck(AppContext, null) {
            assertEquals(Const.ID.CHECK_UPDATE_JOB_ID, it.id)
            attempts++
            JobScheduler.RESULT_FAILURE
        })
        assertEquals(true, JobService.ensureUpdateCheck(AppContext, null) {
            attempts++
            submitted = it
            JobScheduler.RESULT_SUCCESS
        })
        assertEquals(true, JobService.ensureUpdateCheck(AppContext, checkNotNull(submitted)) {
            error("A current periodic check must not be replaced")
        })
        assertEquals(2, attempts)
    }

    @Test fun backgroundChecksStayScheduledAcrossBootUntilDisabled() {
        val scheduler = checkNotNull(AppContext.getSystemService(JobScheduler::class.java))
        val original = Config.checkUpdate
        fun scheduled() = scheduler.allPendingJobs.find { it.id == Const.ID.CHECK_UPDATE_JOB_ID }
        try {
            Config.checkUpdate = true
            JobService.schedule(AppContext)
            assertEquals(true, scheduled()?.isPersisted)
            if (Build.VERSION.SDK_INT >= 34) checkTransferJobs()
            Config.checkUpdate = false
            assertNull(scheduled())
        } finally {
            Config.checkUpdate = original
        }
    }

    @RequiresApi(34)
    private fun checkTransferJobs() {
        // Build real Android jobs without submitting synthetic downloads to the OS.
        val jobs = mutableMapOf<Int, JobInfo>()
        for (code in 101..102) {
            // A process-local notification counter can repeat after process death.
            val subject = Subject.App(UpdateInfo(versionCode = code), Const.ID.CHECK_UPDATE_JOB_ID)
            assertEquals(true, DownloadEngine.scheduleJob(AppContext, subject, jobs::containsKey) { info ->
                assertEquals(true, info.isUserInitiated)
                assertEquals(false, info.isPersisted)
                assertEquals(false, info.id == Const.ID.CHECK_UPDATE_JOB_ID)
                assertNull(jobs.put(info.id, info))
                JobScheduler.RESULT_SUCCESS
            })
        }
        assertEquals(listOf(101, 102), jobs.values.map {
            it.transientExtras.getParcelable(DownloadEngine.SUBJECT_KEY, Subject.App::class.java)
                ?.json?.versionCode
        })
        val rejected = Subject.App(UpdateInfo(versionCode = 103))
        assertEquals(false, DownloadEngine.scheduleJob(AppContext, rejected, jobs::containsKey) {
            JobScheduler.RESULT_FAILURE
        })
        assertEquals(2, jobs.size)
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
