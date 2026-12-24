package com.topjohnwu.magisk.test

import android.os.ParcelFileDescriptor.AutoCloseInputStream
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@Keep
@RunWith(AndroidJUnit4::class)
class PreinitShellTest : BaseTest {
    @Test
    fun androidShellRecoversIncompleteSnapshot() = runProbe("direct")

    @Test
    fun androidShellRecoversWithBusyBoxWrapper() = runProbe("wrapped")

    private fun shell(command: String) =
        AutoCloseInputStream(uiAutomation.executeShellCommand(command)).bufferedReader().use {
            it.readText().trim()
        }

    private fun runProbe(mode: String) {
        // Android 6 disallows directory locks in an app's cache. The test shell
        // can exercise the real locks without root or access to pre-init storage.
        val manager = appContext.applicationInfo
        val busybox = File(manager.nativeLibraryDir, "libbusybox.so")
        val root = shell("$busybox mktemp -d /data/local/tmp/kitsune-preinit.XXXXXXXX")
        check(Regex("/data/local/tmp/kitsune-preinit\\.[a-zA-Z0-9]{8}").matches(root)) { root }
        try {
            val apk = testContext.applicationInfo.sourceDir
            val probe = "assets/preinit_probe.sh"
            shell("$busybox unzip -o $apk $probe -d $root")
            val output = shell(
                "$busybox timeout 30 /system/bin/sh $root/$probe $root $busybox " +
                    "${manager.sourceDir} $mode"
            )
            assertTrue(output, output.endsWith("PASS preinit recovery, disabled modules, OTA and lock lifetime"))
        } finally {
            shell("$busybox rm -rf $root")
        }
    }
}
