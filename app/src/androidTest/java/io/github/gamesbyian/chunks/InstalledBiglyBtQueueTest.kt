package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledBiglyBtQueueTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun reviewsAndMovesOnlyTheExactStoppedJob() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksBiglyBtQueue") == "authorized")
        val password = Base64.decode(requireNotNull(args.getString("chunksBiglyBtTokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val context = rule.activity.applicationContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val profiles = RememberedRemoteProtocolProfiles(context)
        val before = profiles.list().map { it.id }
        val queue = hasText("BiglyBT queue · 3 jobs", substring = true)
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun count(label: String) = rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size
        fun shown(): String {
            rule.waitUntil(40_000) { rule.onAllNodes(queue).fetchSemanticsNodes().size == 1 }
            return rule.onNode(queue).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        }
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        press("Review BiglyBT queue")
        LazyComposeActions.replaceText(rule, hasText("HTTPS RPC address"), "http://127.0.0.1:19096/transmission/rpc")
        LazyComposeActions.replaceText(rule, hasText("WebUI username"), "chunks-fixture")
        LazyComposeActions.replaceText(rule, hasText("WebUI password"), password)
        press("Read BiglyBT queue")
        val initial = shown()
        assertTrue("3 · Witness-2.bin" in initial.lines())
        assertTrue("All jobs are stopped and have metadata." in initial.lines())
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(15_000) {
            if (device.currentPackageName != context.packageName && listOf(
                    "Pixel Launcher isn't responding", "Messages isn't responding"
                ).any { device.findObject(By.text(it)) != null }) {
                device.findObject(By.text("Wait"))?.click()
            }
            device.currentPackageName == context.packageName
        }
        rule.onNodeWithText("Copy displayed queue").performScrollTo().performClick()
        rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == initial }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        press("Review move for position 3")
        press("Move one position earlier")
        assertEquals(1, count("Move this job from position 3 to 2. Other jobs keep their relative order."))
        press("Cancel queue move")
        assertEquals(initial, shown())
        press("Review move for position 3")
        press("Move one position earlier")
        press("Confirm BiglyBT queue move")
        rule.waitUntil(40_000) { count("New BiglyBT queue order confirmed.") == 1 }
        press("Read BiglyBT queue")
        val after = shown()
        assertTrue("1 · Witness-0.bin" in after.lines())
        assertTrue("2 · Witness-2.bin" in after.lines())
        assertTrue("3 · Witness-1.bin" in after.lines())
        press("Close BiglyBT queue")
        assertEquals(before, profiles.list().map { it.id })
    }
}
