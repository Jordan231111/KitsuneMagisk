package com.topjohnwu.magisk.core.repository

import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.data.SuLogDao
import com.topjohnwu.magisk.core.ktx.await
import com.topjohnwu.magisk.core.model.su.SuLog
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import java.io.IOException

data class RuntimeLog(val text: String, val fromFile: Boolean)

class LogRepository(
    private val logDao: SuLogDao
) {

    suspend fun fetchSuLogs() = logDao.fetchAll()

    suspend fun fetchMagiskLogs(): RuntimeLog {
        val text = StringBuilder()
        val lines = object : CallbackList<String>(Runnable::run) {
            override fun onAddElement(e: String) {
                if (e.isNotEmpty()) text.appendLine(e)
            }
        }
        val rooted = Info.env.isActive
        if (rooted && Shell.cmd("cat ${Const.MAGISK_LOG}").to(lines).await().isSuccess) {
            return RuntimeLog(text.toString(), fromFile = true)
        }
        text.clear()
        val command = if (rooted) "logcat -d -s Magisk" else "logcat -d"
        if (!Shell.cmd(command).to(lines).await().isSuccess) throw IOException("Cannot read Android log")
        return RuntimeLog(text.toString(), fromFile = false)
    }

    suspend fun clearLogs() = logDao.deleteAll()

    fun clearMagiskLogs(cb: (Shell.Result) -> Unit) =
        Shell.cmd("echo -n > ${Const.MAGISK_LOG}").submit(cb)

    suspend fun insert(log: SuLog) = logDao.insert(log)

}
