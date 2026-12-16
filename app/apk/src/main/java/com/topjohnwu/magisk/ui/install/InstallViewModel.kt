package com.topjohnwu.magisk.ui.install

import android.net.Uri
import android.os.Build
import android.widget.Toast
import com.topjohnwu.magisk.arch.BaseViewModel
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.BuildConfig.APP_VERSION_CODE
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.core.tasks.SystemModeConsent
import com.topjohnwu.magisk.ui.component.MAX_URL_LENGTH
import com.topjohnwu.magisk.ui.navigation.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import com.topjohnwu.magisk.core.R as CoreR

internal val allowSystemMode get() = Info.isRooted && Build.VERSION.SDK_INT >= 25 &&
    (!Info.hasMagiskState || Info.isSystemMode)

// Keep the local picker distinct from an explicit HTTPS request. A picker URI
// also enters the saved navigation stack, just like the bounded URL draft.
internal fun Uri.isLocalPatchInput(): Boolean {
    if (toString().length > MAX_URL_LENGTH) return false
    return when (scheme) {
        "content" -> !authority.isNullOrBlank()
        "file" -> authority.isNullOrEmpty() && path?.startsWith('/') == true
        else -> false
    }
}

private inline fun <T> withNotesCache(action: () -> T): T? = try {
    action()
} catch (e: IOException) {
    Timber.w(e, "Release notes cache unavailable")
    null
} catch (e: SecurityException) {
    Timber.w(e, "Release notes cache inaccessible")
    null
}

// A failed cache write must not discard verified notes or leave a partial copy.
internal fun cacheReleaseNotes(file: File, notes: String): String {
    if (notes.isEmpty()) return notes
    withNotesCache {
        val pending = File.createTempFile("notes-", ".tmp", file.absoluteFile.parentFile)
        try {
            pending.writeText(notes)
            if (!pending.renameTo(file)) throw IOException("Cannot publish release notes")
        } finally {
            if (pending.exists() && !pending.delete()) Timber.w("Could not remove temporary release notes")
        }
    }
    return notes
}

internal suspend fun loadInstallNotes(
    file: File,
    refresh: Boolean = false,
    fetch: suspend () -> String?
): String? {
    val cached = withNotesCache { if (file.isFile) file.readText() else null }
        ?.takeIf { it.isNotEmpty() }
    if (!refresh && cached != null) return cached
    val notes = fetch()?.takeIf { it.isNotEmpty() } ?: return cached
    return if (notes == cached) cached else cacheReleaseNotes(file, notes)
}

class InstallViewModel(
    private val notesFile: () -> File = { File(AppContext.cacheDir, "${APP_VERSION_CODE}.md") }
) : BaseViewModel() {

    enum class Method { NONE, PATCH, DIRECT, INACTIVE_SLOT, DOWNLOAD, SYSTEM_MODE, SYSTEM_MODE_RECOVERY }

    data class UiState(
        val method: Method = Method.NONE,
        val notes: String = "",
        val patchUri: Uri? = null,
        val requestFilePicker: Boolean = false,
        val showSecondSlotWarning: Boolean = false,
        val showDownloadDialog: Boolean = false,
        val showSystemModeWarning: Boolean = false,
    )

    val isRooted get() = Info.isRooted
    val skipOptions = Info.isEmulator || (Info.isSAR && !Info.isFDE && Info.ramdisk)
    val noSecondSlot = !isRooted || !Info.isAB || Info.isEmulator || Info.isSystemMode

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // Home owns the verified lookup. Notes can also be read offline without
    // starting another request after Home has already rejected the envelope.
    suspend fun loadNotes(update: UpdateInfo?) {
        // A new signed envelope may correct the text for the same APK.
        val current = update?.takeIf {
            it.versionCode == APP_VERSION_CODE && it.signedMetadata.isNotBlank() &&
                it.expiresAt > System.currentTimeMillis() / 1000 && it.note.isNotEmpty()
        }?.note
        val shown = _uiState.value.notes
        if (shown.isNotEmpty() && (current == null || shown == current)) return
        val notes = withContext(Dispatchers.IO) {
            loadInstallNotes(notesFile(), refresh = current != null) { current }
        }
        if (notes != null) _uiState.update { it.copy(notes = notes) }
    }

    fun selectMethod(method: Method) {
        _uiState.update { it.copy(method = method) }
        when (method) {
            Method.PATCH -> {
                AppContext.toast(CoreR.string.patch_file_msg, Toast.LENGTH_LONG)
                _uiState.update { it.copy(requestFilePicker = true) }
            }
            Method.INACTIVE_SLOT -> {
                _uiState.update { it.copy(showSecondSlotWarning = true) }
            }
            Method.DOWNLOAD -> {
                _uiState.update { it.copy(showDownloadDialog = true) }
            }
            Method.SYSTEM_MODE, Method.SYSTEM_MODE_RECOVERY -> {
                _uiState.update { it.copy(showSystemModeWarning = true) }
            }
            else -> {}
        }
    }

    fun onFilePickerConsumed() {
        _uiState.update { it.copy(requestFilePicker = false) }
    }

    fun onSecondSlotWarningConsumed() {
        _uiState.update { it.copy(showSecondSlotWarning = false) }
    }

    fun onDownloadDialogConsumed() {
        _uiState.update { it.copy(showDownloadDialog = false) }
    }

    fun onSystemModeWarningConsumed() {
        _uiState.update { it.copy(showSystemModeWarning = false) }
    }

    // The picker can return to a fresh ViewModel after process death.
    fun onPatchFileSelected(uri: Uri) {
        if (!uri.isLocalPatchInput()) {
            showSnackbar(AppContext.getString(CoreR.string.failure) + " " +
                AppContext.getString(CoreR.string.patch_file_msg))
            return
        }
        _uiState.update { it.copy(method = Method.PATCH, patchUri = uri) }
        install()
    }

    fun onDownloadUrlSelected(uri: Uri) {
        _uiState.update { it.copy(method = Method.DOWNLOAD, patchUri = uri) }
        install()
    }

    fun install() {
        when (_uiState.value.method) {
            Method.PATCH -> navigateTo(Route.Flash(
                action = Const.Value.PATCH_FILE,
                additionalData = _uiState.value.patchUri!!.toString()
            ))
            Method.DOWNLOAD -> navigateTo(Route.Flash(
                action = Const.Value.DOWNLOAD,
                additionalData = _uiState.value.patchUri!!.toString()
            ))
            Method.DIRECT -> navigateTo(Route.Flash(
                action = Const.Value.FLASH_MAGISK
            ))
            Method.INACTIVE_SLOT -> navigateTo(Route.Flash(
                action = Const.Value.FLASH_INACTIVE_SLOT
            ))
            Method.SYSTEM_MODE, Method.SYSTEM_MODE_RECOVERY -> {
                if (!allowSystemMode) {
                    showSnackbar(CoreR.string.system_mode_unavailable)
                    return
                }
                navigateTo(if (_uiState.value.method == Method.SYSTEM_MODE) {
                    Route.Flash(Const.Value.FLASH_SYSTEM_MODE, SystemModeConsent.issue())
                } else {
                    Route.Flash(Const.Value.RECOVER_SYSTEM_MODE)
                })
            }
            else -> error("Unknown method")
        }
    }
}
