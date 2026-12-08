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
class InstalledAria2QueueTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun reviewsTheFullWaitingListAndMovesOnlyTheSelectedPausedTorrent() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksAria2Queue") == "authorized")
        val credential = Base64.decode(requireNotNull(args.getString("chunksAria2TokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val app = rule.activity.applicationContext
        val device = UiDevice.getInstance(instrumentation)
        val profiles = RememberedRemoteProtocolProfiles(app)
        val before = profiles.list().map { it.id }
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun count(label: String) = rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size
        fun report(): String {
            val shown = hasText("aria2 waiting queue · 4 jobs", substring = true)
            rule.waitUntil(35_000) { rule.onAllNodes(shown).fetchSemanticsNodes().size == 1 }
            return rule.onNode(shown).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        }
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        press("Review aria2 queue")
        LazyComposeActions.replaceText(rule, hasText("HTTPS RPC address"), "http://127.0.0.1:19097/jsonrpc")
        LazyComposeActions.replaceText(rule, hasText("RPC secret token"), credential)
        press("Read aria2 queue")
        val initial = report()
        assertTrue("1 · Other download" in initial.lines() && "4 · queue-fixture-2.bin" in initial.lines())
        assertEquals(0, count("Review move for position 1"))
        rule.waitUntil(15_000) {
            if (device.currentPackageName != app.packageName && listOf(
                    "Pixel Launcher isn't responding", "Messages isn't responding"
                ).any { device.findObject(By.text(it)) != null }) {
                device.findObject(By.text("Wait"))?.click()
            }
            device.currentPackageName == app.packageName
        }
        rule.onNodeWithText("Copy displayed aria2 queue").performScrollTo().performClick()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == initial }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        press("Review move for position 4")
        press("Move one position earlier")
        assertEquals(1, count("Move this torrent from position 4 to 3. All other waiting jobs keep their relative order."))
        press("Cancel queue move")
        assertEquals(initial, report())
        press("Review move for position 4")
        press("Move one position earlier")
        press("Confirm aria2 queue move")
        rule.waitUntil(35_000) { count("New aria2 queue order confirmed.") == 1 }
        press("Refresh aria2 queue")
        val after = report()
        assertTrue("1 · Other download" in after.lines())
        assertTrue("3 · queue-fixture-2.bin" in after.lines() && "4 · queue-fixture-1.bin" in after.lines())
        press("Close aria2 queue")
        assertEquals(before, profiles.list().map { it.id })
    }
}
