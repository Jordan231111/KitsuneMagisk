package com.topjohnwu.magisk.core.download

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.collection.SparseArrayCompat
import androidx.collection.isNotEmpty
import androidx.core.content.getSystemService
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.JobService
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.cmp
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.intent
import com.topjohnwu.magisk.core.ktx.set
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.utils.ProgressInputStream
import com.topjohnwu.magisk.view.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.ResponseBody
import timber.log.Timber
import java.io.InputStream

/**
 * API 23–33 share a foreground service. Keep one progress notification attached
 * until its last download finishes. API 34+ uses a separate user-initiated job
 * and notification per request so stopping one transfer leaves the others running.
 */
class DownloadEngine(
    session: DownloadSession,
    private val jobNotificationId: Int? = null
) : DownloadSession by session, DownloadNotifier {

    companion object {
        const val ACTION = "com.topjohnwu.magisk.DOWNLOAD"
        const val SUBJECT_KEY = "subject"
        private const val REQUEST_CODE = 1

        private val jobIds = DownloadJobIds()
        private val managerDownloads = ManagerDownloadProgress()
        val managerProgress = managerDownloads.percent

        private fun createBroadcastIntent(context: Context, subject: Subject) =
            context.intent<com.topjohnwu.magisk.core.Receiver>()
                .setAction(ACTION)
                .putExtra(SUBJECT_KEY, subject)

        private fun createServiceIntent(context: Context, subject: Subject) =
            context.intent<com.topjohnwu.magisk.core.Service>()
                .setAction(ACTION)
                .putExtra(SUBJECT_KEY, subject)

        @SuppressLint("InlinedApi")
        fun getPendingIntent(context: Context, subject: Subject): PendingIntent {
            val flag = PendingIntent.FLAG_IMMUTABLE or
                PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_ONE_SHOT
            return if (Build.VERSION.SDK_INT >= 34) {
                // On API 34+, download tasks are handled with a user-initiated job.
                // However, there is no way to schedule a new job directly with a pending intent.
                // As a workaround, we send the subject to a broadcast receiver and have it
                // schedule the job for us.
                val intent = createBroadcastIntent(context, subject)
                PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flag)
            } else {
                val intent = createServiceIntent(context, subject)
                if (Build.VERSION.SDK_INT >= 26) {
                    PendingIntent.getForegroundService(context, REQUEST_CODE, intent, flag)
                } else {
                    PendingIntent.getService(context, REQUEST_CODE, intent, flag)
                }
            }
        }

        @RequiresApi(34)
        @SuppressLint("MissingPermission")
        internal fun scheduleJob(
            context: Context, subject: Subject, inUse: (Int) -> Boolean, submit: (JobInfo) -> Int
        ) = jobIds.schedule((subject as? Subject.App)?.json?.versionCode, inUse) { id ->
            val cmp = JobService::class.java.cmp(context.packageName)
            val extras = Bundle().apply { putParcelable(SUBJECT_KEY, subject) }
            val info = JobInfo.Builder(id, cmp)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setUserInitiated(true)
                .setTransientExtras(extras)
                .build()
            submit(info) == JobScheduler.RESULT_SUCCESS
        }

        fun start(context: Context, subject: Subject): Boolean {
            if (subject is Subject.App && jobIds.isRunning(subject.json.versionCode)) return true
            val started = try {
                if (Build.VERSION.SDK_INT >= 34) {
                    val scheduler = context.getSystemService<JobScheduler>()
                    scheduler != null && scheduleJob(context, subject,
                        { scheduler.getPendingJob(it) != null }, scheduler::schedule)
                } else {
                    val intent = createServiceIntent(context, subject)
                    if (Build.VERSION.SDK_INT >= 26) {
                        context.startForegroundService(intent) != null
                    } else {
                        context.startService(intent) != null
                    }
                }
            } catch (e: RuntimeException) {
                Timber.e(e, "Could not schedule download")
                false
            }
            if (!started) context.toast(R.string.download_file_error, Toast.LENGTH_LONG)
            return started
        }
    }

    private val notifications = SparseArrayCompat<Notification.Builder>()
    private var attachedId = -1
    private val job = Job()
    private val processor = DownloadProcessor(this)
    private val network get() = ServiceLocator.networkService

    @get:Synchronized
    val isIdle get() = notifications.size() == 0

    @Synchronized
    fun cancel() {
        job.cancel()
        jobIds.cancel(job)
        managerDownloads.cancel(job)
        for (index in 0 until notifications.size())
            removeNotification(notifications.keyAt(index))
        notifications.clear()
        attachedId = -1
    }

    @Synchronized
    fun download(subject: Subject): Boolean {
        if (!job.isActive) return false
        val id = jobNotificationId ?: subject.notifyId
        if (notifications.indexOfKey(id) >= 0) return false
        val version = (subject as? Subject.App)?.json?.versionCode
        // Claim synchronously, before notification attachment and dispatch. This
        // also covers notification taps delivered straight to the API 23–33 service.
        if (version != null && !jobIds.begin(version, jobNotificationId, job)) return false
        try {
            notifyUpdate(subject.notifyId) { it.setContentTitle(subject.title) }
            CoroutineScope(job + Dispatchers.IO).launch {
                try {
                    transfer(subject)
                } finally {
                    if (version != null) jobIds.finish(version, job)
                }
            }
            return true
        } catch (failure: Throwable) {
            if (version != null) jobIds.finish(version, job)
            notifications.remove(id)
            if (attachedId == id) attachedId = -1
            removeNotification(id)
            throw failure
        }
    }

    private suspend fun transfer(subject: Subject) {
        try {
            if (subject is Subject.App) {
                managerDownloads.track(job) { report ->
                    val coroutine = currentCoroutineContext()
                    processor.handleApp(subject) { current, total ->
                        coroutine.ensureActive()
                        report(current, total)
                        notifyUpdate(subject.notifyId) {
                            it.setContentTitle(subject.title)
                                .setProgress(1000, transferPermille(current, total), false)
                        }
                    }
                }
            } else {
                network.fetchFile(subject.url).use { response ->
                    processor.handle(response.toProgressStream(subject), subject)
                }
            }
            currentCoroutineContext().ensureActive()
            val activity = AppContext.foregroundActivity
            if (activity != null && subject.autoLaunch) {
                if (notifyRemove(subject.notifyId) == null) return
                currentCoroutineContext().ensureActive()
                subject.pendingIntent(activity)?.send()
            } else {
                notifyFinish(subject)
            }
        } catch (_: CancellationException) {
            notifyRemove(subject.notifyId)
        } catch (e: Exception) {
            Timber.e(e)
            if (job.isActive) {
                if (AppContext.foregroundActivity != null)
                    context.toast(R.string.download_file_error, Toast.LENGTH_LONG)
                notifyFail(subject)
            }
        }
    }

    private fun attach(id: Int, notification: Notification.Builder) {
        attachNotification(id, notification)
        attachedId = id
    }

    private fun removeNotification(id: Int) {
        try {
            Notifications.mgr.cancel(id)
        } catch (e: RuntimeException) {
            Timber.w(e, "Could not remove download notification")
        }
    }

    @Synchronized
    private fun finalNotify(id: Int, editor: (Notification.Builder) -> Unit): Int {
        val notification = notifyRemove(id)?.also(editor) ?: return -1
        val newId = Notifications.nextId()
        return try {
            Notifications.mgr.notify(newId, notification.build())
            newId
        } catch (e: RuntimeException) {
            Timber.w(e, "Could not post the download result")
            -1
        }
    }

    private fun notifyFail(subject: Subject) = finalNotify(subject.notifyId) {
        it.setContentText(context.getString(R.string.download_file_error))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setProgress(0, 0, false)
            .setOngoing(false)
    }

    private fun notifyFinish(subject: Subject) = finalNotify(subject.notifyId) {
        it.setContentTitle(subject.title)
            .setContentText(context.getString(R.string.download_complete))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
        subject.pendingIntent(context)?.let { intent -> it.setContentIntent(intent) }
    }

    @Synchronized
    override fun notifyUpdate(id: Int, editor: (Notification.Builder) -> Unit) {
        if (!job.isActive) return
        val key = jobNotificationId ?: id
        val notification = (notifications[key] ?: Notifications.startProgress("").also {
            notifications[key] = it
        }).apply(editor)

        if (attachedId < 0)
            attach(key, notification)
        else
            Notifications.mgr.notify(key, notification.build())
    }

    @Synchronized
    private fun notifyRemove(subjectId: Int): Notification.Builder? {
        val id = jobNotificationId ?: subjectId
        val idx = notifications.indexOfKey(id)
        var n: Notification.Builder? = null

        if (idx >= 0) {
            n = notifications.valueAt(idx)
            notifications.removeAt(idx)
            if (attachedId == id) {
                attachedId = -1
                // A shared foreground service needs a surviving notification.
                for (index in 0 until notifications.size()) {
                    try {
                        attach(notifications.keyAt(index), notifications.valueAt(index))
                        break
                    } catch (e: RuntimeException) {
                        Timber.w(e, "Could not attach remaining download notification")
                    }
                }
                if (attachedId < 0) {
                    if (notifications.isNotEmpty()) cancel()
                    try {
                        onDownloadComplete()
                    } catch (e: RuntimeException) {
                        Timber.w(e, "Could not finish download session")
                    }
                }
            }
            removeNotification(id)
        }

        return n
    }

    private fun ResponseBody.toProgressStream(subject: Subject): InputStream {
        val max = contentLength()
        val total = max.toFloat() / 1048576
        val id = subject.notifyId

        notifyUpdate(id) { it.setContentTitle(subject.title) }

        return ProgressInputStream(byteStream()) {
            val progress = it.toFloat() / 1048576
            notifyUpdate(id) { notification ->
                if (max > 0) {
                    notification
                        .setProgress(1000, transferPermille(it, max), false)
                        .setContentText("%.2f / %.2f MB".format(progress, total))
                } else {
                    notification.setContentText("%.2f MB / ??".format(progress))
                }
            }
        }
    }
}
