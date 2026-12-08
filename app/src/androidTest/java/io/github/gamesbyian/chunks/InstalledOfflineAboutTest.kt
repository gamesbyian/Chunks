package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.net.ConnectivityManager
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledOfflineAboutTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun offlineHelpReleaseNotesAndTheReviewedDiagnosticCopyWorkFromOptions() {
        val activity = rule.activity
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val connectivity = activity.getSystemService(ConnectivityManager::class.java)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        rule.waitUntil(15_000) {
            if (!activity.hasWindowFocus()) dismissExactUnrelatedSystemAnr(device)
            activity.hasWindowFocus() && connectivity.activeNetwork == null
        }
        val existing = "Unrelated clipboard text"
        rule.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", existing)) }

        fun open(node: SemanticsNodeInteraction) {
            rule.waitUntil(15_000) {
                runCatching { node.performScrollTo().assertIsEnabled() }.isSuccess
            }
            node.performClick()
        }

        rule.onNodeWithText("Options").performClick()
        open(rule.onNodeWithTag(OptionsCategory.ABOUT.tag))
        open(rule.onNodeWithText("Help on this device"))
        open(rule.onNodeWithText("Privacy"))
        val help = OfflineHelp.topics.single { it.title == "Privacy" }
        assertEquals(help.body, rule.onNodeWithText(help.body).performScrollTo()
            .fetchSemanticsNode().config[SemanticsProperties.Text].single().text)
        open(rule.onNodeWithText("Hide help"))
        open(rule.onNodeWithText("What's new"))
        rule.onNodeWithText(OfflineHelp.whatsNew.first().date).performScrollTo().fetchSemanticsNode()
        open(rule.onNodeWithText("Hide what's new"))
        open(rule.onNodeWithText("Review diagnostic summary"))
        val preview = rule.onNodeWithTag("chunks.options.diagnostic_summary.text", useUnmergedTree = true)
        rule.waitUntil(15_000) { runCatching { preview.fetchSemanticsNode() }.isSuccess }
        val reviewed = preview.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        assertTrue(reviewed.startsWith("Chunks diagnostic summary\nApp: "))
        assertTrue(reviewed.contains("Android API: ${Build.VERSION.SDK_INT}"))
        assertTrue(reviewed.contains("This device: engine not running"))
        assertEquals(existing, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        open(rule.onNodeWithText("Copy summary"))
        rule.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == reviewed }
        assertNull(connectivity.activeNetwork)
        assertNull(LocalEngineHolder.current())
    }
}
