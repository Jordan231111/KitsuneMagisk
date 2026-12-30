package com.topjohnwu.magisk.core

import android.app.KeyguardManager
import android.os.Build
import android.os.UserManager
import androidx.lifecycle.MutableLiveData
import com.topjohnwu.magisk.StubApk
import com.topjohnwu.magisk.core.ktx.getProperty
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.core.repository.NetworkService
import com.topjohnwu.magisk.core.repository.UpdateCache
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils.fastCmd
import com.topjohnwu.superuser.ShellUtils.fastCmdResult
import kotlinx.coroutines.Runnable

val isRunningAsStub get() = Info.stub != null

object Info {

    var stub: StubApk.Data? = null

    private val EMPTY_UPDATE = UpdateInfo()
    private val updateCache = UpdateCache()
    val update get() = updateCache.current ?: EMPTY_UPDATE

    val updateRevision get() = updateCache.revision

    suspend fun fetchUpdate(
        svc: NetworkService,
        refresh: Boolean = false,
        expectedRevision: Long? = null,
        onFailure: (Exception) -> Unit = {},
    ): UpdateInfo? = updateCache.fetch(refresh, expectedRevision, onFailure) { svc.fetchUpdate() }

    fun resetUpdate() {
        updateCache.clear()
    }

    var isRooted = false
    var hasMagiskState = false
        private set
    var isSystemMode = false
        private set
    var noDataExec = false
    var patchBootVbmeta = false

    @JvmStatic var env = Env()
        private set
    @JvmStatic var isSAR = false
        private set
    var legacySAR = false
        private set
    var isAB = false
        private set
    var slot = ""
        private set
    var isVendorBoot = false
        private set
    @JvmField val isZygiskEnabled = System.getenv("ZYGISK_ENABLED") == "1"
    @JvmStatic val isFDE get() = crypto == "block"
    @JvmStatic var ramdisk = false
        private set
    private var crypto = ""

    @JvmStatic val isEmulator =
        Build.DEVICE.contains("vsoc")
            || getProperty("ro.kernel.qemu", "0") == "1"
            || getProperty("ro.boot.qemu", "0") == "1"

    val isGooglebook get() =
        AppContext.packageManager.hasSystemFeature("com.google.desktop.gms")

    val isPixel get() = !isEmulator && !isGooglebook &&
        Build.BRAND.equals("google", ignoreCase = true) && Build.MODEL.startsWith("Pixel")

    val isHeadlessSystemUser: Boolean by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) UserManager.isHeadlessSystemUserMode()
        else getProperty("ro.fw.mu.headless_system_user", "false") in setOf("true", "1")
    }

    // Do not advertise support while a previous manager backend is installed.
    val usesHeadlessProfiles get() = isHeadlessSystemUser && env.matchesApp

    val isConnected = MutableLiveData(false)

    val showSuperUser: Boolean get() {
        if (usesHeadlessProfiles) return env.isActive && Const.USER_ID > 0
        return env.isActive && (Const.USER_ID == 0
                || Config.suMultiuserMode == Config.Value.MULTIUSER_MODE_USER)
    }

    val isDeviceSecure get() =
        AppContext.getSystemService(KeyguardManager::class.java).isDeviceSecure

    class Env(
        val versionString: String = "",
        val isDebug: Boolean = false,
        code: Int = -1,
        val identity: RuntimeIdentity? = null,
    ) {
        val versionCode = when {
            code < Const.Version.MIN_VERCODE -> -1
            isRooted -> code
            else -> -1
        }
        val isBelowMinimum = code in 1 until Const.Version.MIN_VERCODE
        val isUnsupported = isBelowMinimum || (code > 0 && identity?.isCompatible == false)
        val isActive = versionCode > 0 && !isUnsupported
        val matchesApp get() = identity?.matchesApp == true
    }

    fun init(shell: Shell) {
        hasMagiskState = false
        isSystemMode = false
        if (shell.isRoot) {
            val v = fastCmd(shell, "magisk -v").split(":")
            val versionCode = runCatching { fastCmd("magisk -V").toInt() }.getOrDefault(-1)
            env = Env(
                v[0], v.size >= 3 && v[2] == "D",
                versionCode,
                RuntimeIdentity.parse(fastCmd(shell, "magisk --daemon-version-json 2>/dev/null"))
            )
            Config.denyList = fastCmdResult(shell, "magisk --denylist status")
            hasMagiskState = versionCode > 0 || fastCmdResult(
                shell,
                "[ -e /data/adb/magisk ] || [ -L /data/adb/magisk ]"
            )
            isSystemMode = fastCmdResult(
                shell,
                "grep -qx 'SYSTEMMODE=true' /system/etc/init/magisk/config 2>/dev/null || " +
                    "grep -qx 'SYSTEMMODE=true' /data/adb/magisk/config 2>/dev/null || " +
                    "[ -f /data/adb/kitsune/system-mode/transaction.env ] || " +
                    "[ -f /data/adb/.kitsune-system-mode-setup-v1.env ] || " +
                    "[ -f /data/adb/.kitsune-system-mode-rollback-v1.env ]"
            )
        }

        val map = mutableMapOf<String, String>()
        val list = object : CallbackList<String>(Runnable::run) {
            override fun onAddElement(e: String) {
                val split = e.split("=")
                if (split.size >= 2) {
                    map[split[0]] = split[1]
                }
            }
        }
        shell.newJob().add("(app_init)").to(list).exec()

        fun getVar(name: String) = map[name] ?: ""
        fun getBool(name: String) = map[name].toBoolean()

        isSAR = getBool("SYSTEM_AS_ROOT")
        ramdisk = getBool("RAMDISKEXIST")
        isAB = getBool("ISAB")
        patchBootVbmeta = getBool("PATCHVBMETAFLAG")
        crypto = getVar("CRYPTOTYPE")
        slot = getVar("SLOT")
        legacySAR = getBool("LEGACYSAR")
        isVendorBoot = getBool("VENDORBOOT")

        // Default presets
        Config.recovery = getBool("RECOVERYMODE")
        Config.keepVerity = getBool("KEEPVERITY")
        Config.keepEnc = getBool("KEEPFORCEENCRYPT")
    }
}
