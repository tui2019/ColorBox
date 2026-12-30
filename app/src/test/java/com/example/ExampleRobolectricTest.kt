package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.core.BootGpuMode
import com.example.core.ContainerManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `app name matches ColorBox`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("ColorBox", context.getString(R.string.app_name))
    }

    @Test
    fun `container manager stages emulator cpu overlay cleanly`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mgr = ContainerManager(context)
        val container = mgr.createContainer(
            name = "Emulator Bring-up Test",
            profile = "ColorOS 17 • Emulator CPU Mode",
            gpuMode = BootGpuMode.EMULATOR_CPU_FALLBACK
        )
        val initRc = File(container.rootDir, "vendor/etc/init/init.cos.rc")
        assertTrue("Expected init.cos.rc overlay", initRc.exists())
        val content = initRc.readText()
        assertTrue("Expected swiftshader CPU fallback property", content.contains("ro.hardware.egl swiftshader"))
    }

    @Test
    fun `main screen opens OTA download dialog and switches to emulator CPU mode`() {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("download_ota_button").assertIsDisplayed()
        composeRule.onNodeWithTag("mode_emulator_cpu_chip").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("download_ota_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ota_tab_oplus").assertIsDisplayed()
        composeRule.onNodeWithTag("ota_tab_direct").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ota_direct_url_input").assertIsDisplayed()
    }

    @Test
    fun `logs screen exposes copy share and save actions`() {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_logs").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("copy_logs_button").assertIsDisplayed()
        composeRule.onNodeWithTag("share_logs_button").assertIsDisplayed()
        composeRule.onNodeWithTag("save_logs_button").assertIsDisplayed()
    }
}
