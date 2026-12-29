package com.topjohnwu.magisk.ui.module

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.AsyncLoadViewModel
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.download.Subject
import com.topjohnwu.magisk.core.model.module.LocalModule
import com.topjohnwu.magisk.core.model.module.OnlineModule
import com.topjohnwu.magisk.core.utils.TextHolder
import com.topjohnwu.magisk.core.utils.asText
import com.topjohnwu.magisk.ui.flash.FlashUtils
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.utils.asFlow
import com.topjohnwu.magisk.view.Notifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import com.topjohnwu.magisk.core.R as CoreR

data class ModuleItem(
    val module: LocalModule,
    val isEnabled: Boolean = module.enable,
    val isRemoved: Boolean = module.remove,
    val isUpdated: Boolean = module.updated,
    val updateInfo: OnlineModule? = module.updateInfo,
) {
    val showNotice: Boolean
    val showAction: Boolean
    val noticeText: TextHolder
    val updateReady get() = updateInfo != null && updateInfo.versionCode > module.versionCode &&
        !isRemoved && isEnabled

    init {
        val isZygisk = module.isZygisk
        val isRiru = module.isRiru
        val zygiskUnloaded = isZygisk && module.zygiskUnloaded

        showNotice = zygiskUnloaded ||
            (Info.isZygiskEnabled && isRiru) ||
            (!Info.isZygiskEnabled && isZygisk)
        showAction = module.hasAction && !zygiskUnloaded && !(Info.isZygiskEnabled && isRiru)
        noticeText =
            when {
                zygiskUnloaded -> CoreR.string.zygisk_module_unloaded.asText()
                isRiru -> CoreR.string.suspend_text_riru.asText(CoreR.string.zygisk.asText())
                else -> CoreR.string.zygisk_external_notice.asText()
            }
    }
}

@Parcelize
class OnlineModuleSubject(
    override val module: OnlineModule,
    override val autoLaunch: Boolean,
    override val notifyId: Int = Notifications.nextId(),
) : Subject.Module() {
    override fun pendingIntent(context: Context) = FlashUtils.installIntent(context, file, notifyId)
}

class ModuleViewModel : AsyncLoadViewModel() {

    data class UiState(
        val loading: Boolean = true,
        val modules: List<ModuleItem> = emptyList(),
        val failed: Boolean = false,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // Keep the selected update across rotation without putting third-party metadata in saved state.
    internal val pendingOnlineModule = MutableStateFlow<OnlineModule?>(null)

    init {
        viewModelScope.launch {
            Info.isConnected.asFlow().collect {
                startLoading()
            }
        }
    }

    override suspend fun doLoadWork() {
        if (!Info.env.isActive) {
            _uiState.value = UiState(loading = false, failed = true)
            return
        }
        val previous = _uiState.value.modules.associateBy { it.module.base.name }
        val modules = try {
            withContext(Dispatchers.IO) {
                LocalModule.installed().map { module ->
                    val cached = previous[module.base.name]?.takeIf { module.sameUpdateSource(it.module) }
                    ModuleItem(module, updateInfo = cached?.updateInfo)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _uiState.value = UiState(loading = false, failed = true)
            return
        }
        _uiState.value = UiState(loading = false, modules = modules)
        // A state update may retry. Fetch each URL once, outside the update lambda.
        for (item in modules) {
            val module = item.module
            if (withContext(Dispatchers.IO) { module.fetch() }) {
                _uiState.update { state ->
                    state.copy(modules = state.modules.map {
                        if (it.module === module) it.copy(updateInfo = module.updateInfo) else it
                    })
                }
            }
        }
    }

    fun confirmLocalInstall(uri: Uri) {
        navigateTo(Route.Flash(Const.Value.FLASH_ZIP, uri.toString()))
    }

    fun runAction(id: String, name: String) {
        navigateTo(Route.Action(id, name))
    }

    private val changingModules = mutableSetOf<String>()

    private fun updateModule(item: ModuleItem, change: () -> Boolean) {
        if (!changingModules.add(item.module.base.name)) return
        viewModelScope.launch {
            try {
                val (success, refreshed) = withContext(Dispatchers.IO) {
                    runCatching {
                        val success = change()
                        success to item.copy(isEnabled = item.module.enable, isRemoved = item.module.remove)
                    }.getOrElse { false to item }
                }
                _uiState.update { state ->
                    state.copy(modules = state.modules.map {
                        if (it.module.base.name == item.module.base.name) {
                            it.copy(isEnabled = refreshed.isEnabled, isRemoved = refreshed.isRemoved)
                        } else it
                    })
                }
                if (!success) showSnackbar(CoreR.string.module_update_failed)
            } finally {
                changingModules.remove(item.module.base.name)
            }
        }
    }

    fun toggleEnabled(item: ModuleItem) = updateModule(item) {
        item.module.updateEnabled(!item.isEnabled)
    }

    fun toggleRemove(item: ModuleItem) = updateModule(item) {
        item.module.updateRemoved(!item.isRemoved)
    }
}
