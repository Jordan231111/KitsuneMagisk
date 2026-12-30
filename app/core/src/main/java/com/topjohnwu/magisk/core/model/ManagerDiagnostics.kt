package com.topjohnwu.magisk.core.model

import android.os.Build
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.RuntimeIdentity
import com.topjohnwu.magisk.core.utils.RootUtils
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume

object ManagerDiagnostics {
    const val MISSING_RECEIPT = "MISSING_RECEIPT"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    @Volatile var lastSystemOperation: String? = null
    @Volatile var lastSystemSuccess: Boolean? = null

    val transactionStates = setOf("PREFLIGHTED", "STAGED", "COMMITTED", "BOOT_VERIFIED",
        "ROLLBACK_REQUIRED", "ROLLING_BACK", "UNINSTALLED", "FAILED")

    fun parseTransaction(lines: List<String>): String {
        val fields = mutableMapOf<String, String>()
        for (line in lines) {
            val separator = line.indexOf('=')
            if (separator < 1 || line.any { it !in ' '..'~' }) return "UNKNOWN"
            val key = line.substring(0, separator)
            if (!fieldName.matches(key) || fields.put(key, line.substring(separator + 1)) != null)
                return "UNKNOWN"
        }
        if (fields["SCHEMA_VERSION"] != "1") return "UNKNOWN"
        val prior = fields["PRIOR_STATE"]
        if (prior != null && prior != "UNINSTALLED" && prior != "BOOT_VERIFIED") return "UNKNOWN"
        return fields["STATE"]?.takeIf { it in transactionStates } ?: "UNKNOWN"
    }

    private val fieldName = Regex("[A-Z][A-Z0-9_]*")

    suspend fun hasVisibleSystemModeFiles() = withContext(Dispatchers.IO) {
        SystemModeStatus.hasPersistentFiles(File("/system/etc/init"), visibleOnly = true)
    }

    suspend fun runtimeReply(): RuntimeReply = withContext(Dispatchers.IO) {
        // Never start a new shell (and its app_init) just to refresh a status label.
        val shell = Shell.getCachedShell() ?: return@withContext RuntimeReply.Unavailable
        if (!shell.isRoot) return@withContext RuntimeReply.NoAccess
        val result = withTimeoutOrNull(5000) {
            suspendCancellableCoroutine<Shell.Result> { request ->
                shell.newJob().add("magisk --daemon-version-json 2>/dev/null")
                    .to(mutableListOf<String>()).submit(Shell.EXECUTOR) { request.resume(it) }
            }
        }
        if (result?.isSuccess != true) return@withContext RuntimeReply.Unavailable
        val identity = RuntimeIdentity.parse(result.out.joinToString("\n"))
            ?: return@withContext RuntimeReply.Unavailable
        RuntimeReply.Answered(identity)
    }

    suspend fun installationRecord(): InstallationRecord {
        val state = systemState()
        return InstallationRecord(state, state == UNAUTHORIZED && hasVisibleSystemModeFiles())
    }

    private fun shellSystemState(): String {
        if (!Info.isRooted) return UNAUTHORIZED
        val shell = Shell.getCachedShell() ?: return "UNKNOWN"
        if (!shell.isRoot) return UNAUTHORIZED
        val result = shell.newJob().add("system_mode_status").to(mutableListOf<String>()).exec()
        return when {
            !result.isSuccess -> "UNKNOWN"
            result.out == listOf("ABSENT") -> "ABSENT"
            result.out == listOf(MISSING_RECEIPT) -> MISSING_RECEIPT
            result.out.firstOrNull() == "RECEIPT" -> parseTransaction(result.out.drop(1))
            else -> "UNKNOWN"
        }
    }

    // An unconfirmed update can stop the daemon while its authenticated root service lives on.
    internal fun systemStateWithShell(shellState: () -> String): String =
        RootUtils.connectedSystemModeStatus() ?: shellState()

    suspend fun systemState(): String = withContext(Dispatchers.IO) {
        systemStateWithShell(::shellSystemState)
    }

    /** Deliberate allowlist: no logcat, properties, command text or package inventory. */
    suspend fun collect(): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("schema", 1)
            .put("manager", JSONObject(BuildConfig.BUILD_INFO_JSON))
            .put("android_api", Build.VERSION.SDK_INT)
            .put("headless_system_user", Info.isHeadlessSystemUser)
            .put("system_mode", Info.isSystemMode)
            .put("transaction_state", systemState())
            .put("last_hide_result", lastOrNull(HidePolicy.lastResult))
            .put("last_system_operation", lastOrNull(lastSystemOperation))
            .put("last_system_success", lastOrNull(lastSystemSuccess))
        for ((key, command) in listOf("daemon" to "--daemon-version-json", "zygisk" to "--zygisk-status")) {
            val result = Shell.cmd("magisk $command").exec()
            out.put(key, if (result.isSuccess) runCatching { JSONObject(result.out.joinToString("\n")) }
                .getOrDefault(JSONObject().put("available", false)) else JSONObject().put("available", false))
        }
        out.put("hide", try {
            val status = HidePolicy.status()
            JSONObject().put("mode", status.mode).put("configured_mode", status.configuredMode)
                .put("engine", status.engine).put("provider", status.configuredProvider)
                .put("enabled", status.enabled).put("boot_ready", status.ready)
                .put("reboot_required", status.rebootRequired)
        } catch (e: HideFailure) { JSONObject().put("code", e.code) })
        out
    }

    private fun lastOrNull(value: Any?) = value ?: JSONObject.NULL
}
