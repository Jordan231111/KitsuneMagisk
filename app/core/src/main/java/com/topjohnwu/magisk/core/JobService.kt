package com.topjohnwu.magisk.core

import android.annotation.TargetApi
import android.app.Notification
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.core.content.getSystemService
import com.topjohnwu.magisk.core.base.BaseJobService
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.download.DownloadEngine
import com.topjohnwu.magisk.core.download.DownloadJobIds
import com.topjohnwu.magisk.core.download.DownloadSession
import com.topjohnwu.magisk.core.download.DownloadSessions
import com.topjohnwu.magisk.core.download.Subject
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.view.Notifications
import com.topjohnwu.superuser.NoShellException
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.TimeUnit

// Start, stop and finish are serialized on the service thread. A cancelled worker
// may still be unwinding after Android has started another check with the same ID.
internal fun DownloadSessions<Job>.startPeriodicCheck(
    id: Int,
    scope: CoroutineScope,
    main: CoroutineDispatcher = Dispatchers.Main,
    finishJob: () -> Unit,
    work: suspend () -> Unit,
) {
    stop(id)
    val worker = scope.launch { work() }
    check(start(id, worker))
    worker.invokeOnCompletion {
        scope.launch(main) {
            if (finish(id, worker)) finishJob()
        }
    }
}

class JobService : BaseJobService() {

    private val downloads = DownloadSessions<Session> { it.engine.cancel() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checks = DownloadSessions<Job> { it.cancel() }

    @TargetApi(value = 34)
    private inner class Session(
        private val params: JobParameters
    ) : DownloadSession {

        override val context get() = this@JobService
        val engine = DownloadEngine(this, params.jobId)

        override fun attachNotification(id: Int, builder: Notification.Builder) {
            setNotification(params, id, builder.build(), JOB_END_NOTIFICATION_POLICY_REMOVE)
        }

        override fun onDownloadComplete() {
            scope.launch(Dispatchers.Main) {
                // onStopJob may have won the race or a different execution may
                // already own this ID. Only finish the original session.
                if (downloads.finish(params.jobId, this@Session)) jobFinished(params, false)
            }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        return when {
            params.jobId == Const.ID.CHECK_UPDATE_JOB_ID -> checkUpdate(params)
            // Also accept a pending download from the old single-job scheduler.
            Build.VERSION.SDK_INT >= 34 &&
                (params.jobId == Const.ID.DOWNLOAD_JOB_ID || params.jobId >= DownloadJobIds.FIRST) ->
                downloadFile(params)
            else -> false
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        when (val id = params?.jobId ?: return false) {
            Const.ID.CHECK_UPDATE_JOB_ID -> checks.stop(id)
            else -> downloads.stop(id)
        }
        return false
    }

    override fun onDestroy() {
        checks.stopAll()
        downloads.stopAll()
        scope.cancel()
        super.onDestroy()
    }

    @TargetApi(value = 34)
    private fun downloadFile(params: JobParameters): Boolean {
        val session = Session(params)
        if (!downloads.start(params.jobId, session)) return false
        return try {
            params.transientExtras.classLoader = Subject::class.java.classLoader
            val subject = requireNotNull(params.transientExtras
                .getParcelable(DownloadEngine.SUBJECT_KEY, Subject::class.java))
            val started = session.engine.download(subject)
            if (!started) downloads.stop(params.jobId)
            started
        } catch (e: RuntimeException) {
            downloads.stop(params.jobId)
            Timber.e(e, "Could not start download job")
            toast(R.string.download_file_error, Toast.LENGTH_LONG)
            false
        }
    }

    private fun checkUpdate(params: JobParameters): Boolean {
        checks.startPeriodicCheck(params.jobId, scope, finishJob = { jobFinished(params, false) }) {
            try {
                if (!Config.checkUpdate) return@startPeriodicCheck
                val update = Info.fetchUpdate(ServiceLocator.networkService, refresh = true)
                    ?: return@startPeriodicCheck
                if (BuildConfig.APP_VERSION_CODE >= update.versionCode) return@startPeriodicCheck
                // A scheduled job may be the first component in a cold app process.
                Shell.getShell()
                currentCoroutineContext().ensureActive()
                if (Info.env.isActive) {
                    Notifications.updateAvailable(update)
                }
            } catch (e: NoShellException) {
                Timber.w(e, "Could not check the installed runtime for an update notification")
            }
        }
        return true
    }

    companion object {
        @Volatile
        var scheduleFailed = false
            private set

        @Synchronized
        fun schedule(context: Context) {
            scheduleFailed = try {
                val scheduler = context.getSystemService<JobScheduler>()
                when {
                    scheduler == null -> Config.checkUpdate
                    Config.checkUpdate -> {
                        val current = scheduler.allPendingJobs.find { it.id == Const.ID.CHECK_UPDATE_JOB_ID }
                        !ensureUpdateCheck(context, current, scheduler::schedule)
                    }
                    else -> {
                        scheduler.cancel(Const.ID.CHECK_UPDATE_JOB_ID)
                        false
                    }
                }
            } catch (e: RuntimeException) {
                Timber.w(e, "Could not apply the background update setting")
                true
            }
        }

        internal fun ensureUpdateCheck(
            context: Context, current: JobInfo?, submit: (JobInfo) -> Int
        ): Boolean {
            val cmp = JobService::class.java.cmp(context.packageName)
            val interval = TimeUnit.HOURS.toMillis(12)
            // Opening the manager must not restart the existing twelve-hour window.
            if (current?.service == cmp && current.isPersisted &&
                current.intervalMillis == interval && current.isRequireDeviceIdle) return true
            val info = JobInfo.Builder(Const.ID.CHECK_UPDATE_JOB_ID, cmp)
                .setPeriodic(interval)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setRequiresDeviceIdle(true)
                .setPersisted(true)
                .build()
            return submit(info) == JobScheduler.RESULT_SUCCESS
        }
    }
}
