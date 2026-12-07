package com.topjohnwu.magisk.core.model

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

internal object SystemModeStatus {
    private const val MAX_BYTES = 65536
    private val unsafeMode = OsConstants.S_IWGRP or OsConstants.S_IWOTH
    private val persistentFiles = listOf("magisk", "magisk.rc", "hw/magisk.rc",
        "00-kitsune-magisk-rescue.rc", "hw/00-kitsune-magisk-rescue.rc",
        ".kitsune-system-mode-rescue", "hw/.kitsune-system-mode-rescue")

    private fun stat(file: File) = try {
        Os.lstat(file.path)
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.ENOENT) throw e
        null
    }

    fun hasPersistentFiles(init: File, visibleOnly: Boolean = false) = persistentFiles.any {
        try {
            stat(File(init, it)) != null
        } catch (e: ErrnoException) {
            if (!visibleOnly) throw e
            false
        }
    }

    fun read(adb: File, init: File, owner: Int): String {
        try {
            val kitsune = File(adb, "kitsune")
            val state = File(kitsune, "system-mode")
            for (dir in listOf(adb, kitsune, state)) {
                val metadata = stat(dir) ?: break
                if (!OsConstants.S_ISDIR(metadata.st_mode) || metadata.st_uid != owner ||
                    metadata.st_mode and unsafeMode != 0) return "UNKNOWN"
                if (dir == state) return readReceipt(File(dir, "transaction.env"), owner)
            }
            val entries = if (stat(adb) == null) emptyList() else adb.list()?.asList() ?: return "UNKNOWN"
            if (entries.any { it.startsWith(".kitsune-system-mode-") &&
                        (it.endsWith(".env") || it.endsWith(".env.new")) }) return "UNKNOWN"
            return if (hasPersistentFiles(init)) ManagerDiagnostics.MISSING_RECEIPT else "ABSENT"
        } catch (e: ErrnoException) {
            return if (e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM)
                ManagerDiagnostics.UNAUTHORIZED else "UNKNOWN"
        } catch (_: IOException) {
            return "UNKNOWN"
        }
    }

    private fun readReceipt(file: File, owner: Int): String {
        val entry = stat(file) ?: return "UNKNOWN"
        if (!OsConstants.S_ISREG(entry.st_mode)) return "UNKNOWN"
        val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        try {
            val pinned = Os.fstat(fd)
            if (!OsConstants.S_ISREG(pinned.st_mode) || pinned.st_uid != owner ||
                pinned.st_mode and unsafeMode != 0 || pinned.st_size !in 1L..MAX_BYTES.toLong())
                return "UNKNOWN"
            val bytes = ByteArray(pinned.st_size.toInt() + 1)
            var used = 0
            while (used < bytes.size) {
                val n = Os.read(fd, bytes, used, bytes.size - used)
                if (n == 0) break
                used += n
            }
            if (used != pinned.st_size.toInt() || bytes[used - 1] != '\n'.code.toByte()) return "UNKNOWN"
            return ManagerDiagnostics.parseTransaction(String(bytes, 0, used - 1, Charsets.US_ASCII).split('\n'))
        } finally {
            Os.close(fd)
        }
    }
}
