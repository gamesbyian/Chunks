package io.github.gamesbyian.chunks

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalTransferConditionsInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun reviewedPowerConditionsFollowAndroidBatteryTransitions() {
        val test = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksDisposableBattery") == "true")
        assumeTrue(shell("getprop ro.kernel.qemu").trim() == "1")
        val context = test.targetContext
        val store = LocalTransferConditionStore(context)
        val previous = store.read()
        try {
            assertTrue(store.save(previous, LocalTransferConditions()))
            shell("dumpsys battery unplug")
            shell("dumpsys battery set status 3")
            shell("dumpsys battery set level 30")
            rule.waitUntil(10_000) {
                val reading = DeviceTransferConditions.read(context)
                reading.charging == false && reading.batteryPercent == 30
            }

            rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
            openDownloads()
            rule.onNodeWithText("Require charging").performScrollTo().performClick()
            rule.onNode(hasText("Minimum battery percent") and hasSetTextAction())
                .performScrollTo().performTextReplacement("60")
            rule.onNodeWithText("Review transfer conditions").performScrollTo().assertIsEnabled().performClick()
            assertFalse("Preview does not change the saved policy", store.read().enabled)
            rule.onNodeWithText("Apply transfer conditions").performScrollTo().performClick()
            awaitText("Transfer conditions saved.")
            assertEquals(LocalTransferConditions(requireCharging = true, minimumBatteryPercent = 60), store.read())
            awaitText("Waiting for charging, battery at 60% or higher.")

            shell("dumpsys battery set ac 1")
            shell("dumpsys battery set status 2")
            shell("dumpsys battery set level 80")
            rule.waitUntil(10_000) {
                val reading = DeviceTransferConditions.read(context)
                reading.charging == true && reading.batteryPercent == 80
            }
            awaitText("Current conditions are met.")
            rule.onNodeWithText("All options").performScrollTo().performClick()
            openDownloads()
            awaitText("Current conditions are met.")
            assertEquals(LocalTransferConditions(requireCharging = true, minimumBatteryPercent = 60), store.read())
        } finally {
            try {
                shell("dumpsys battery reset")
            } finally {
                assertTrue(store.save(store.read(), previous))
            }
        }
    }

    @Test fun reviewedWifiConditionFollowsTheObservedAndroidDefaultRoute() {
        val test = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksDisposableNetwork") == "true")
        assumeTrue(shell("getprop ro.kernel.qemu").trim() == "1")
        val wifiBefore = shell("settings get global wifi_on").trim()
        assertTrue("An exact Android Wi-Fi setting is required before changing it", wifiBefore in setOf("0", "1"))
        val context = test.targetContext
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        fun currentRouteIsWifi(): Boolean =
            connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        val store = LocalTransferConditionStore(context)
        val previous = store.read()
        try {
            assertTrue(store.save(previous, LocalTransferConditions()))
            shell("svc wifi disable")
            rule.waitUntil(30_000) { !currentRouteIsWifi() }
            rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
            openDownloads()
            rule.onNodeWithText("Require Wi-Fi").performScrollTo().performClick()
            rule.onNodeWithText("Review transfer conditions").performScrollTo().assertIsEnabled().performClick()
            assertFalse("Inspecting the proposed settings has no policy effect", store.read().enabled)
            rule.onNodeWithText("Apply transfer conditions").performScrollTo().performClick()
            awaitText("Transfer conditions saved.")
            awaitText("Waiting for Wi-Fi.")
            assertEquals(LocalTransferConditions(requireWifi = true), store.read())

            shell("svc wifi enable")
            rule.waitUntil(45_000) { currentRouteIsWifi() }
            awaitText("Current conditions are met.")
            shell("svc wifi disable")
            rule.waitUntil(30_000) { !currentRouteIsWifi() }
            awaitText("Waiting for Wi-Fi.")
            assertEquals(LocalTransferConditions(requireWifi = true), store.read())
        } finally {
            try {
                shell(if (wifiBefore == "1") "svc wifi enable" else "svc wifi disable")
                rule.waitUntil(10_000) { shell("settings get global wifi_on").trim() == wifiBefore }
            } finally {
                assertTrue(store.save(store.read(), previous))
            }
        }
    }

    private fun openDownloads() {
        rule.onNodeWithTag(OptionsCategory.DOWNLOADS.tag).performScrollTo().performClick()
        awaitText("Transfer conditions")
    }

    private fun awaitText(text: String) {
        rule.waitUntil(15_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
    }
}
