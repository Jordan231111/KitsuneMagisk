package com.topjohnwu.magisk.test

import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@Keep
@RunWith(AndroidJUnit4::class)
class PreinitShellTest : BaseTest {
    @Test
    fun androidShellRecoversIncompleteSnapshot() = runProbe(wrappedLock = false)

    @Test
    fun androidShellRecoversWithBusyBoxWrapper() = runProbe(wrappedLock = true)

    private fun runProbe(wrappedLock: Boolean) {
        val root = File(appContext.cacheDir, "preinit-${UUID.randomUUID()}")
        assertTrue(root.mkdir())
        try {
            val utilities = appContext.assets.open("util_functions.sh")
                .bufferedReader().use { it.readText() }
            val app = appContext.assets.open("app_functions.sh")
                .bufferedReader().use { it.readText() }
            val snapshot = utilities.substring(
                utilities.indexOf("migrate_stock_backups()"), utilities.indexOf("set_perm()")
            ).replace("/debug_ramdisk", "\$ROOT/runtime")
                .replace("/data", "\$ROOT")
                .replace("/cache", "\$ROOT/cache")
            val ota = app.substring(app.indexOf("check_ota_slot()"), app.indexOf("adb_pm_install()"))
                .replace("/data/adb", "\$ROOT/adb")
                .replace("\$MAGISKBIN/bootctl", "fixture_bootctl")
            val commands = mutableListOf(
                "awk", "cat", "chmod", "cmp", "cp", "df", "find", "fsync", "grep", "ln",
                "mkdir", "mktemp", "mv", "readlink", "rm", "sha256sum", "stat", "sync", "touch"
            )
            if (wrappedLock) commands.add("flock")
            File(root, "functions.sh").writeText(snapshot + ota + commands.joinToString("\n", "\n") {
                "$it() { \"\$BB\" $it \"\$@\"; }"
            })
            val script = File(root, "probe.sh")
            testContext.assets.open("preinit_probe.sh").use { input ->
                script.outputStream().use { input.copyTo(it) }
            }
            val busybox = File(appContext.applicationInfo.nativeLibraryDir, "libbusybox.so")
            assertTrue(busybox.canExecute())
            val process = ProcessBuilder(busybox.path, "timeout", "30", "/system/bin/sh",
                script.path, root.path, busybox.path)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val status = process.waitFor()
            assertEquals(output, 0, status)
            assertTrue(output, output.contains("PASS preinit recovery, disabled modules, OTA and lock lifetime"))
        } finally {
            assertTrue(root.deleteRecursively())
        }
    }
}
