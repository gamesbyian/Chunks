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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledBiglyBtPieceInspectionTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun checksAndCopiesTheExactActivePiecesAndExplainsStoppedUnavailability() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksBiglyBtPieceInspection") == "authorized")
        val password = Base64.decode(requireNotNull(args.getString("chunksBiglyBtTokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val context = rule.activity.applicationContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val profiles = RememberedRemoteProtocolProfiles(context)
        val before = profiles.list().map { it.id }
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun await(label: String) = rule.waitUntil(40_000) { rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        fun copy() {
            rule.waitUntil(12_000) { device.currentPackageName == context.packageName }
            rule.onNodeWithText("Copy displayed piece report").performScrollTo().performClick()
        }
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        press("Inspect an additional client")
        LazyComposeActions.replaceText(rule, hasText("HTTPS RPC address"), "http://127.0.0.1:19096/transmission/rpc")
        LazyComposeActions.replaceText(rule, hasText("WebUI username"), "chunks-fixture")
        LazyComposeActions.replaceText(rule, hasText("WebUI password"), password)
        press("Read inventory")
        await("3 BitTorrent jobs")
        press("Check pieces for Witness-1.bin")
        val active = """
            BiglyBT pieces for Witness-1.bin
            Total pieces · 2
            Nominal piece size · 16384 bytes
            Reported present · 1 of 2
            Reported present within the first 2 positions · 1
        """.trimIndent()
        await(active)
        copy()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == active }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        press("Back to inventory")
        press("Check pieces for Witness-2.bin")
        val stopped = """
            BiglyBT pieces for Witness-2.bin
            Total pieces · 2
            Nominal piece size · 16384 bytes
            XMWebUI supplied no piece presence data for this job
        """.trimIndent()
        await(stopped)
        copy()
        rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == stopped }
        press("Close inspection")
        rule.waitUntil(12_000) { rule.onAllNodes(hasText("Copy displayed piece report")).fetchSemanticsNodes().isEmpty() }
        assertEquals(before, profiles.list().map { it.id })
    }
}
