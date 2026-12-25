package com.topjohnwu.magisk.core.su

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.ktx.getLabel
import com.topjohnwu.magisk.core.ktx.getPackageInfo
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.model.su.SuPolicy
import com.topjohnwu.magisk.core.model.su.createSuLog
import com.topjohnwu.magisk.view.Notifications
import kotlinx.coroutines.runBlocking

object SuCallbackHandler {

    const val REQUEST = "request"
    const val LOG = "log"
    const val NOTIFY = "notify"

    internal data class Usage(
        val uid: Int, val pid: Int, val policy: Int,
        val log: Boolean, val notify: Boolean, val legacyCommand: Boolean
    )

    // Android's content command can deliver integers as Longs.
    private fun Any?.intValue(): Int? = when (this) {
        is Int -> this
        is Long -> toInt().takeIf { it.toLong() == this }
        else -> null
    }

    internal fun usage(action: String?, extra: (String) -> Any?): Usage? {
        val log = when (action) {
            LOG -> true
            NOTIFY -> extra("log") == true
            else -> return null
        }
        // Old daemons omitted the notification flag. Do not turn an invalid
        // flag from a newer callback into an opt-in.
        val notify = when (extra("notify")) {
            null, true -> true
            else -> false
        }
        if (!log && !notify) return null
        val uid = extra("from.uid").intValue()?.takeIf { it >= 0 } ?: return null
        val policy = extra("policy").intValue() ?: return null
        if (policy != SuPolicy.DENY && policy != SuPolicy.ALLOW && policy != SuPolicy.RESTRICT) return null
        return Usage(uid, extra("pid").intValue() ?: -1, policy, log, notify, extra("legacy_cmd") == true)
    }

    internal fun Usage.inProfile(headless: Boolean, managerUser: Int, visible: () -> Boolean): Usage? {
        if (!headless) return this
        // Do not attribute another user's command to this profile. A locked
        // profile can retain its own history without displaying a toast.
        if (managerUser <= 0 || uid / 100000 != managerUser) return null
        if (!notify || visible()) return this
        return if (log) copy(notify = false) else null
    }

    @Suppress("DEPRECATION")
    fun run(context: Context, action: String?, data: Bundle?) {
        data ?: return
        val usage = usage(action) { data[it] } ?: return
        val event = usage.inProfile(Info.isHeadlessSystemUser, Const.USER_ID) {
            canAnswerRequest(usage.uid / 100000)
        } ?: return
        val pm = context.packageManager
        val app = runCatching { pm.getPackageInfo(event.uid, event.pid)?.applicationInfo }.getOrNull()
        val log = if (event.log) {
            val toUid = data["to.uid"].intValue() ?: -1
            val command = data.getString("command", "")
            val target = data["target"].intValue() ?: -1
            val seContext = data.getString("context", "")
            val gids = data.getString("gids", "")
            runCatching {
                app?.let { pm.createSuLog(it, toUid, event.pid, command, event.policy, target, seContext, gids) }
            }.getOrNull() ?: createSuLog(event.uid, toUid, event.pid, command, event.policy, target, seContext, gids)
        } else null
        try {
            if (event.notify) {
                val label = log?.appName ?: runCatching { app?.getLabel(pm) }.getOrNull() ?: "[UID] ${event.uid}"
                // The foreground user can change while resolving the package.
                if (canAnswerRequest(event.uid / 100000)) notify(context, event, label)
            }
        } finally {
            if (log != null) {
                runBlocking { ServiceLocator.logRepo.insert(log) }
                SuEvents.notifyLogUpdated()
            }
        }
    }

    private fun notify(context: Context, event: Usage, appName: String) {
        val granted = event.policy != SuPolicy.DENY
        val text = message(context, granted, appName, event.legacyCommand)
        when (Config.suNotification) {
            Config.Value.NOTIFICATION_TOAST -> {
                context.toast(text, Toast.LENGTH_SHORT)
            }
            Config.Value.NOTIFICATION_STATUS_BAR -> {
                Notifications.suNotification(granted, text)
            }
        }
    }

    internal fun message(context: Context, granted: Boolean, appName: String, legacyCommand: Boolean): String {
        val id = if (granted) R.string.su_allow_toast else R.string.su_deny_toast
        val text = context.getString(id, appName)
        return if (legacyCommand) "$text\n${context.getString(R.string.su_legacy_cmd)}" else text
    }
}
