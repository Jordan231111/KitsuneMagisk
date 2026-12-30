package com.topjohnwu.magisk.test

import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.annotation.Keep
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.update.UpdateClient
import com.topjohnwu.magisk.update.UpdateFiles
import com.topjohnwu.magisk.update.UpdateMetadata
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.repository.VerifiedUpdates
import com.topjohnwu.magisk.core.repository.fetchUpdateMetadata
import com.topjohnwu.magisk.core.repository.selectedUpdateChannel
import com.topjohnwu.magisk.core.download.copyManager
import com.topjohnwu.magisk.core.download.DownloadEngine
import com.topjohnwu.magisk.core.download.DownloadJobIds
import com.topjohnwu.magisk.core.download.DownloadSession
import com.topjohnwu.magisk.core.download.Subject
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.utils.APKInstall
import com.topjohnwu.magisk.view.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URL
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@Keep
@RunWith(AndroidJUnit4::class)
class UpdateServiceTest : BaseTest {
    private lateinit var root: File
    private lateinit var fixtures: File
    private lateinit var isolated: Context
    private lateinit var trust: Map<String, Any>
    private lateinit var metadata: UpdateMetadata
    private lateinit var now: AtomicLong

    private class Session(override val context: Context) : DownloadSession {
        val attached = AtomicInteger()
        val notificationId = AtomicInteger()
        val finished = CountDownLatch(1)
        override fun attachNotification(id: Int, builder: Notification.Builder) {
            notificationId.set(id)
            attached.incrementAndGet()
        }
        override fun onDownloadComplete() { finished.countDown() }
    }

    @Before
    fun prepare() {
        fixtures = File(InstrumentationRegistry.getArguments().getString("updateFixtures")
            ?: "/data/local/tmp/kitsune-update-fixtures")
        assertTrue("Generate and push the signed PR10 fixtures before testing", File(fixtures, "valid.json").isFile)
        root = File(appContext.cacheDir, "update-test-${UUID.randomUUID()}")
        assertTrue(root.mkdirs())
        isolated = object : ContextWrapper(appContext) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun createDeviceProtectedStorageContext(): Context = this
        }
        trust = UpdateMetadata.parse(File(fixtures, "trust.json").readText())
        val payload = JSONObject(String(android.util.Base64.decode(
            JSONObject(envelope("valid")).getString("payload"), android.util.Base64.NO_WRAP)))
        now = AtomicLong(payload.getLong("issued_at") + 1)
        metadata = client().accept(envelope("valid"), "beta")
    }

    @After
    fun cleanup() { if (::root.isInitialized) root.deleteRecursively() }

    private fun envelope(name: String) = File(fixtures, "$name.json").readText()

    private fun client(mode: String = "success", apk: String = "manager.apk", fresh: Boolean = false,
                       minimumCode: Int = 31001, onRequest: (URL) -> Unit = {}): UpdateClient {
        val context = if (!fresh) isolated else object : ContextWrapper(appContext) {
            private val location = File(root, UUID.randomUUID().toString())
            override fun getFilesDir() = location.apply { mkdirs() }
            override fun createDeviceProtectedStorageContext(): Context = this
        }
        val file = File(fixtures, apk)
        return UpdateClient(context, trust, trust["certificate_sha256"] as String, minimumCode, { url ->
            onRequest(url)
            object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode(): Int = when {
                    mode == "unavailable" -> 503
                    mode.startsWith("redirect") && url.host == "github.com" -> 302
                    else -> 200
                }
                override fun getHeaderField(name: String?): String? = if (name == "Location") when (mode) {
                    "redirect-http" -> "http://github.com/unsafe.apk"
                    "redirect-host" -> "https://untrusted.invalid/manager.apk"
                    "redirect-userinfo" -> "https://user:pass@release-assets.githubusercontent.com/manager.apk"
                    "redirect-loop" -> url.toString()
                    else -> "https://release-assets.githubusercontent.com/manager.apk?fixture=1"
                } else null
                override fun getContentEncoding(): String? = if (mode == "encoding") "gzip" else null
                override fun getContentLength(): Int = when (mode) {
                    "no-length" -> -1
                    "length" -> file.length().toInt() + 1
                    else -> file.length().toInt()
                }
                override fun getInputStream(): InputStream {
                    if (url.path.endsWith(".json")) {
                        val fixture = if (url.path.endsWith("/stable.json")) "stable-channel" else "valid"
                        return ByteArrayInputStream(envelope(fixture).toByteArray())
                    }
                    val input = FileInputStream(file)
                    if (mode == "extra") return SequenceInputStream(input, ByteArrayInputStream(byteArrayOf(1)))
                    return object : FilterInputStream(input) {
                        var count = 0
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            if (mode == "truncated" && count >= 65536) return -1
                            if (mode == "interrupted" && count >= 65536) throw IOException("injected interruption")
                            return super.read(buffer, offset, length).also { if (it > 0) count += it }
                        }
                    }
                }
            }
        }, { now.get() })
    }

    @Test fun legacyTlsRetryIsBoundToThePublishedOriginAndMissingAnchor() {
        val source = trust["metadata_base"] as String
        val expected = source + "beta.json"
        val missing = "Trust anchor for certification path not found."
        var reason = missing
        var failRetry = false
        var noRoute = false
        var mixed = false
        val requests = mutableListOf<String>()
        val retries = mutableListOf<String>()
        val transport = object : UpdateClient.Connections {
            override fun open(url: URL) = response(url, false)

            override fun openWithTls(url: URL, sockets: SSLSocketFactory, trust: X509TrustManager): HttpURLConnection {
                retries.add(url.toString())
                assertEquals("96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6",
                    UpdateMetadata.sha256(trust.acceptedIssuers.single().encoded))
                return response(url, true)
            }

            private fun response(url: URL, retry: Boolean): HttpURLConnection = object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode(): Int {
                    requests.add(url.toString())
                    if (retry && !failRetry) return 200
                    val handshake = SSLHandshakeException("fixture").apply {
                        initCause(CertPathValidatorException(reason))
                    }
                    if (!noRoute) throw handshake
                    throw SocketException("Network is unreachable").apply {
                        addSuppressed(handshake)
                        if (mixed) addSuppressed(SSLHandshakeException("Certificate expired"))
                    }
                }
                override fun getInputStream() = ByteArrayInputStream(envelope("valid").toByteArray())
            }
        }
        val update = UpdateClient(isolated, trust, trust["certificate_sha256"] as String,
            31001, transport) { now.get() }
        for (address in listOf(
            "https://raw.githubusercontent.com/another/repo/beta.json",
            "https://raw.githubusercontent.com.example.invalid/beta.json",
            "https://release-assets.githubusercontent.com/beta.json",
            "https://github.com/beta.json", "$expected?other=1"
        )) rejects { update.fetch(address, "beta") }
        reason = "Certificate expired"
        rejects { update.fetch(expected, "beta") }
        assertTrue(retries.isEmpty())
        reason = missing
        noRoute = true
        mixed = true
        rejects { update.fetch(expected, "beta") }
        assertTrue(retries.isEmpty())
        mixed = false
        if (Build.VERSION.SDK_INT in 23..24) {
            assertEquals(metadata.envelope, update.fetch(expected, "beta").envelope)
            assertEquals(listOf(expected), retries)
        } else {
            rejects { update.fetch(expected, "beta") }
            assertTrue(retries.isEmpty())
        }
        noRoute = false
        retries.clear()
        requests.clear()
        if (Build.VERSION.SDK_INT in 23..24) {
            assertEquals(metadata.envelope, update.fetch(expected, "beta").envelope)
            assertEquals(listOf(expected), retries)
            assertEquals(listOf(expected, expected), requests)
            requests.clear()
            failRetry = true
            rejects { update.fetch(expected, "beta") }
            assertEquals(listOf(expected, expected), requests)
        } else {
            rejects { update.fetch(expected, "beta") }
            assertTrue(retries.isEmpty())
            assertEquals(listOf(expected), requests)
        }
    }

    private fun rejects(block: () -> Unit) {
        try { block(); fail("Untrusted update was accepted") } catch (_: IOException) {}
    }

    private fun failedDownload(mode: String = "success", fixture: String = "valid", apk: String = "manager.apk") {
        val target = File(root, "manager.apk").apply { writeText("previous verified manager") }
        val client = client(mode, apk, fresh = true)
        val candidate = client.accept(envelope(fixture), "beta")
        rejects { client.download(candidate, target, null) }
        assertEquals("previous verified manager", target.readText())
        assertFalse(root.listFiles()!!.any { it.name.endsWith(".part") })
    }

    @Test fun validDownloadMatchesExactCandidate() {
        val target = File(root, "manager.apk")
        client().download(metadata, target, null)
        assertEquals(metadata.manager.sha256, UpdateFiles.digest(target))
        assertEquals(metadata.manager.size, target.length())
    }

    @Test fun explicitChannelWinsOverStaleViewPreferences() {
        val prefs = Config.prefs
        val key = Config.Key.RELEASE_CHANNEL
        val oldKey = "update_channel"
        val before = prefs.all
        try {
            prefs.edit(commit = true) {
                putInt(key, Config.Value.BETA_CHANNEL)
                putString(oldKey, "0")
            }
            Config.init(null)
            assertEquals(Config.Value.BETA_CHANNEL, Config.updateChannelIndex)
            assertFalse(prefs.contains(oldKey))
            Config.init(null)
            assertEquals(Config.Value.BETA_CHANNEL, prefs.getInt(key, -1))
            prefs.edit(commit = true) {
                remove(key)
                putString(oldKey, "3")
            }
            Config.init(null)
            assertEquals(Config.Value.BETA_CHANNEL, Config.updateChannelIndex)
            prefs.edit(commit = true) {
                putString(key, "invalid")
                putString(oldKey, "bad")
            }
            Config.init(null)
            assertFalse(prefs.contains(key))
            assertEquals(Config.Value.STABLE_CHANNEL, Config.updateChannelIndex)
        } finally {
            prefs.edit(commit = true) {
                for (name in listOf(key, oldKey)) {
                    when (val value = before[name]) {
                        is Int -> putInt(name, value)
                        is String -> putString(name, value)
                        else -> remove(name)
                    }
                }
            }
        }
    }

    @Test fun defaultManagerAndStubFetchTheSameVerifiedApk() {
        val prefs = Config.prefs
        val key = Config.Key.RELEASE_CHANNEL
        val previous = prefs.all[key] as Int?
        val previousUrl = prefs.getString(Config.Key.CUSTOM_CHANNEL, null)
        try {
            prefs.edit().remove(key).commit()
            val packagedTrust = UpdateMetadata.parse(UpdateMetadata.utf8(
                UpdateFiles.ownAsset(appContext, "update-trust.json", 16384)))
            val channel = packagedTrust["default_channel"] as String
            val index = when (channel) {
                "stable" -> Config.Value.STABLE_CHANNEL
                "beta" -> Config.Value.BETA_CHANNEL
                else -> error("Unsupported default channel: $channel")
            }
            assertEquals(Config.Value.DEFAULT_CHANNEL, Config.updateChannel)
            assertEquals(index, Config.updateChannelIndex)
            val requests = mutableListOf<String>()
            val manager = client(fresh = true) { requests += it.toString() }
            val candidate = fetchUpdateMetadata(manager)
            assertEquals(listOf(manager.metadataBase + "$channel.json"), requests)
            assertEquals(channel, candidate.channel)
            assertTrue(candidate.versionCode > 31001)
            assertFalse(prefs.contains(key))

            val stub = client(fresh = true) { requests += it.toString() }
            val bootstrap = stub.fetchDefault()
            assertEquals(manager.metadataBase + "$channel.json", requests.last())
            assertEquals(candidate.envelope, bootstrap.envelope)
            val target = File(root, "default-manager.apk")
            stub.download(bootstrap, target, null)
            assertEquals(candidate.manager.sha256, UpdateFiles.digest(target))

            Config.updateChannel = Config.Value.BETA_CHANNEL
            assertEquals(Config.Value.BETA_CHANNEL, Config.updateChannelIndex)
            val beta = fetchUpdateMetadata(manager)
            assertEquals("beta", beta.channel)
            assertEquals(manager.metadataBase + "beta.json", requests.last())

            // The selected channel can change while the output provider closes.
            // Reject the already downloaded APK before handing it to the installer.
            var closed = false
            rejects {
                runBlocking {
                    copyManager(target, candidate.manager.size, {
                        assertTrue(closed)
                        manager.accept(beta.envelope, selectedUpdateChannel(manager))
                    }) {
                        object : java.io.OutputStream() {
                            override fun write(b: Int) {}
                            override fun write(b: ByteArray, off: Int, len: Int) {}
                            override fun close() {
                                Config.updateChannel = Config.Value.STABLE_CHANNEL
                                closed = true
                            }
                        }
                    }
                }
            }
            assertTrue(closed)
            assertEquals(Config.Value.STABLE_CHANNEL, Config.updateChannelIndex)
            val stable = fetchUpdateMetadata(manager)
            assertEquals(manager.metadataBase + "stable.json", requests.last())
            rejects { manager.accept(beta.envelope, selectedUpdateChannel(manager)) }
            assertEquals("stable", manager.accept(stable.envelope, selectedUpdateChannel(manager)).channel)

            Config.updateChannel = Config.Value.CUSTOM_CHANNEL
            Config.customChannelUrl = "https://example.org/custom/beta.json"
            assertEquals(Config.Value.CUSTOM_CHANNEL, Config.updateChannelIndex)
            assertEquals("beta", fetchUpdateMetadata(manager).channel)
            assertEquals(Config.customChannelUrl, requests.last())
        } finally {
            prefs.edit().apply {
                if (previous == null) remove(key) else putInt(key, previous)
                putString(Config.Key.CUSTOM_CHANNEL, previousUrl)
            }.commit()
        }
    }

    @Test fun chunkedDownloadUsesSignedLength() {
        val target = File(root, "manager.apk")
        client("no-length").download(metadata, target, null)
        assertEquals(metadata.manager.sha256, UpdateFiles.digest(target))
    }

    @Test fun releaseAssetRedirectIsAllowed() {
        val target = File(root, "manager.apk")
        client("redirect-allowed").download(metadata, target, null)
        assertEquals(metadata.manager.sha256, UpdateFiles.digest(target))
    }

    @Test fun rejectsTransportFailuresWithoutReplacingCurrent() {
        for (mode in listOf("truncated", "interrupted", "length", "extra", "encoding",
            "redirect-http", "redirect-host", "redirect-userinfo", "redirect-loop", "unavailable")) {
            failedDownload(mode)
        }
    }

    @Test fun rejectsTamperedDigestAndSize() {
        failedDownload(fixture = "wrong-digest")
        failedDownload(fixture = "wrong-length")
        if (Build.VERSION.SDK_INT >= 24) failedDownload(fixture = "wrong-min-sdk")
    }

    @Test fun rejectsWrongApkPackageAndSigner() {
        failedDownload(fixture = "wrong-package", apk = "wrong-package.apk")
        failedDownload(fixture = "wrong-signer", apk = "wrong-signer.apk")
    }

    @Test fun rejectsSignedMetadataFaults() {
        for (name in listOf("expired", "future", "wrong-package-name", "wrong-certificate", "duplicate", "incompatible-android"))
            rejects { client().accept(envelope(name), "beta") }
        rejects { client().accept(envelope("valid"), "stable") }
        rejects { client().accept("{}", "beta") }
        rejects { client().accept(envelope("valid") + "{}", "beta") }
        val tampered = JSONObject(envelope("valid")).put("signature", "AAAA").toString()
        rejects { client().accept(tampered, "beta") }
    }

    @Test fun anOlderChannelIsStillRejectedAndCannotMaskInvalidMetadata() {
        val ahead = client(minimumCode = metadata.versionCode + 1)
        assertThrows(UpdateClient.OlderRelease::class.java) { ahead.accept(envelope("valid"), "beta") }
        for (fixture in listOf("expired", "wrong-certificate", "replay", "equivocation", "wrong-digest")) {
            val error = assertThrows(IOException::class.java) { ahead.accept(envelope(fixture), "beta") }
            assertFalse(fixture, error is UpdateClient.OlderRelease)
        }
        val offline = client("unavailable")
        assertThrows(UpdateClient.ServiceUnavailable::class.java) {
            offline.fetch("https://raw.githubusercontent.com/fixture/beta.json", "beta")
        }
        assertEquals(metadata.payloadHash, client().accept(envelope("valid"), "beta").payloadHash)
    }

    @Test fun rejectsReplayAndChannelDowngrade() {
        rejects { client().accept(envelope("replay"), "beta") }
        rejects { client().accept(envelope("equivocation"), "beta") }
        rejects { client().accept(envelope("downgrade"), "stable") }
        rejects { client().accept(envelope("wrong-digest"), "beta") }
    }

    @Test fun acceptsSameMetadataAfterClientRestart() {
        assertEquals(metadata.payloadHash, client().accept(envelope("valid"), "beta").payloadHash)
    }

    @Test fun rejectsClockRollbackAndExpiry() {
        now.set(metadata.issuedAt + 1000)
        client().accept(envelope("valid"), "beta")
        now.set(metadata.issuedAt + 1)
        rejects { client().accept(envelope("valid"), "beta") }
        now.set(metadata.expiresAt)
        rejects { client().accept(envelope("valid"), "beta") }
    }

    @Test fun expiryDuringTransferPreservesCurrent() {
        val target = File(root, "manager.apk").apply { writeText("previous") }
        rejects { client().download(metadata, target) { _, _ -> now.set(metadata.expiresAt) } }
        assertEquals("previous", target.readText())
    }

    @Test fun cancellationPreservesCurrent() {
        val target = File(root, "manager.apk").apply { writeText("previous") }
        rejects { client().download(metadata, target) { _, _ -> throw InterruptedIOException("cancelled") } }
        assertEquals("previous", target.readText())
    }

    @Test fun coroutineCancellationInterruptsTransfer() = runBlocking {
        val target = File(root, "manager.apk").apply { writeText("previous") }
        val started = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val transfer = launch(Dispatchers.IO) {
            runInterruptible {
                client().download(metadata, target) { _, _ ->
                    started.countDown()
                    blocked.await(10, TimeUnit.SECONDS)
                }
            }
        }
        try {
            assertTrue("Transfer did not start", started.await(5, TimeUnit.SECONDS))
            transfer.cancelAndJoin()
            assertEquals("previous", target.readText())
            assertFalse(root.listFiles()!!.any { it.name.endsWith(".part") })
        } finally {
            transfer.cancelAndJoin()
            blocked.countDown()
        }
    }

    @Test fun rejectedUpdateFinishesDownloadSession() {
        val before = Notifications.mgr.activeNotifications.map { it.id }.toSet()
        val session = Session(isolated)
        val engine = DownloadEngine(session)
        val subject = Subject.App(UpdateInfo(signedMetadata = "{}", channel = "beta"))
        try {
            engine.download(subject)
            assertTrue("Failed update left the session running", session.finished.await(5, TimeUnit.SECONDS))
            assertEquals(1, session.attached.get())
            assertNull(subject.intent)
        } finally {
            engine.cancel()
            Notifications.mgr.activeNotifications.filter { it.id !in before }
                .forEach { Notifications.mgr.cancel(it.id) }
        }
    }

    @Test fun failedNotificationAttachmentLeavesManagerDownloadRetryable() {
        val before = Notifications.mgr.activeNotifications.map { it.id }.toSet()
        val session = Session(isolated)
        val failure = IllegalStateException("Notification unavailable")
        val engine = DownloadEngine(object : DownloadSession by session {
            var first = true
            override fun attachNotification(id: Int, builder: Notification.Builder) {
                if (first) {
                    first = false
                    throw failure
                }
                session.attachNotification(id, builder)
            }
        })
        // The retry must reach verification but must never download or install an APK.
        val subject = Subject.App(UpdateInfo(signedMetadata = "{}", channel = "beta"))
        try {
            try {
                engine.download(subject)
                fail("Failed attachment was accepted")
            } catch (e: IllegalStateException) {
                assertSame(failure, e)
            }
            assertTrue(engine.isIdle)
            assertEquals(0, session.attached.get())
            assertEquals(1L, session.finished.count)
            assertTrue("A stale claim blocked the retry", engine.download(subject))
            assertTrue("Rejected metadata left the session running", session.finished.await(5, TimeUnit.SECONDS))
            assertTrue(engine.isIdle)
            assertEquals(1, session.attached.get())
            assertNull(subject.intent)
        } finally {
            engine.cancel()
            Notifications.mgr.activeNotifications.filter { it.id !in before }
                .forEach { Notifications.mgr.cancel(it.id) }
        }
    }

    @Test fun stoppedDownloadSessionCannotRestart() {
        val session = Session(isolated)
        val engine = DownloadEngine(session)
        val id = Notifications.nextId()
        engine.notifyUpdate(id) {}
        assertEquals(id, session.notificationId.get())
        assertEquals(1, session.attached.get())
        engine.cancel()
        engine.notifyUpdate(id) { fail("Stopped worker posted progress") }
        engine.download(Subject.App(UpdateInfo(signedMetadata = "{}", channel = "beta")))
        assertEquals(1, session.attached.get())
    }

    @Test fun transferJobsOwnDistinctNotificationsEvenForRepeatedSubjectIds() {
        val first = Session(isolated)
        val second = Session(isolated)
        val a = DownloadEngine(first, DownloadJobIds.FIRST)
        val b = DownloadEngine(second, DownloadJobIds.FIRST + 1)
        val id = Notifications.nextId()
        try {
            a.notifyUpdate(id) {}
            b.notifyUpdate(id) {}
            assertEquals(DownloadJobIds.FIRST, first.notificationId.get())
            assertEquals(DownloadJobIds.FIRST + 1, second.notificationId.get())
            a.cancel()
            a.notifyUpdate(id) { fail("Cancelled transfer posted progress") }
            var updated = false
            b.notifyUpdate(id) { updated = true }
            assertTrue(updated)
        } finally {
            a.cancel()
            b.cancel()
        }
    }

    private fun assertInstallAbandoned(attempt: () -> Unit) {
        val installer = appContext.packageManager.packageInstaller
        val before = installer.mySessions.map { it.sessionId }.toSet()
        attempt()
        val deadline = android.os.SystemClock.elapsedRealtime() + 2000
        while (installer.mySessions.any { it.sessionId !in before } &&
            android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(20)
        assertEquals(before, installer.mySessions.map { it.sessionId }.toSet())
    }

    @Test fun interruptedInstallAbandonsSession() = assertInstallAbandoned {
        try {
            APKInstall.install(appContext) { stream ->
                stream.write(byteArrayOf(1, 2, 3))
                Thread.currentThread().interrupt()
            }
            fail("An interrupted writer reached commit")
        } catch (_: InterruptedIOException) {
            assertTrue("Cancellation lost the thread interrupt", Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun failedApkReadOrCloseNeverCommitsThePrefix() {
        for (failRead in listOf(true, false)) {
            val failure = IOException(if (failRead) "read failed" else "close failed")
            var closed = false
            val source = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (failRead && available() == 0) throw failure
                    return super.read(b, off, len)
                }

                override fun close() {
                    closed = true
                    if (!failRead) throw failure
                }
            }
            assertInstallAbandoned {
                try {
                    APKInstall.install(appContext) { out ->
                        source.use { APKInstall.transfer(it, out) }
                    }
                    fail("Incomplete APK was submitted")
                } catch (e: IOException) {
                    assertSame(failure, e)
                }
                assertTrue(closed)
            }
        }
    }

    @Test fun packageInstallerResultsRequireAnExplicitStatusAndValidConfirmation() {
        fun result(status: Int) = Intent().putExtra(PackageInstaller.EXTRA_STATUS, status)
        val success = APKInstall.Result.fromStatus(result(PackageInstaller.STATUS_SUCCESS))
        assertTrue(success.isInstalled)
        assertNull(success.userAction)
        val pending = result(PackageInstaller.STATUS_PENDING_USER_ACTION)
        rejects { APKInstall.Result.fromStatus(pending) }
        val action = Intent(Intent.ACTION_VIEW)
        val confirmation = APKInstall.Result.fromStatus(pending.putExtra(Intent.EXTRA_INTENT, action))
        assertFalse(confirmation.isInstalled)
        assertEquals(action.action, confirmation.userAction.action)
        rejects { APKInstall.Result.fromStatus(Intent()) }
        for (status in listOf(PackageInstaller.STATUS_FAILURE, PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_STORAGE, Int.MAX_VALUE)) {
            rejects { APKInstall.Result.fromStatus(result(status)) }
        }
    }

    @Test fun corruptStateIsNotReset() {
        val state = File(isolated.filesDir, "updates/state.json")
        val saved = state.readText()
        val invalid = mutableListOf("{}", JSONObject(saved).put("unexpected", 0).toString())
        for (name in JSONObject(saved).keys()) {
            val changed = JSONObject(saved)
            changed.remove(name)
            invalid += changed.toString()
            invalid += changed.put("unexpected", 0).toString()
        }
        assertTrue(state.setWritable(true))
        for (value in invalid) {
            state.writeText(value)
            rejects { client().accept(envelope("valid"), "beta") }
            assertEquals(value, state.readText())
        }
    }

    @Test fun metadataServiceUnavailableDoesNotFallBack() {
        rejects { client("unavailable").fetch("https://raw.githubusercontent.com/fixture/beta.json", "beta") }
    }

    @Test fun concurrentClientsCreateStateDirectory() {
        val workers = Executors.newFixedThreadPool(8)
        try {
            repeat(32) {
                assertTrue(File(isolated.filesDir, "updates").deleteRecursively())
                val ready = CountDownLatch(8)
                val start = CountDownLatch(1)
                val clients = List(8) {
                    workers.submit<UpdateClient> {
                        ready.countDown()
                        assertTrue(start.await(10, TimeUnit.SECONDS))
                        client()
                    }
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS))
                start.countDown()
                clients.forEach { assertNotNull(it.get(10, TimeUnit.SECONDS)) }
                assertTrue(File(isolated.filesDir, "updates").isDirectory)
            }
        } finally {
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test fun rejectedManagerCopyPreservesVerifiedPackageAndCleansTemporaryFiles() {
        val target = File(root, "current.apk")
        val pkg = metadata.fields["application_id"] as String
        val pin = trust["certificate_sha256"] as String
        val source = File(fixtures, "manager.apk")
        UpdateFiles.copyVerified(appContext, source, target, pkg, 31001, pin)
        // A complete APK can be larger than the remaining heap on 32-bit guests.
        val expected = UpdateFiles.digest(source)
        assertEquals(metadata.manager.sha256, expected)
        val files = root.listFiles()!!.toSet()
        for (name in listOf("wrong-signer.apk", "wrong-package.apk")) {
            val rejected = File(fixtures, name)
            assertTrue(rejected.isFile)
            rejects { UpdateFiles.copyVerified(appContext, rejected, target, pkg, 31001, pin) }
            assertEquals(expected, UpdateFiles.digest(target))
            assertEquals(files, root.listFiles()!!.toSet())
            UpdateFiles.verifyManager(appContext, target, pkg, 31001, pin, null)
        }
    }

    @Test fun verifiesCurrentManagerBeforeDynamicLoading() {
        val target = File(root, "current.apk")
        File(fixtures, "manager.apk").copyTo(target)
        UpdateFiles.verifyManager(appContext, target, metadata.fields["application_id"] as String,
            31001, trust["certificate_sha256"] as String, null)
        java.io.RandomAccessFile(target, "rw").use { file ->
            file.seek(4096)
            val value = file.readByte().toInt()
            file.seek(4096)
            file.writeByte(value xor 1)
        }
        rejects { UpdateFiles.verifyManager(appContext, target, metadata.fields["application_id"] as String,
            31001, trust["certificate_sha256"] as String, null) }
    }

    @Test fun unknownUtf8AndDuplicateFieldsAreRejected() {
        rejects { UpdateMetadata.utf8(byteArrayOf(0xff.toByte())) }
        rejects { UpdateMetadata.parse("{\"schema\":1,\"schema\":1}") }
        rejects { UpdateMetadata.parse("{\"number\":1.5}") }
        rejects { UpdateClient.channelForUrl("http://example.invalid/beta.json") }
        rejects { UpdateClient.channelForUrl("https://example.invalid/unsigned.json") }
        assertEquals("beta", UpdateClient.channelForUrl("https://example.invalid/beta.json"))
        rejects { UpdateFiles.read(ByteArrayInputStream(byteArrayOf(1)), 16, 0) }
    }
}

/** Opt-in connectivity test for a current signed public Beta. Never installs an APK. */
@Keep
@RunWith(AndroidJUnit4::class)
class LiveUpdateTransportTest : BaseTest {
    @Test fun manager() = checkTransport(VerifiedUpdates.connections(ServiceLocator.okhttp))

    @Test fun bootstrap() = checkTransport { it.openConnection() as HttpURLConnection }

    private fun checkTransport(connections: UpdateClient.Connections) {
        val dir = File(appContext.cacheDir, "public-read-${UUID.randomUUID()}")
        assertTrue(dir.mkdir())
        try {
            val context = object : ContextWrapper(appContext) {
                override fun getFilesDir() = dir
                override fun createDeviceProtectedStorageContext(): Context = this
            }
            val trust = UpdateMetadata.parse(UpdateMetadata.utf8(
                UpdateFiles.ownAsset(context, "update-trust.json", 16384)))
            // Archive check in a fresh temporary state directory. Require the
            // public signer, live clock, signed release location and APK hashes.
            val client = UpdateClient(context, trust, trust["certificate_sha256"] as String,
                31001, connections)
            val url = client.metadataBase + "beta.json"
            val metadata = client.fetch(url, "beta")
            val file = client.download(metadata, File(dir, "public.apk"), null)
            assertEquals(metadata.manager.sha256, UpdateFiles.digest(file))
            assertEquals(metadata.manager.size, file.length())
            // The actual test installation must still refuse a downgrade or
            // cross-signer replacement even when the transport succeeded.
            val installed = UpdateClient.create(context, BuildConfig.APP_VERSION_CODE, connections)
            val actual = UpdateMetadata.sha256(UpdateFiles.ownAsset(context, "manager-cert.der", 8192))
            if (metadata.versionCode < BuildConfig.APP_VERSION_CODE || trust["certificate_sha256"] != actual) {
                try {
                    installed.accept(metadata.envelope, "beta")
                    fail("Installed version or signer guard was bypassed")
                } catch (failure: IOException) {
                    assertTrue(failure.message.orEmpty().contains("downgrade") ||
                        failure.message.orEmpty().contains("signing identity"))
                }
            }
        } finally {
            assertTrue(dir.deleteRecursively())
        }
    }
}
