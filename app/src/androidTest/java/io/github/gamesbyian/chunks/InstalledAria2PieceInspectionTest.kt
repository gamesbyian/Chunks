package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.util.Base64
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledAria2PieceInspectionTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun copiesThePausedNativePieceMapAndPreservesAnUnavailableReading() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksAria2PieceInspection") == "authorized")
        val fixtureValue = Base64.decode(requireNotNull(args.getString("chunksAria2TokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val context = rule.activity.applicationContext
        val device = UiDevice.getInstance(instrumentation)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val inspected = "aria2 Pie\u0300ces.bin"
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun edit(label: String, value: String) = LazyComposeActions.replaceText(rule, hasText(label), value)
        fun await(label: String) = rule.waitUntil(40_000) { rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        fun reviewAndCopy(name: String, facts: String) {
            press("Check pieces for $name")
            val report = "aria2 pieces for $name\n$facts"
            await(report)
            rule.waitUntil(12_000) { device.currentPackageName == context.packageName }
            rule.onNodeWithText("Copy displayed piece report").performScrollTo().performClick()
            rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == report }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            press("Back to inventory")
        }
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        press("Inspect an additional client")
        press("aria2")
        edit("HTTPS RPC address", "http://127.0.0.1:19097/jsonrpc")
        edit("RPC secret token", fixtureValue)
        press("Read inventory")
        await("2 BitTorrent jobs")
        reviewAndCopy(inspected, """
            Total pieces · 9
            Nominal piece size · 16384 bytes
            Reported present · 3 of 9
            Reported present within the first 9 positions · 1, 3, 9
        """.trimIndent())
        reviewAndCopy("not-started.bin", """
            Total pieces · 8
            Nominal piece size · 16384 bytes
            aria2 supplied no piece presence data for this job
        """.trimIndent())
        press("Close inspection")
        rule.waitUntil(12_000) { rule.onAllNodes(hasText("Check pieces for $inspected")).fetchSemanticsNodes().isEmpty() }
    }
}
