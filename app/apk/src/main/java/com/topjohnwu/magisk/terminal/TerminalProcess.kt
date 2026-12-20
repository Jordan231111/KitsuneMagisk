package com.topjohnwu.magisk.terminal

import android.os.Handler
import android.os.Looper
import android.os.Process
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.superuser.Shell
import timber.log.Timber
import java.io.File

private val busyboxPath: String by lazy {
    Shell.cmd("readlink /proc/self/exe").exec().out.firstOrNull()
        ?: "/data/adb/magisk/busybox"
}

private fun String.shellQuoted() = "'" + replace("'", "'\\''") + "'"

internal fun terminalCommand(
    busybox: String, cols: Int, rows: Int, command: String, statusPath: String
): String {
    val script = "export TERM=xterm-256color; stty cols $cols rows $rows 2>/dev/null; " +
        "(\n$command\n); result=\$?; printf '%s' \"\$result\" > ${statusPath.shellQuoted()}"
    // script launches the platform shell. Match ShellInit before ash starts.
    val bb = busybox.shellQuoted()
    val child = "ASH_STANDALONE=1 $bb sh -c ${script.shellQuoted()}"
    return "SHELL=/system/bin/sh $bb script -q -c ${child.shellQuoted()} /dev/null"
}

private val mainHandler = Handler(Looper.getMainLooper())
private var queuedAppends = 0

// Keep enqueue and the pending count together. A UI append can run immediately
// unless it would overtake bytes that a worker has already submitted.
private inline fun appendInOrder(crossinline action: () -> Unit) {
    synchronized(mainHandler) {
        if (Looper.myLooper() !== mainHandler.looper || queuedAppends > 0) {
            val posted = mainHandler.post {
                synchronized(mainHandler) { queuedAppends-- }
                action()
            }
            if (posted) queuedAppends++
            return
        }
    }
    action()
}

fun TerminalEmulator.appendOnMain(bytes: ByteArray, len: Int) {
    appendInOrder {
        append(bytes, len)
        onScreenUpdate?.invoke()
    }
}

fun TerminalEmulator.appendLineOnMain(line: String) {
    appendInOrder {
        val clear = if (inPlaceNewlines > 0) {
            "\r\u001b[${inPlaceNewlines}A\u001b[J"
        } else {
            "\r\u001b[2K"
        }
        val text = if (line.startsWith('\r')) {
            val content = line.substring(1)
            inPlaceNewlines = content.count { it == '\n' }
            "$clear${content.replace("\n", "\r\n")}"
        } else {
            inPlaceNewlines = 0
            "$clear$line\r\n"
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        append(bytes, bytes.size)
        onScreenUpdate?.invoke()
    }
}

/**
 * Run a command as root inside a PTY (via busybox script).
 * Reads raw bytes from the process and feeds them to the terminal emulator.
 * Must be called from a background thread.
 * Returns true if the command exits with code 0.
 */
fun runSuCommand(emulator: TerminalEmulator, command: String): Boolean {
    var statusFile: File? = null
    return try {
        val (cols, rows) = emulator.windowSize()
        val result = File.createTempFile("terminal-", ".status", AppContext.cacheDir)
        statusFile = result
        // BusyBox script discards its child's status. Keep it outside the PTY,
        // using the caller's mount namespace even when su uses a global view.
        val statusPath = "/proc/" + Process.myPid() + "/root" + result.absolutePath
        val process = ProcessBuilder(
            "su", "-c", terminalCommand(busyboxPath, cols, rows, command, statusPath)
        ).redirectErrorStream(true).start()

        process.outputStream.close()

        val buffer = ByteArray(4096)
        process.inputStream.use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                emulator.appendOnMain(buffer.copyOf(n), n)
            }
        }

        process.waitFor() == 0 && result.readText().trim() == "0"
    } catch (e: Exception) {
        Timber.e(e, "runSuCommand failed")
        emulator.appendLineOnMain("! Error: ${e.message}")
        false
    } finally {
        statusFile?.delete()
    }
}
