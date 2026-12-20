package com.topjohnwu.magisk.core

import android.app.Notification
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.topjohnwu.magisk.core.base.BaseService
import com.topjohnwu.magisk.core.download.DownloadEngine
import com.topjohnwu.magisk.core.download.DownloadSession
import com.topjohnwu.magisk.core.download.Subject
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.superuser.internal.UiThreadHandler
import timber.log.Timber

// Every start, even a rejected duplicate, advances Android's service start ID.
// Call only on the main thread, including the final idle check.
internal class ForegroundTransfers(
    private val idle: () -> Boolean,
    private val stop: (Int) -> Boolean,
    private val detach: () -> Unit,
) {
    private var latest: Int? = null

    fun start(id: Int, accept: () -> Boolean) {
        latest = id
        var started = false
        try {
            started = accept()
        } finally {
            if (!started) finishIfIdle()
        }
    }

    fun finishIfIdle() {
        val id = latest ?: return
        if (!idle() || !stop(id)) return
        latest = null
        detach()
    }

    fun clear() {
        latest = null
    }
}

class Service : BaseService(), DownloadSession {

    private var engine: DownloadEngine? = null
    private val transfers = ForegroundTransfers(
        idle = { engine?.isIdle != false },
        stop = ::stopSelfResult,
        detach = {
            engine = null
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    )
    override val context get() = this

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            transfers.start(startId) {
                if (intent?.action != DownloadEngine.ACTION) return@start false
                val subject = requireNotNull(IntentCompat.getParcelableExtra(
                    intent, DownloadEngine.SUBJECT_KEY, Subject::class.java
                ))
                startDownload(subject)
            }
        } catch (e: RuntimeException) {
            Timber.e(e, "Could not start download service")
            toast(R.string.download_file_error, Toast.LENGTH_LONG)
        }
        return START_NOT_STICKY
    }

    private fun startDownload(subject: Subject): Boolean {
        // A failed foreground handoff can cancel the engine on a worker thread.
        // Make selection and submission atomic with respect to that cancellation.
        val current = engine
        if (current != null) synchronized(current) {
            if (!current.isIdle) return current.download(subject)
        }
        val fresh = DownloadEngine(this)
        engine = fresh
        return fresh.download(subject)
    }

    override fun attachNotification(id: Int, builder: Notification.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        startForeground(id, builder.build())
    }

    override fun onDownloadComplete() {
        // Another intent may arrive between the worker finishing and this callback.
        UiThreadHandler.handler.post { transfers.finishIfIdle() }
    }

    override fun onDestroy() {
        transfers.clear()
        engine?.cancel()
        engine = null
        super.onDestroy()
    }
}
