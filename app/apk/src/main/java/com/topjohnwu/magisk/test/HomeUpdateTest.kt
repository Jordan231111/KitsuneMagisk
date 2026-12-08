package com.topjohnwu.magisk.test

import android.content.Intent
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.cmp
import com.topjohnwu.magisk.ui.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import com.topjohnwu.magisk.core.R as CoreR

@Keep
@RunWith(AndroidJUnit4::class)
class HomeUpdateTest : BaseTest {
    @Test fun failedCheckExplainsRecoveryAndOffersRefresh() {
        val prefs = Config.prefs
        val channel = prefs.all[Config.Key.RELEASE_CHANNEL] as Int?
        val url = prefs.getString(Config.Key.CUSTOM_CHANNEL, null)
        val component = MainActivity::class.java.cmp(appContext.packageName).flattenToString()
        try {
            Config.updateChannel = Config.Value.CUSTOM_CHANNEL
            Config.customChannelUrl = "invalid:stable.json"
            Info.resetUpdate()
            // Discard a warm Home view model and any lookup already running under the previous channel.
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            val result = AutoCloseInputStream(uiAutomation.executeShellCommand(
                "am start -f $flags -n $component -a ${Intent.ACTION_MAIN} -c ${Intent.CATEGORY_LAUNCHER} " +
                    "--es ${Const.Key.OPEN_SECTION} ${Const.Nav.HOME}"
            )).reader().use { it.readText() }
            val home = By.selected(true).hasDescendant(By.text(appContext.getString(CoreR.string.section_home)))
            assertTrue("Could not open Home: $result", device.wait(Until.hasObject(home), 30000))
            val refresh = appContext.getString(CoreR.string.manager_refresh)
            val unavailable = appContext.getString(CoreR.string.update_unavailable)
            assertHomeLabel(device, uiAutomation, appContext.packageName, refresh, click = true)
            assertHomeLabel(device, uiAutomation, appContext.packageName, unavailable)
        } finally {
            val edit = prefs.edit()
            if (channel == null) edit.remove(Config.Key.RELEASE_CHANNEL)
            else edit.putInt(Config.Key.RELEASE_CHANNEL, channel)
            edit.putString(Config.Key.CUSTOM_CHANNEL, url).commit()
            Info.resetUpdate()
            device.pressBack()
            device.pressHome()
        }
    }
}
