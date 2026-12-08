package io.github.gamesbyian.chunks

import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.util.Base64
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledAria2WaitingTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun connectionInspectionShowsPositionsFromTheFullNativeWaitingRoster() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Runs only against the disposable aria2 fixture",
            args.getString("chunksAria2Inspection") == "authorized" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val secret = Base64.decode(requireNotNull(args.getString("chunksAria2TokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val positions = requireNotNull(args.getString("chunksAria2Positions")).split(',').associate { entry ->
            val (hash, position) = entry.split(':')
            require(hash.matches(Regex("[0-9a-f]{40}")))
            hash to position.toInt()
        }
        require(positions.values.sorted() == listOf(2, 3))
        val context = instrumentation.targetContext
        val profiles = RememberedRemoteProtocolProfiles(context)
        val before = profiles.list().map { it.id }
        fun action(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun await(label: String) = rule.waitUntil(45_000) {
            rule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
        }

        rule.onNodeWithTag(ChunksSemantics.FOOTER_CONNECTIONS).performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Inspect an additional client"))
        action("Inspect an additional client")
        action("aria2")
        rule.onNodeWithText("HTTPS RPC address").performScrollTo().performTextInput("http://127.0.0.1:19095/jsonrpc")
        rule.onNodeWithText("RPC secret token").performScrollTo().performTextInput("unapproved-fixture-token")
        rule.onNodeWithText("Read inventory").performClick()
        await("Could not confirm this client. Check the HTTPS address, credentials and supported version.")
        rule.onNodeWithText("2 BitTorrent jobs").assertDoesNotExist()
        rule.onNodeWithText("RPC secret token").performScrollTo().performTextInput(secret)
        rule.onNodeWithText("Read inventory").performClick()
        await("2 BitTorrent jobs")
        rule.onNodeWithText("aria2 1.37.0").assertExists()
        rule.onNodeWithText("1 other download jobs").assertExists()
        rule.onNodeWithText("Native waiting position 1 of 3").assertDoesNotExist()
        rule.onNodeWithText("Positions are from the full waiting list, including other download types.").assertExists()
        positions.forEach { (hash, position) ->
            rule.onNode(hasTestTag(ChunksSemantics.CONNECTION_INSPECTION_ROW) and
                hasAnyDescendant(hasText("Reported BitTorrent info hash $hash")) and
                hasAnyDescendant(hasText("Native waiting position $position of 3")), useUnmergedTree = true).assertExists()
        }
        action("Copy reported hash for queue-fixture-0.bin")
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val expectedHash = positions.entries.single { it.value == 2 }.key
        rule.waitUntil(8_000) {
            clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedHash &&
                clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        }
        val root = requireNotNull(args.getString("chunksAria2FixtureRoot"))
        val first = "$root/queue-fixture-0.bin/Cafe\u0301.txt"
        val skipped = "$root/queue-fixture-0.bin/skip.bin"
        val report = "$first\n0 of 16783 bytes reported · Wanted\n\n$skipped\n0 of 31885 bytes reported · Skipped"
        fun select(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        rule.onNodeWithText("Files for queue-fixture-0.bin").assertDoesNotExist()
        select("Read files for queue-fixture-0.bin")
        await("Files for queue-fixture-0.bin")
        await(report)
        await("Files 1–2 of 2")
        select("Copy displayed file facts")
        rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == report }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        select("Back to inventory")
        rule.onNodeWithText(report).assertDoesNotExist()
        rule.onNodeWithText("Close inspection").performClick()
        rule.onNodeWithText("Reported BitTorrent info hash $expectedHash").assertDoesNotExist()
        assertEquals(before, profiles.list().map { it.id })
    }
}
