package com.topjohnwu.magisk.core.utils

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Binder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.core.content.getSystemService
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.model.ManagerDiagnostics
import com.topjohnwu.magisk.core.model.SystemModeStatus
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils
import com.topjohnwu.superuser.ipc.RootService
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.locks.AbstractQueuedSynchronizer

class RootUtils(stub: Any?) : RootService() {

    private val className: String = stub?.javaClass?.name ?: javaClass.name
    private lateinit var am: ActivityManager

    constructor() : this(null)

    init {
        Timber.plant(object : Timber.DebugTree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                super.log(priority, "Magisk", message, t)
            }
        })
    }

    override fun onCreate() {
        am = getSystemService()!!
        Runtime.getRuntime().addShutdownHook(Thread {
            synchronized(this) {
                // Finish an active transaction before exiting, without tearing
                // down ART while Binder threads can still enter the VM.
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        })
    }

    override fun getComponentName(): ComponentName {
        return ComponentName(packageName, className)
    }

    override fun onBind(intent: Intent): IBinder {
        return object : IRootUtils.Stub() {
            override fun getSystemModeStatus(): String {
                if (Binder.getCallingUid() != applicationInfo.uid || Os.getuid() != 0)
                    return ManagerDiagnostics.UNAUTHORIZED
                return SystemModeStatus.read(File("/data/adb"), File("/system/etc/init"), 0)
            }

            override fun getPackagesForUid(uid: Int): Array<String>? {
                if (Binder.getCallingUid() != applicationInfo.uid || uid <= 0) return null
                return safe(null) { packageManager.getPackagesForUid(uid) }
            }
            override fun getAppProcess(pid: Int) = safe(null) { getAppProcessImpl(pid) }
            override fun getFileSystem(): IBinder = FileSystemManager.getService()
            override fun addSystemlessHosts() = safe(false) { addSystemlessHostsImpl() }
            override fun runSystemMode(
                action: String, directory: String, apk: String, output: ParcelFileDescriptor
            ): Int = ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream ->
                if (Binder.getCallingUid() != applicationInfo.uid)
                    return@use -1
                safe(-1) { runSystemModeImpl(action, directory, apk, stream) }
            }
            override fun uninstallSelf() {
                if (Binder.getCallingUid() == applicationInfo.uid) {
                    ProcessBuilder("/system/bin/pm", "uninstall", packageName).start()
                }
            }
        }
    }

    @Synchronized
    private fun runSystemModeImpl(
        action: String, directory: String, apk: String, output: OutputStream
    ): Int {
        if (action !in setOf("install", "uninstall", "recover"))
            return -1
        val dir = File(directory)
        val allowed = mutableSetOf(
            File(filesDir.parent, Const.SYSTEM_MODE_INSTALL_DIR).canonicalPath, Const.TMPDIR)
        if (Build.VERSION.SDK_INT >= 24) {
            allowed += File(createDeviceProtectedStorageContext().filesDir.parent,
                Const.SYSTEM_MODE_INSTALL_DIR).canonicalPath
        }
        if (!dir.isAbsolute || !dir.isDirectory || dir.canonicalPath !in allowed)
            return -1
        val busybox = File(dir, "busybox").path
        val command = mutableListOf(busybox, "unshare", "-m", busybox, "sh",
            File(dir, "kitsune_system_install.sh").path, action, dir.path)
        if (action == "install") {
            if (!File(apk).isFile) return -1
            command += apk
        }
        // This process already runs as root. A fresh sh child does not depend
        // on the su session whose daemon the transaction deliberately stops.
        val process = ProcessBuilder(command).directory(File("/"))
            .redirectErrorStream(true).apply { environment()["ASH_STANDALONE"] = "1" }.start()
        process.outputStream.close()
        var connected = true
        process.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (connected) {
                    try {
                        output.write(buffer, 0, count)
                        output.flush()
                    } catch (_: IOException) {
                        // Losing the UI must not interrupt a durable transaction.
                        connected = false
                    }
                }
            }
        }
        return process.waitFor()
    }

    private fun getAppProcessImpl(_pid: Int): ActivityManager.RunningAppProcessInfo? {
        val procList = am.runningAppProcesses
        var pid = _pid
        while (pid > 1) {
            val proc = procList.find { it.pid == pid }
            if (proc != null)
                return proc

            // Stop find when root process
            if (Os.stat("/proc/$pid").st_uid == 0) {
                return null
            }

            // Find PPID
            File("/proc/$pid/status").useLines {
                val line = it.find { l -> l.startsWith("PPid:") } ?: return null
                pid = line.substring(5).trim().toInt()
            }
        }
        return null
    }

    private fun addSystemlessHostsImpl(): Boolean {
        val module = File(Const.MODULE_PATH, "hosts")
        if (module.exists()) return true
        val hosts = File(module, "system/etc/hosts")
        if (hosts.parentFile?.mkdirs() != true) return false
        File(module, "module.prop").outputStream().writer().use {
            it.write("""
                id=hosts
                name=Systemless Hosts
                version=1.0
                versionCode=1
                author=Magisk
                description=Magisk app built-in systemless hosts module
            """.trimIndent())
        }
        File("/system/etc/hosts").copyTo(hosts)
        File(module, "update").createNewFile()
        return true
    }

    object Connection : AbstractQueuedSynchronizer(), ServiceConnection {
        init {
            state = 1
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            Timber.d("onServiceConnected")
            IRootUtils.Stub.asInterface(service).let {
                connectedService.value = it
                fs = FileSystemManager.getRemote(it.fileSystem)
            }
            releaseShared(1)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            state = 1
            connectedService.value = null
            bind(Intent().setComponent(name), this)
        }

        override fun tryAcquireShared(acquires: Int) = if (state == 0) 1 else -1

        override fun tryReleaseShared(releases: Int): Boolean {
            // Decrement count; signal when transition to zero
            while (true) {
                val c = state
                if (c == 0)
                    return false
                val n = c - 1
                if (compareAndSetState(c, n))
                    return n == 0
            }
        }

        fun await() {
            if (!Info.isRooted)
                return
            if (!ShellUtils.onMainThread()) {
                acquireSharedInterruptibly(1)
            } else if (state != 0) {
                throw IllegalStateException("Cannot await on the main thread")
            }
        }
    }

    companion object {
        var bindTask: Shell.Task? = null
        var fs: FileSystemManager = FileSystemManager.getLocal()
            get() {
                Connection.await()
                return field
            }
            private set
        private val connectedService = MutableStateFlow<IRootUtils?>(null)
        val hasConnectedService get() = connectedService.value != null
        val serviceConnections = connectedService.map { it != null }.distinctUntilChanged()
        private val obj: IRootUtils?
            get() {
                Connection.await()
                return connectedService.value
            }

        fun connectedSystemModeStatus(): String? = safe(null) { connectedService.value?.systemModeStatus }

        fun getPackagesForUid(uid: Int) = safe(null) { obj?.getPackagesForUid(uid) }

        fun getAppProcess(pid: Int) = safe(null) { obj?.getAppProcess(pid) }

        suspend fun addSystemlessHosts() =
            withContext(Dispatchers.IO) { safe(false) { obj?.addSystemlessHosts() ?: false } }

        suspend fun runSystemMode(
            action: String, directory: String, apk: String, output: (String) -> Unit
        ): Int? = withContext(NonCancellable + Dispatchers.IO) {
            coroutineScope {
                val pipe = ParcelFileDescriptor.createPipe()
                val reader = async(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).bufferedReader().useLines {
                        it.forEach(output)
                    }
                }
                val result = try {
                    safe<Int?>(null) { obj?.runSystemMode(action, directory, apk, pipe[1]) }
                } finally {
                    pipe[1].close()
                }
                reader.await()
                result?.takeIf { it >= 0 }
            }
        }

        fun uninstallSelf() = safe(Unit) { obj?.uninstallSelf(); Unit }

        private inline fun <T> safe(default: T, block: () -> T): T {
            return try {
                block()
            } catch (e: Throwable) {
                // The process died unexpectedly
                Timber.e(e)
                default
            }
        }
    }
}
