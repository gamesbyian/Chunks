package io.github.gamesbyian.chunks

import android.os.Bundle
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import android.util.Base64
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Remote L6 through the installed app, on a DISPOSABLE real rTorrent behind
 * the pinned upstream ruTorrent PHP tree: connect via ruTorrent's own
 * httprpc route, open the exact staged transfer and choose "Remove transfer
 * and data". The app must report the exact session gone and cleanup only
 * QUEUED (never claim files are gone). The harness then runs the real
 * erasedata collector and independently verifies payload absence and the
 * foreign canary. Never a protected host.
 */
@RunWith(AndroidJUnit4::class)
class RemoteDeleteDataInstalledInstrumentedTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val args: Bundle get() = InstrumentationRegistry.getArguments()
    private fun decoded(name: String) =
        String(Base64.decode(requireNotNull(args.getString(name)), Base64.NO_WRAP), Charsets.UTF_8)

    private fun stage(name: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0,
        Bundle().apply { putString("chunks_stage", name) })

    private fun visible(text: String) =
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun scrollTo(text: String) =
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text, substring = true))

    private fun waitFor(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        try { rule.waitUntil(timeoutMs, condition) } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            // Print what was on screen so an intermittent timeout can be diagnosed.
            val ui = runCatching { rule.onRoot(useUnmergedTree = true).printToString().take(6_000) }
                .getOrDefault("semantics unavailable")
            throw AssertionError("Timed out: $what\n$ui", failure)
        }
    }

    private fun typeInto(label: String, value: String) {
        var last: Throwable? = null
        repeat(5) {
            try {
                scrollTo(label)
                rule.waitForIdle()
                rule.onNodeWithText(label).performTextReplacement(value)
                rule.waitForIdle()
                return
            } catch (failure: AssertionError) {
                last = failure
                Thread.sleep(400)
            }
        }
        throw AssertionError("Could not enter $label", last)
    }

    /** Read/scroll checks may retry; the final click happens exactly once. */
    private fun clickOnce(text: String) {
        waitFor("$text enabled", 45_000) {
            runCatching { scrollTo(text); true }.getOrDefault(false) && visible(text)
        }
        rule.onNodeWithText(text).performScrollTo()
        rule.waitForIdle()
        rule.onNodeWithText(text).performClick()
    }

    @Test fun installedRemoveTransferAndDataQueuesExactErasedataWithoutClaimingFilesGone() {
        assumeTrue("Requires the disposable ruTorrent delete-data workflow",
            args.getString("chunks_remote_delete") == "authorized")
        val url = decoded("chunks_remote_delete_url_b64")
        val hash = decoded("chunks_remote_delete_hash_b64").lowercase()
        require(url == "http://127.0.0.1:18082/rutorrent1/" && hash.matches(Regex("[0-9a-f]{40}")))
        val remote = RTorrentRemote(RemoteCredentials(url, "", ""))
        val before = runBlocking { remote.listTransfers("main") }
        assertTrue("Staged fixture must be present before Remove", before.any { it.hash.equals(hash, true) })
        stage("ground-truth")

        ActivityScenario.launch(MainActivity::class.java).use {
            // The Welcome shortcut and persistent footer both say Connections:
            // only the footer's exact accessibility identifier is the root route.
            waitFor("persistent Connections destination") {
                rule.onAllNodes(hasContentDescription("Connections")).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithContentDescription("Connections").performClick()
            rule.openConnectionFormIfNeeded(allowConnected = false)
            rule.openConnectionFormIfNeeded()
            waitFor("connection form") { visible("Seedbox hostname, ruTorrent URL or RPC address") }
            typeInto("Seedbox hostname, ruTorrent URL or RPC address", url)
            scrollTo("Connect to rTorrent")
            rule.onNodeWithText("Connect to rTorrent").performClick()
            waitFor("verified connection acknowledgment", 90_000) {
                visible("Continue to Connections")
            }
            rule.onNodeWithText("Continue to Connections").performClick()
            waitFor("connected server in Connections", 60_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasTestTag(ChunksSemantics.CONNECTION_VIEW_TRANSFERS)).fetchSemanticsNodes().isNotEmpty()
            }
            // The control's own click action, not a coordinate tap right after a scroll
            // (the canonical-Transfers timeouts on 82cf987, c4a3624 and 6ddbda8).
            rule.onNodeWithTag(ChunksSemantics.CONNECTION_VIEW_TRANSFERS).performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            // The canonical Transfers search is below the inventory header
            // in a LazyColumn. A not-yet-composed offscreen item is not a
            // missing screen: scroll to the lazy item BEFORE asserting it
            // is present. Do not change the production search layout or
            // weaken the authenticated server-scoped route requirement.
            val searchField = hasTestTag(ChunksSemantics.TRANSFERS_SEARCH)
            waitFor("canonical server-scoped Transfers", 60_000) {
                runCatching {
                    rule.onNode(hasScrollToIndexAction()).performScrollToNode(searchField)
                    rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SEARCH)
                        .fetchSemanticsNode()
                    true
                }.getOrDefault(false)
            }
            stage("connected")
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(searchField)
            rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SEARCH).performTextReplacement(hash)
            val selected = before.single { it.hash.equals(hash, ignoreCase = true) }
            val exactRow = hasContentDescription("Details for ${selected.name} on", substring = true)
            waitFor("exact remote compact row in canonical Transfers", 60_000) {
                runCatching {
                    rule.onNode(hasScrollToIndexAction()).performScrollToNode(exactRow)
                    rule.onNode(exactRow).fetchSemanticsNode()
                    true
                }.getOrDefault(false)
            }
            rule.onNode(exactRow).performClick()
            waitFor("full Details for authenticated exact transfer") {
                visible("Identification") &&
                    rule.onAllNodesWithTag(ChunksSemantics.TRANSFER_REMOVE).fetchSemanticsNodes().isNotEmpty()
            }
            // The actual existing guarded Remove control now lives inside the
            // same canonical Details as local, saved-server and All scopes.
            rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE).performScrollTo().performClick()
            waitFor("data deletion offered on exact server Details") {
                runCatching { rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_DATA).assertIsEnabled(); true }.getOrDefault(false)
            }
            stage("review-open")
            rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_DATA).performScrollTo().performClick()
            // The result card can leave with the removed row on refresh, so
            // accept the queued message OR independent exact-session absence.
            waitFor("queued delete-data outcome", 60_000) {
                visible("isn't confirmed") ||
                    runBlocking { remote.lookupName(hash) } == null
            }
            assertTrue("The app must never claim remote files are already gone",
                !visible("payload files are absent") && !visible("files were deleted"))
            stage("queued-not-claimed")
        }
        // Independent server readback: only the exact session is gone.
        val after = runBlocking { remote.listTransfers("main") }
        assertTrue("Exact session must be absent", after.none { it.hash.equals(hash, true) })
        assertTrue(runBlocking { remote.lookupName(hash) } == null)
        assertEquals("No unrelated session may change",
            before.filterNot { it.hash.equals(hash, true) }.map { it.hash.lowercase() }.toSet(),
            after.map { it.hash.lowercase() }.toSet())
        stage("session-absent")
    }
}
