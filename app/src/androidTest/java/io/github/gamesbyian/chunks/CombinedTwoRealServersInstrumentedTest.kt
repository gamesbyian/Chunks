package io.github.gamesbyian.chunks

import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import android.os.Bundle
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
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
 * D1/C1 on TWO real disposable rTorrent daemons (never a protected host):
 * the installed app's own Connect form saves both profiles, Combined shows the
 * union with the SAME infohash on both servers as two separately labelled
 * rows (two instances on one host must never look identical), and a fresh
 * activity launch reconnects the remembered server read-only. A mixed Combined
 * batch Start/Stop over the same hash on both servers may change only the
 * signed-in server B (independent XML-RPC readback); saved-only A is untouched.
 * Finally A's daemon is stopped mid-session and Combined must report it truthfully.
 */
@RunWith(AndroidJUnit4::class)
class CombinedTwoRealServersInstrumentedTest {
    // Queue frame continuations on the Compose test scheduler. The legacy eager
    // scheduler can resume Android ripple work on an IO completion thread.
    @get:Rule val rule = createEmptyComposeRule()

    private val args: Bundle get() = InstrumentationRegistry.getArguments()
    private fun decoded(name: String): String =
        String(Base64.decode(requireNotNull(args.getString(name)) { name }, Base64.NO_WRAP), Charsets.UTF_8)

    private fun stage(name: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0,
            Bundle().apply { putString("chunks_stage", name) })
    }

    private fun visible(text: String) =
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    /** The compact selector is canonical; actual client authority remains
     * proved by authenticated Connect and independent XML-RPC job readback. */
    private fun authenticatedCanonicalBrowser(): Boolean = runCatching {
        val row = hasTestTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES)
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(row)
        rule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() &&
            rule.onAllNodes(hasContentDescription("Showing Remote", substring = true))
                .fetchSemanticsNodes().isNotEmpty() && !visible("+ Add torrent")
    }.getOrDefault(false)

    /** Selection is a read-only view operation. Mutations still require their
     * separate exact server/job review and an independent witness. */
    private fun clickScope(matcher: androidx.compose.ui.test.SemanticsMatcher) {
        rule.waitUntil(20_000) {
            runCatching {
                rule.onNode(hasScrollToIndexAction()).performScrollToNode(matcher)
                true
            }.getOrDefault(false)
        }
        rule.onAllNodes(matcher).onFirst().performScrollTo().performClick()
    }

    private fun enterConnectedCanonicalTransfers(expectedUrl: String? = null, expectedUser: String = "") {
        waitFor("authenticated canonical Transfers", 90_000) { authenticatedCanonicalBrowser() }
        if (expectedUrl == null) return
        val expectedId = requireNotNull(io.github.gamesbyian.chunks.model.EnvironmentSnapshots
            .serverIdOfAliasScope(RemoteVerifiedUiIdentity.aliasScopeOf(
                RemoteCredentials(expectedUrl, expectedUser, ""))))
        val preferences = CombinedViewPreferences(InstrumentationRegistry.getInstrumentation().targetContext)
        val only = io.github.gamesbyian.chunks.model.EnvironmentViewScope.Only(setOf(expectedId))
        val port = expectedUrl.substringAfter("127.0.0.1:").substringBefore('/')
        val hiddenTarget = hasContentDescription("Hidden: Remote", substring = true) and
            hasContentDescription(":$port", substring = true)
        if (rule.onAllNodes(hiddenTarget).fetchSemanticsNodes().isNotEmpty()) {
            val previous = preferences.load().scope
            clickScope(hiddenTarget)
            rule.waitUntil(15_000) { preferences.load().scope != previous }
        }
        val otherVisible = hasContentDescription("Showing ", substring = true) and
            !hasContentDescription(":$port", substring = true)
        repeat(10) {
            if (preferences.load().scope != only) {
                val previous = preferences.load().scope
                clickScope(otherVisible)
                rule.waitUntil(15_000) { preferences.load().scope != previous }
            }
        }
        assertEquals("Canonical scope follows the exact authenticated principal", only,
            preferences.load().scope)
    }

    private fun showAllCanonicalTransfers() {
        val preferences = CombinedViewPreferences(InstrumentationRegistry.getInstrumentation().targetContext)
        val all = io.github.gamesbyian.chunks.model.EnvironmentViewScope.All
        if (preferences.load().scope == all) return
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasTestTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES))
        val allChip = hasContentDescription("Show all clients")
        if (rule.onAllNodes(allChip).fetchSemanticsNodes().isNotEmpty()) {
            clickScope(allChip)
        } else {
            // Two/three configured clients have no All chip. Re-include each
            // hidden environment to regain the complete combined scope.
            repeat(10) {
                if (preferences.load().scope != all) {
                    val previous = preferences.load().scope
                    clickScope(hasContentDescription("Hidden:", substring = true))
                    rule.waitUntil(15_000) { preferences.load().scope != previous }
                }
            }
        }
        assertEquals("UI controls must restore complete scope", all, preferences.load().scope)
    }

    private fun scrollTo(text: String) {
        val match = hasText(text, substring = true)
        // Combined and remote Add are lazy lists; local-first Universal Add is
        // an eagerly composed, vertically scrolling form. A LazyColumn-only
        // locator falsely fails before testing any source or session behavior.
        if (rule.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty())
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(match)
        else rule.onNode(match).performScrollTo()
    }

    /**
     * The focused field's bring-into-view keeps moving the lazy list while the
     * IME animates, disposing a row between a successful lookup and the tap.
     * Hide the keyboard and wait (bounded) for the window to report it hidden,
     * the same mechanism ChunksMainActivityAtlasTest uses before scroll-then-tap.
     */
    private fun dismissKeyboard(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
            activity.currentFocus?.clearFocus()
        }
        rule.waitUntil(5_000) {
            var hidden = true
            scenario.onActivity { activity ->
                hidden = androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true
            }
            hidden
        }
        rule.waitForIdle()
    }

    /**
     * Lazy rows can be disposed between a scroll and the next lookup while the
     * IME and insets settle. Re-scroll until the exact node is composed and
     * enabled; the caller then acts on it ONCE (never a retried Connect).
     */
    private fun requireEnabled(text: String, timeoutMs: Long = 20_000) {
        waitFor("enabled \"$text\"", timeoutMs) {
            runCatching {
                scrollTo(text)
                rule.waitForIdle()
                rule.onNodeWithText(text).assertIsEnabled()
                true
            }.getOrDefault(false)
        }
    }

    /** [scrollTo] for a single required step: a miss reports the visible screen. */
    private fun requireScrollTo(text: String) {
        try {
            scrollTo(text)
        } catch (failure: AssertionError) {
            // Disposable loopback fixture only: report the visible screen like waitFor does.
            val ui = runCatching { rule.onRoot(useUnmergedTree = true).printToString().take(6_000) }
                .getOrDefault("semantics unavailable")
            throw AssertionError("Could not scroll to \"$text\"\n$ui", failure)
        }
    }

    private fun waitFor(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        try {
            rule.waitUntil(timeoutMs, condition)
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val ui = runCatching { rule.onRoot(useUnmergedTree = true).printToString().take(6_000) }
                .getOrDefault("semantics unavailable")
            throw AssertionError("Timed out: $what\n$ui", failure)
        }
    }

    /** IME focus can recompose the lazy form mid-input; re-scroll and retry. */
    private fun typeInto(label: String, value: String) {
        var last: Throwable? = null
        repeat(5) {
            try {
                scrollTo(label)
                rule.waitForIdle()
                try {
                    rule.onNodeWithText(label).performTextReplacement(value)
                } catch (failure: IllegalStateException) {
                    // Focus can detach a lazy field after lookup. Only repeat
                    // replacement of the same value, never Connect or a toggle.
                    if (failure.message?.contains("visitAncestors called on an unattached node") != true)
                        throw failure
                    last = failure
                    Thread.sleep(400)
                    return@repeat
                }
                rule.waitForIdle()
                return
            } catch (failure: AssertionError) {
                last = failure
                Thread.sleep(400)
            }
        }
        throw AssertionError("Could not enter $label", last)
    }

    private fun connect(url: String, user: String = "", password: String = "") {
        rule.openConnectionFormIfNeeded()
        typeInto("Connection name (optional)", "Studio")
        // Duplicate display names must never collapse numbered instances/accounts.
        // Server A sits behind basic auth; server B is anonymous, so its
        // fields are explicitly cleared after A's login was typed.
        typeInto("Seedbox hostname, ruTorrent URL or RPC address", url)
        typeInto("Username, if required", user)
        typeInto("Password", password)
        scrollTo("Remember this connection and login on this device")
        // Read/scroll only while polling. Clicking from inside waitUntil
        // previously raced LazyColumn reattachment and reached a detached
        // Compose ModifierNode (run 43567813262). The stable capability tag
        // outlives wording, IME viewport changes and text merging.
        val connectControl = hasTestTag(ChunksSemantics.CONNECTION_CONNECT)
        rule.waitUntil(15_000) {
            if (authenticatedCanonicalBrowser()) true else runCatching {
                rule.onNode(hasScrollToIndexAction()).performScrollToNode(connectControl)
                rule.onNode(connectControl, useUnmergedTree = true)
                    .assertIsDisplayed().assertIsEnabled()
                true
            }.getOrDefault(false)
        }
        if (!authenticatedCanonicalBrowser()) {
            // Exactly one dispatch, outside all polling/retry paths.
            rule.waitForIdle()
            rule.onNode(connectControl, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.OnClick) { action ->
                    assertTrue("The production Connect action must be accepted", action())
                }
        }
        // Verified Connect acknowledges the result and returns to Connections;
        // the legacy server queue is NOT the new landing screen.
        waitFor("verified Connect acknowledgment", 90_000) {
            visible("Connection verified")
        }
        assertTrue("Initial connection name must be acknowledged immediately", visible("Studio is connected"))
        rule.onNodeWithText("Continue to Connections").performClick()
        waitFor("verified Connections management") {
            // Connections is a lazy list that can still be scrolled to the saved
            // profiles from an earlier step (two profiles are saved here); bring
            // the connected card back into composition before reading it.
            runCatching { scrollTo("Connected") }
            visible("Connected") && visible("View transfers")
        }
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_VIEW_TRANSFERS).performSemanticsAction(SemanticsActions.OnClick)
        enterConnectedCanonicalTransfers(url, user)
        scrollTo("2 transfers")
        assertTrue("The exact scoped server must show its two real jobs", visible("2 transfers"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        waitFor("named verified profile persisted") {
            RememberedRemoteProfileRoster(context).list().any {
                it.credentials.endpoint == url && it.credentials.username == user && it.label == "Studio"
            }
        }
    }

    /**
     * Second instrumentation run after the harness force-stops the app
     * process: the remembered verified server reconnects read-only from a
     * truly new process, with no Connect form and no command replay.
     */
    @Test fun afterProcessDeathRememberedServerReconnects() {
        assumeTrue("Requires the two-disposable-server workflow phase 2",
            args.getString("chunks_combined_phase") == "after-process-death")
        val urlB = decoded("chunks_combined_b_b64")
        val observedBefore = runBlocking {
            RTorrentRemote(RemoteCredentials(urlB, "", "")).listTransfers("main")
        }
        assertTrue("Only a verified real B transfer can anchor the restored view", observedBefore.isNotEmpty())
        val before = observedBefore.map { it.hash to it.started }.toSet()
        ActivityScenario.launch(MainActivity::class.java).use {
            enterConnectedCanonicalTransfers(urlB)
            waitFor("reconnect after process death", 90_000) { authenticatedCanonicalBrowser() }
            assertTrue(!visible("Seedbox hostname, ruTorrent URL or RPC address"))
            stage("process-death-reconnected")
        }
        val after = runBlocking { RTorrentRemote(RemoteCredentials(urlB, "", "")).listTransfers("main") }
            .map { it.hash to it.started }.toSet()
        assertEquals("Reconnect must not replay any command", before, after)
        stage("process-death-unchanged")
    }

    @Test fun combinedShowsSameHashOnTwoRealServersWithDistinctOriginsAndReconnects() {
        assumeTrue("Requires the two-disposable-server workflow",
            args.getString("chunks_combined_disposable") == "authorized")
        val urlA = decoded("chunks_combined_a_b64")
        val userA = decoded("chunks_combined_a_user_b64")
        val passA = decoded("chunks_combined_a_pass_b64")
        fun credsFor(url: String) = if (url == urlA) RemoteCredentials(url, userA, passA)
            else RemoteCredentials(url, "", "")
        val urlB = decoded("chunks_combined_b_b64")
        val shared = decoded("chunks_combined_shared_b64")
        val onlyA = decoded("chunks_combined_only_a_b64")
        val onlyB = decoded("chunks_combined_only_b_b64")
        val sharedHash = decoded("chunks_combined_shared_hash_b64").lowercase()
        require(listOf(urlA, urlB).all { it.startsWith("http://127.0.0.1:") } && urlA != urlB)
        val portA = urlA.substringAfter("127.0.0.1:").substringBefore('/')
        val portB = urlB.substringAfter("127.0.0.1:").substringBefore('/')

        // Independent ground truth before any UI step.
        val truthA = runBlocking { RTorrentRemote(credsFor(urlA)).listTransfers("main") }
        val truthB = runBlocking { RTorrentRemote(RemoteCredentials(urlB, "", "")).listTransfers("main") }
        assertEquals(setOf(shared, onlyA), truthA.map { it.name }.toSet())
        assertEquals(setOf(shared, onlyB), truthB.map { it.name }.toSet())
        assertEquals(sharedHash, truthA.single { it.name == shared }.hash.lowercase())
        assertEquals(sharedHash, truthB.single { it.name == shared }.hash.lowercase())
        // Read-only independent witness for the canonical file panel on B.
        // A has the same hash but is saved-only, so its UI must offer NO
        // authenticated file/priority operations under B's session.
        val filesOnB = runBlocking {
            RTorrentRemote(RemoteCredentials(urlB, "", "")).listFiles(sharedHash)
        }
        assertTrue("Disposable authenticated B must report real file rows", filesOnB.isNotEmpty())
        stage("ground-truth")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor("persistent Connections destination") { visible("Connections") }
            rule.onNodeWithContentDescription("Connections").performClick()
            rule.openConnectionFormIfNeeded(allowConnected = false)
            rule.openConnectionFormIfNeeded()
            waitFor("connection form") { visible("Seedbox hostname, ruTorrent URL or RPC address") }
            connect(urlA, userA, passA)
            stage("connected-a")
            // Connections is now a persistent direct destination. The exact
            // connected server's Disconnect remains distinct from Forget.
            waitFor("Connections destination") { visible("Connections") }
            rule.onNodeWithContentDescription("Connections").performClick()
            rule.openConnectionFormIfNeeded(allowConnected = false)
            rule.openConnectedManageIfNeeded()
            waitFor("connected server screen") { visible("Disconnect") }
            rule.openConnectedManageIfNeeded()
        scrollTo("Disconnect")
            rule.onNodeWithText("Disconnect").performClick()
            waitFor("explicit Disconnect remains on manual Connect form") {
                runCatching {
                    scrollTo("Disconnected · saved profile")
                    visible("Disconnected · saved profile") && !visible("Connected")
                }.getOrDefault(false)
            }
            rule.waitForIdle()
            assertTrue(
                "A saved verified login must not silently reconnect after explicit Disconnect",
                visible("Disconnected · saved profile") && !visible("Connected")
            )
            stage("disconnected-a")
            // Explicit Disconnect is a navigation decision, not a request to
            // restore the old session on configuration change. Recreate the
            // actual installed Activity, retaining the saved verified login.
            scenario.recreate()
            waitFor("manual Connect remains after Disconnect + Activity recreation") {
                runCatching {
                    scrollTo("Disconnected · saved profile")
                    visible("Disconnected · saved profile") && !visible("Connected")
                }.getOrDefault(false)
            }
            stage("explicit-disconnect-restored")
            scrollTo("+ Add connection")
            rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).performClick()
            connect(urlB)
            val profiles = RememberedRemoteProfileRoster(InstrumentationRegistry.getInstrumentation().targetContext).list()
            assertEquals(2, profiles.size)
            assertEquals(2, profiles.map { it.id }.toSet().size)
            assertEquals(setOf("Studio"), profiles.map { it.label }.toSet())
            stage("connected-b")

            showAllCanonicalTransfers()
            waitFor("canonical Combined-derived Transfers browser") {
                // The catalog's actual heading is now "Transfers"; the old
                // "All clients" screen name belonged to the legacy fork.
                // Require its unique search control and absence of the old
                // switch before verifying the four-row real-account union.
                visible("Search names or hashes") && !visible("All clients…")
            }
            stage("combined-open")
            // The other saved server is restored read-only without a tap.
            // Two real sources, two rows each: the union must keep the
            // same-hash transfer once PER SERVER, never collapse it by hash.
            // The compact count is an earlier LazyColumn item. Clicking the
            // bottom-of-list saved-server load action can leave the viewport
            // scrolled past it, so a raw semantics lookup can falsely report
            // absence even when both same-hash rows are already composed.
            // Scroll to the actual count item; still require a real four-row
            // result before proceeding with all per-server identity checks.
            waitFor("union of both real servers", 60_000) {
                runCatching {
                    scrollTo("4 transfers")
                    visible("4 transfers")
                }.getOrDefault(false)
            }
            stage("combined-union")
            scrollTo("Client status")
            rule.onNodeWithText("Client status", substring = true).performClick()
            waitFor("both server sources reported with their own port") {
                rule.onAllNodesWithText(":$portA", substring = true).fetchSemanticsNodes().any() &&
                    rule.onAllNodesWithText(":$portB", substring = true).fetchSemanticsNodes().any() &&
                    rule.onAllNodesWithText("· 2 transfers", substring = true)
                        .fetchSemanticsNodes().size >= 2
            }
            for (name in listOf(onlyA, onlyB, shared)) {
                scrollTo(name)
                assertTrue("Combined row missing: $name", visible(name))
            }
            stage("combined-rows")

            // The same infohash exists on both servers. Details must follow
            // the selected environment, never borrow the other server's
            // observation, reported Place, or command authority. Use the real
            // Compose row and read-only detail screen, not a synthetic panel.
            fun inspectExactDetails(port: String, expected: io.github.gamesbyian.chunks.rpc.RemoteTransfer) {
                // The compact row itself opens full exact-account Details.
                // There is no expandable card or intermediate All-details CTA.
                val row = hasContentDescription("Details for $shared on", substring = true) and
                    hasContentDescription(":$port", substring = true)
                rule.onNode(hasScrollToIndexAction()).performScrollToNode(row)
                rule.onNode(row).performClick()
                waitFor("exact-client Details for $port") {
                    rule.onAllNodesWithTag(ChunksSemantics.DETAILS_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                        visible("Edit identification")
                }
                assertTrue("Details lost the selected transfer name on $port", visible(shared))
                rule.onNodeWithText("Show technical details").performScrollTo().performClick()
                // The header names the client briefly (identity-first Details); the exact
                // instance — here, which port — is proven in technical details.
                waitFor("exact client identity for $port in technical details") { visible(":$port") }
                assertTrue("Details borrowed another transfer hash on $port",
                    visible("Exact infohash: $sharedHash"))
                assertTrue("Details borrowed another server's reported Place on $port",
                    visible("Save folder reported by engine: ${expected.directory}"))
                if (port == portB) {
                    // The remote file/policy panel has migrated into the SAME
                    // canonical Details; opening it may only READ, not mutate.
                    rule.onNodeWithText("Files & priorities…").performScrollTo().performClick()
                    waitFor("exact authenticated B file inventory inside full Details", 45_000) {
                        visible("${filesOnB.size} client-reported files")
                    }
                    // The same exact filename also appears in the Details
                    // heading and the tentative media summary. Select the
                    // numbered file row, not an arbitrary matching title.
                    rule.onNodeWithText("1. ${filesOnB.first().path} ·", substring = true)
                        .performScrollTo().assertExists()
                } else {
                    assertTrue("Saved-only A cannot borrow B's mutation/file authority",
                        !visible("Files & priorities…"))
                }
                rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).performClick()
                // The catalog restores its previous scrolled viewport: the
                // offscreen summary ("4 transfers") is not a valid visible-node
                // gate after returning from a row near the bottom. Verify
                // the actual lazy catalog and direct-Details rows are present;
                // exact server/hash/Place authority is asserted above and
                // by the subsequent same-hash second-server inspection.
                waitFor("Combined catalog restored after Details for $port") {
                    rule.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty() &&
                        rule.onAllNodes(
                            hasContentDescription("Details for", substring = true)
                        ).fetchSemanticsNodes().isNotEmpty()
                }
            }
            inspectExactDetails(portA, truthA.single { it.hash.equals(sharedHash, true) })
            inspectExactDetails(portB, truthB.single { it.hash.equals(sharedHash, true) })
            stage("combined-exact-details")

            // Per-target command scope: select the SAME infohash on saved-only
            // server A and signed-in server B, then Start. Only B may change;
            // independent XML-RPC is the postcondition, not the UI text.
            fun selectRow(port: String) {
                val box = hasContentDescription("Select $shared on", substring = true) and
                    hasContentDescription(":$port", substring = true)
                rule.onNode(hasScrollToIndexAction()).performScrollToNode(box)
                rule.onNode(box).performClick()
            }
            fun startedOn(url: String) = runBlocking {
                RTorrentRemote(credsFor(url)).listTransfers("main")
            }.single { it.hash.equals(sharedHash, true) }.started
            fun runBatch(action: String, confirm: String) {
                scrollTo(action)
                rule.onNodeWithText(action).performClick()
                scrollTo(confirm)
                rule.onNodeWithText(confirm).performClick()
                waitFor("batch outcome", 60_000) { visible("Batch result available") }
            }
            fun ensureSelecting() {
                val already = runCatching { scrollTo("Done selecting") }.isSuccess
                if (!already) {
                    scrollTo("Select…")
                    rule.onNodeWithText("Select…").performClick()
                }
            }
            scrollTo("Search names or hashes")
            rule.onNode(hasTestTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS))
                .performScrollTo().performClick()
            ensureSelecting()
            selectRow(portA)
            selectRow(portB)
            runBatch("Start…", "Start selected")
            waitFor("server B started by Combined", 30_000) { startedOn(urlB) }
            assertTrue("Saved-only server A must not be mutated by Combined", !startedOn(urlA))
            stage("combined-start-scoped")
            ensureSelecting()
            selectRow(portB)
            runBatch("Stop…", "Stop selected")
            waitFor("server B stopped by Combined", 30_000) { !startedOn(urlB) }
            assertTrue(!startedOn(urlA))
            stage("combined-stop-scoped")

            // A and B are both saved; B is authenticated here. The shared
            // footer opens source-first local Add by default, from which A's
            // saved credentials must NOT become an Add permission while B is
            // live. Use the actual local-source field before selecting A.
            rule.onNodeWithText("+ Add").performClick()
            waitFor("source-first Universal Add") { visible("Add a transfer") }
            val preservedDraft = "magnet:?xt=urn:btih:$sharedHash"
            typeInto("Magnet or torrent link", preservedDraft)
            // Both saved profiles deliberately have the same custom name.
            // The direct Add chip must be distinct, and selecting saved A only
            // begins authentication: it cannot borrow B's current Add authority.
            // Invoke the chip's own click action (as #1776 did for the status toggle): an
            // injected touch can miss it while Add relayouts after the source edit
            // (intermittent on run 43815510926; the outcome assertions are unchanged).
            rule.onNodeWithContentDescription("Connect to Studio (2) before adding")
                .performScrollTo()
            rule.waitForIdle()
            rule.onNodeWithContentDescription("Connect to Studio (2) before adding")
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            // This must show an ACTUAL login, not B's already authenticated
            // server UI with A's address painted into editable fields.
            waitFor("explicit A authentication rather than stale B", 30_000) {
                // ConnectionScreen uses LazyColumn. Its login fields are
                // below the saved-profile list, so require actual scrolling
                // to the input rather than simultaneous viewport visibility.
                runCatching {
                    scrollTo("Seedbox hostname, ruTorrent URL or RPC address")
                    rule.onNodeWithText("Seedbox hostname, ruTorrent URL or RPC address")
                        .assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
            requireEnabled("Connect to rTorrent")
            assertTrue("Choosing a saved Add target must not add to A",
                runBlocking { RTorrentRemote(credsFor(urlA)).listTransfers("main") }
                    .map { it.hash to it.started }.toSet() ==
                    truthA.map { it.hash to it.started }.toSet())
            stage("saved-add-target-login")

            // Reauthenticate the original exact A account through the app.
            // Successful Connect must restore this same source-first draft,
            // and must never silently Add or inherit B's principal.
            typeInto("Seedbox hostname, ruTorrent URL or RPC address", urlA)
            typeInto("Username, if required", userA)
            typeInto("Password", passA)
            dismissKeyboard(scenario)
            requireEnabled("Connect to rTorrent")
            rule.onNodeWithText("Connect to rTorrent").performClick()
            waitFor("source-first draft resumes after exact authenticated A", 90_000) {
                // One shared source field for every client: the remote form is the rTorrent body.
                visible("Add a transfer") && visible("Magnet or torrent link") &&
                    rule.onAllNodes(hasTestTag(ChunksSemantics.ADD_BODY_RTORRENT)).fetchSemanticsNodes().isNotEmpty()
            }
            scrollTo("Magnet or torrent link")
            assertTrue("Saved-profile auth must preserve exact source text", visible(preservedDraft))
            assertEquals("A may only be inspected, never implicitly mutated",
                truthA.map { it.hash to it.started }.toSet(),
                runBlocking { RTorrentRemote(credsFor(urlA)).listTransfers("main") }
                    .map { it.hash to it.started }.toSet())
            assertEquals("B cannot be the implicit Add recipient",
                truthB.map { it.hash to it.started }.toSet(),
                runBlocking { RTorrentRemote(credsFor(urlB)).listTransfers("main") }
                    .map { it.hash to it.started }.toSet())
            stage("saved-add-target-restored")

            // Restore B as the remembered current profile so the existing
            // process-death/relaunch and source-isolation tests are unchanged.
            typeInto("Magnet or torrent link", "")
            // The stable footer id, not text; navigation is non-mutating, so a tap
            // swallowed while the keyboard is dismissing (seen on 494c543) is repeated.
            waitFor("Connections opened from the footer") {
                runCatching { rule.onNodeWithTag(ChunksSemantics.FOOTER_CONNECTIONS).performClick() }
                rule.onAllNodes(hasTestTag(ChunksSemantics.ADD_BODY_RTORRENT)).fetchSemanticsNodes().isEmpty()
            }
            rule.openConnectionFormIfNeeded(allowConnected = false)
            rule.openConnectedManageIfNeeded()
            waitFor("A authenticated Connections management") { visible("Disconnect") }
            rule.openConnectedManageIfNeeded()
        scrollTo("Disconnect")
            rule.onNodeWithText("Disconnect").performClick()
            // Disconnect returns to the unified roster (as at stage disconnected-a); the
            // saved login is not silently reused, and connect() opens a new form.
            waitFor("A disconnected back on the Connections roster") {
                runCatching {
                    scrollTo("Disconnected · saved profile")
                    visible("Disconnected · saved profile")
                }.getOrDefault(false)
            }
            connect(urlB)
            stage("connected-b-restored-after-saved-add")
        }

        // Fresh activity in the same app process: the remembered verified
        // login reconnects read-only once the Connection screen is entered,
        // without retyping any address or credential. Not process-death proof.
        // Explicitly save a canonical Transfers scope that is NOT "only server B".
        val viewPreferences = CombinedViewPreferences(
            InstrumentationRegistry.getInstrumentation().targetContext)
        assertTrue(viewPreferences.save(viewPreferences.load().copy(
            scope = io.github.gamesbyian.chunks.model.EnvironmentViewScope.All)))
        ActivityScenario.launch(MainActivity::class.java).use {
            // UX "restore connections": an automatic reconnect is not a scope choice and
            // must not overwrite the person's saved environment selection. Check once the
            // reconnect has reached canonical Transfers, before this test itself narrows it.
            // The compact client row can be below the viewport; locate its stable tag.
            waitFor("automatic reconnect reaches canonical Transfers", 90_000) {
                authenticatedCanonicalBrowser()
            }
            // Let the current composition settle before reading persisted scope.
            rule.waitForIdle()
            assertEquals(io.github.gamesbyian.chunks.model.EnvironmentViewScope.All,
                viewPreferences.load().scope)
            // Run 41789912090: with a remembered verified server, launch opens
            // that server's queue directly. Accept either entry route, but the
            // queue must appear with no address or credential retyped.
            enterConnectedCanonicalTransfers(urlB)
            waitFor("automatic read-only reconnect of remembered server", 90_000) {
                authenticatedCanonicalBrowser()
            }
            assertTrue("Relaunch must not require the Connect form",
                !visible("Seedbox hostname, ruTorrent URL or RPC address"))
            stage("relaunch-reconnected")
        }
        // Read-only test: both inventories are exactly as before.
        val afterA = runBlocking { RTorrentRemote(credsFor(urlA)).listTransfers("main") }
        val afterB = runBlocking { RTorrentRemote(RemoteCredentials(urlB, "", "")).listTransfers("main") }
        assertEquals(truthA.map { it.hash to it.started }.toSet(), afterA.map { it.hash to it.started }.toSet())
        assertEquals(truthB.map { it.hash to it.started }.toSet(), afterB.map { it.hash to it.started }.toSet())
        stage("unchanged")

        // C2 through a real adapter: server A's daemon goes away mid-session
        // (its gateway still answers). Combined must report A's refresh
        // failure, keep its last rows marked out of date, keep B live, and
        // never claim A is current.
        ActivityScenario.launch(MainActivity::class.java).use {
            enterConnectedCanonicalTransfers(urlB)
            waitFor("reconnect for C2", 90_000) { authenticatedCanonicalBrowser() }
            showAllCanonicalTransfers()
            waitFor("canonical Combined browser for C2") {
                visible("Search names or hashes") && !visible("All clients…")
            }
            // Automatic read-only restore of the other saved server.
            waitFor("union before fault", 60_000) {
                // Opening the read-only secondary server loader scrolls the
                // lazy catalog. Require the truthful four-row summary after
                // bringing its item back into composition.
                runCatching {
                    scrollTo("4 transfers")
                    visible("4 transfers")
                }.getOrDefault(false)
            }
            fun fault(action: String) {
                val c = java.net.URL("http://127.0.0.1:18083/$action").openConnection()
                    as java.net.HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 40_000
                assertEquals("Harness fault switch $action failed", 200, c.responseCode)
                c.disconnect()
            }
            fun line(port: String, text: String) = rule.onAllNodes(
                hasText(":$port", substring = true) and hasText(text, substring = true))
                .fetchSemanticsNodes().isNotEmpty()
            fun refreshOthers() {
                scrollTo("Refresh other saved remote clients")
                rule.onNodeWithText("Refresh other saved remote clients").performClick()
                // Expanded, the toggle reads "Hide client status".
                scrollTo("lient status")
                if (!visible("Hide client status"))
                    rule.onNodeWithText("Client status", substring = true).performClick()
            }
            // Timeout: A's daemon is frozen (gateway accepts, no reply).
            fault("freeze-a")
            stage("server-a-frozen")
            refreshOthers()
            waitFor("A unresponsive reported failed with last list", 120_000) {
                line(portA, "Refresh failed (did not answer in time") && line(portA, "showing last list")
            }
            assertTrue("Unresponsive server A must not be Live", !line(portA, ": Live"))
            stage("c2-timeout-truthful")
            // Recovery: the same saved profile reads live again after an
            // explicit refresh, never from the previous failed read.
            fault("thaw-a")
            waitFor("refresh enabled after timeout", 60_000) {
                rule.onAllNodesWithText("Refresh other saved remote clients").fetchSemanticsNodes().isNotEmpty()
            }
            refreshOthers()
            waitFor("A live again after explicit refresh", 90_000) {
                line(portA, ": Live") && line(portA, "· 2 transfers") && !line(portA, "Refresh failed")
            }
            stage("c2-recovered")
            // Auth rejection: A's gateway password changes under the saved
            // login. Combined must name the sign-in failure, not "network".
            fault("rotate-auth-a")
            refreshOthers()
            waitFor("A sign-in rejection named with last list", 90_000) {
                line(portA, "sign-in rejected") && line(portA, "showing last list")
            }
            assertTrue("Rejected server A must not be Live", !line(portA, ": Live"))
            stage("c2-auth-rejected-truthful")
            fault("restore-auth-a")
            fault("offline-a")
            stage("server-a-offline")
            refreshOthers()
            waitFor("A reported failed with last list retained", 90_000) {
                line(portA, "Refresh failed") && line(portA, "showing last list")
            }
            assertTrue("Offline server A must not be shown as Live", !line(portA, ": Live"))
            assertTrue("Signed-in server B stays live", line(portB, "· 2 transfers") && !line(portB, "Refresh failed"))
            // The compact stale-source summary follows the search/filter
            // controls in the lazy Combined list. The exclusion count can
            // include Local as well as server A, so match the truthful status
            // without presuming a fixed source count in this A/B fixture.
            // Independently verified A/B status rows remain authoritative.
            // The owner's client-terminology design counts *included* clients and flags
            // stale/offline ones as "some clients incomplete" (no "N excluded" wording).
            scrollTo("some clients incomplete")
            assertTrue("Combined must flag out-of-date clients as incomplete",
                visible("some clients incomplete"))
            stage("c2-offline-truthful")
        }
    }
}
