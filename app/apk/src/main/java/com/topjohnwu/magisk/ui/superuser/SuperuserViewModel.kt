package com.topjohnwu.magisk.ui.superuser

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES
import android.graphics.drawable.Drawable
import android.os.Process
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.AsyncLoadViewModel
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.data.magiskdb.PolicyDao
import com.topjohnwu.magisk.core.ktx.getLabel
import com.topjohnwu.magisk.core.model.su.SuPolicy
import com.topjohnwu.magisk.core.su.SuEvents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

// Changing a restriction is never consent to create a grant.
internal fun SuPolicy.changedRestriction(): Int? = when (policy) {
    SuPolicy.ALLOW -> SuPolicy.RESTRICT
    SuPolicy.RESTRICT -> SuPolicy.ALLOW
    else -> null
}

internal fun SuPolicy.changedAccess(restrictByDefault: Boolean): Int? = when (policy) {
    SuPolicy.ALLOW, SuPolicy.RESTRICT -> SuPolicy.DENY
    SuPolicy.DENY -> if (restrictByDefault) SuPolicy.RESTRICT else SuPolicy.ALLOW
    else -> null
}

data class PolicyItem(
    val policy: SuPolicy,
    val packageName: String,
    val isSharedUid: Boolean,
    val icon: Drawable,
    val appName: String,
) {
    val title get() = appName
    val isEnabled get() = policy.policy == SuPolicy.ALLOW || isRestricted
    val isRestricted get() = policy.policy == SuPolicy.RESTRICT
}

class SuperuserViewModel(
    private val db: PolicyDao
) : AsyncLoadViewModel() {

    var authenticate: (onSuccess: () -> Unit) -> Unit = {}

    init {
        @OptIn(FlowPreview::class)
        viewModelScope.launch {
            SuEvents.policyChanged.debounce(500).collect { reload() }
        }
    }

    data class UiState(
        val loading: Boolean = true,
        val error: Boolean = false,
        val policies: List<PolicyItem> = emptyList(),
        val suRestrict: Boolean = Config.suRestrict,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // Read and publish each snapshot in order with edits. Authentication
    // stays outside this lock, and the database still rejects stale edits.
    private val policyChanges = Mutex()

    override suspend fun doLoadWork() {
        policyChanges.withLock { refreshPolicies() }
    }

    @SuppressLint("InlinedApi")
    private suspend fun refreshPolicies() {
        if (!Info.showSuperUser) {
            _uiState.update { it.copy(loading = false, policies = emptyList(), error = false) }
            return
        }
        // Keep the existing rows and their scroll position through a refresh.
        _uiState.update { it.copy(error = false) }
        try {
            withContext(Dispatchers.IO) {
                db.deleteOutdated()
                db.delete(AppContext.applicationInfo.uid)
                val policies = ArrayList<PolicyItem>()
                val pm = AppContext.packageManager
                for (policy in db.fetchAll()) {
                    val pkgs =
                        if (policy.uid == Process.SYSTEM_UID) arrayOf("android")
                        else pm.getPackagesForUid(policy.uid)
                    if (pkgs == null) {
                        policies.add(unresolvedPolicy(policy))
                        continue
                    }
                    val map = pkgs.mapNotNull { pkg ->
                        try {
                            val info = pm.getPackageInfo(pkg, MATCH_UNINSTALLED_PACKAGES)
                            PolicyItem(
                                policy = policy,
                                packageName = info.packageName,
                                isSharedUid = info.sharedUserId != null,
                                icon = info.applicationInfo?.loadIcon(pm) ?: pm.defaultActivityIcon,
                                appName = info.applicationInfo?.getLabel(pm) ?: info.packageName,
                            )
                        } catch (_: PackageManager.NameNotFoundException) {
                            null
                        }
                    }
                    if (map.isEmpty()) {
                        policies.add(unresolvedPolicy(policy))
                        continue
                    }
                    policies.addAll(map)
                }
                policies.sortWith(compareBy(
                    { it.appName.lowercase(Locale.ROOT) },
                    { it.packageName }
                ))
                _uiState.update { it.copy(loading = false, policies = policies, suRestrict = Config.suRestrict) }
            }
        } catch (_: java.io.IOException) {
            _uiState.update { it.copy(loading = false, error = true) }
        }
    }

    private fun unresolvedPolicy(policy: SuPolicy) = PolicyItem(
        policy, "UID ${policy.uid}", false, AppContext.packageManager.defaultActivityIcon,
        "UID ${policy.uid}"
    )

    fun refreshSuRestrict() {
        _uiState.update { it.copy(suRestrict = Config.suRestrict) }
    }

    val requiresAuth get() = Config.suAuth

    private fun editPolicy(action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                policyChanges.withLock { action() }
            } catch (_: java.io.IOException) {
                showSnackbar(R.string.hide_operation_error)
                reload()
            }
        }
    }

    fun performDelete(item: PolicyItem, onDeleted: () -> Unit = {}) {
        editPolicy {
            db.delete(item.policy.uid)
            _uiState.update { state ->
                state.copy(policies = state.policies.filter { it.policy.uid != item.policy.uid })
            }
            onDeleted()
        }
    }

    private fun update(item: PolicyItem, updated: SuPolicy, message: Int) = editPolicy {
        db.edit(item.policy, updated)
        _uiState.update { state ->
            state.copy(policies = state.policies.map {
                if (it.policy.uid == item.policy.uid) it.copy(policy = updated) else it
            })
        }
        showSnackbar(AppContext.getString(message, item.appName))
    }

    fun updateNotify(item: PolicyItem) {
        val enabled = !item.policy.notification
        update(item, item.policy.copy(notification = enabled),
            if (enabled) R.string.su_snack_notif_on else R.string.su_snack_notif_off)
    }

    fun updateLogging(item: PolicyItem) {
        val enabled = !item.policy.logging
        update(item, item.policy.copy(logging = enabled),
            if (enabled) R.string.su_snack_log_on else R.string.su_snack_log_off)
    }

    private fun updatePolicy(item: PolicyItem, newPolicy: Int) {
        fun updateState() = update(item, item.policy.copy(policy = newPolicy),
            if (newPolicy >= SuPolicy.ALLOW) R.string.su_snack_grant else R.string.su_snack_deny)
        if (Config.suAuth) authenticate { updateState() } else updateState()
    }

    fun togglePolicy(item: PolicyItem) {
        val newPolicy = item.policy.changedAccess(Config.suRestrict) ?: return
        updatePolicy(item, newPolicy)
    }

    fun toggleRestrict(item: PolicyItem) {
        val newPolicy = item.policy.changedRestriction() ?: return
        updatePolicy(item, newPolicy)
    }
}
