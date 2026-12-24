package com.topjohnwu.magisk.core.su

import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.utils.RootUtils
import com.topjohnwu.magisk.core.data.magiskdb.PolicyDao
import com.topjohnwu.magisk.core.ktx.getPackageInfo
import com.topjohnwu.magisk.core.model.su.SuPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream

internal fun canAnswerInProfile(requestUser: Int, managerUser: Int, unlocked: Boolean, foreground: Boolean) =
    managerUser > 0 && requestUser == managerUser && unlocked && foreground

internal fun canAnswerRequest(requestUser: Int): Boolean {
    if (!Info.isHeadlessSystemUser) return true
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
    val users = AppContext.getSystemService(UserManager::class.java) ?: return false
    val lock = AppContext.getSystemService(KeyguardManager::class.java) ?: return false
    return try {
        val unlocked = users.isUserUnlocked && !lock.isDeviceLocked
        val foreground = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || users.isUserForeground
        canAnswerInProfile(requestUser, Const.USER_ID, unlocked, foreground)
    } catch (_: SecurityException) {
        // A user switch can withdraw access between the two checks.
        false
    }
}

class SuRequestHandler(
    val pm: PackageManager,
    @Suppress("UNUSED_PARAMETER") policyDB: PolicyDao
) {
    private var socket: LocalSocket? = null
    private var responded = false
    var requiresAuthentication = true
        private set
    var userId = 0
        private set
    var expiresAt = 0L
        private set
    lateinit var pkgInfo: PackageInfo
        private set

    // The daemon supplies authoritative metadata over a single-use connection.
    // Untrusted launcher extras cannot choose a UID or persist a policy.
    suspend fun start(intent: Intent): Boolean = withContext(Dispatchers.IO) {
        try {
            val path = intent.getStringExtra("socket") ?: return@withContext false
            require(path.matches(Regex("/[^\\n]+/\\.magisk/su_[0-9]+_[0-9]+")))
            val connection = LocalSocket().also { socket = it }
            connection.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            connection.soTimeout = 5000
            require(connection.peerCredentials.uid == 0)
            val input = DataInputStream(connection.inputStream)
            require(input.readInt() == 0x4b535531)
            val uid = input.readInt()
            val pid = input.readInt()
            val auth = input.readInt()
            val remaining = input.readInt()
            require(uid > 0 && pid > 0 && auth in 0..1 && remaining in 1..70000)
            requiresAuthentication = auth == 1 || Config.suAuth
            expiresAt = SystemClock.elapsedRealtime() + remaining - 1000
            userId = uid / 100000
            require(canAnswerRequest(userId))
            pkgInfo = requestPackage(uid, pid)
            if (Info.isHeadlessSystemUser) require(pkgInfo.applicationInfo?.uid == uid)
            if (pkgInfo.packageName == BuildConfig.APP_PACKAGE_NAME) {
                respond(SuPolicy.DENY, -1)
                return@withContext false
            }
            when {
                Config.suAutoResponse == Config.Value.SU_AUTO_DENY -> {
                    respond(SuPolicy.DENY, 0)
                    false
                }
                Config.suAutoResponse == Config.Value.SU_AUTO_ALLOW && !requiresAuthentication -> {
                    respond(SuPolicy.ALLOW, 0)
                    false
                }
                else -> true
            }
        } catch (e: Exception) {
            Timber.e(e, "Cannot open SU consent request")
            close()
            false
        }
    }

    private fun requestPackage(uid: Int, pid: Int): PackageInfo {
        runCatching { pm.getPackageInfo(uid, pid) }.getOrNull()?.let { return it }
        // Owner-managed requests can originate in a profile unavailable to the
        // owner's PackageManager. Resolve the actual UID through our root service.
        val packages = RootUtils.getPackagesForUid(uid)?.takeIf { it.isNotEmpty() }
            ?: throw PackageManager.NameNotFoundException()
        if (packages.size == 1) {
            val name = packages.single()
            return runCatching {
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    PackageManager.MATCH_UNINSTALLED_PACKAGES
                } else {
                    PackageManager.GET_UNINSTALLED_PACKAGES
                }
                pm.getPackageInfo(name, flags)
            }.getOrElse {
                PackageInfo().apply {
                    packageName = name
                    applicationInfo = android.content.pm.ApplicationInfo().apply {
                        packageName = name
                        this.uid = uid
                        nonLocalizedLabel = name
                    }
                }
            }
        }
        return PackageInfo().apply { sharedUserId = packages.sorted().joinToString(", ") }
    }

    suspend fun respond(action: Int, time: Long, authenticated: Boolean = false) =
        withContext(Dispatchers.IO) {
            val connection = synchronized(this@SuRequestHandler) {
                if (responded) return@withContext
                responded = true
                socket
            } ?: return@withContext
            try {
                require(SystemClock.elapsedRealtime() < expiresAt)
                require(action == SuPolicy.DENY || canAnswerRequest(userId))
                require(action == SuPolicy.DENY || !requiresAuthentication || authenticated)
                val policy = if (action == SuPolicy.ALLOW && Config.suRestrict) SuPolicy.RESTRICT else action
                connection.soTimeout = 3000
                DataOutputStream(connection.outputStream).apply {
                    writeInt(policy)
                    writeInt(if (time < 0) -1 else Math.multiplyExact(time, 60).toInt())
                    writeInt(if (authenticated) 1 else 0)
                    flush()
                }
                require(DataInputStream(connection.inputStream).readInt() == policy)
                SuEvents.notifyPolicyChanged()
            } catch (e: Exception) {
                Timber.e(e, "SU consent was not accepted")
            } finally {
                close()
            }
        }

    fun close() {
        runCatching { socket?.close() }
        socket = null
    }
}
