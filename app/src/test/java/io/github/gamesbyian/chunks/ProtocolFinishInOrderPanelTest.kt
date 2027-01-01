package io.github.gamesbyian.chunks

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Finish in Order from protocol Details: the person reviews the detected
 * episode order once, and ONE verified priorities write sets the current
 * episode High (no Low on a two-band client). The policy is saved per exact
 * client identity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProtocolFinishInOrderPanelTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "cd".repeat(20)

    private inner class Episodes : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val writes = mutableListOf<Map<Int, ClientFilePriority>>()
        var files = listOf(
            ClientFile(0, "Show/Show S01E02.mkv", 1_000, 0, ClientFilePriority.NORMAL),
            ClientFile(1, "Show/Show S01E01.mkv", 1_000, 0, ClientFilePriority.NORMAL),
            ClientFile(2, "Show/Show S01E03.mkv", 1_000, 0, ClientFilePriority.NORMAL))
        override suspend fun session() = ClientSessionInfo(kind, "5", "/d", ClientCapability.entries.toSet(),
            setOf(ClientFilePriority.SKIP, ClientFilePriority.NORMAL, ClientFilePriority.HIGH))
        override suspend fun torrents() = listOfNotNull(torrent(hash))
        override suspend fun torrent(hash: String) =
            ClientTorrent(hash, "Show", ClientRunState.DOWNLOADING, 3_000, 0, 0, 0, "/d")
        override suspend fun files(hash: String) = files
        override suspend fun add(request: ClientAddRequest) = Unit
        override suspend fun setStarted(hash: String, started: Boolean) = Unit
        override suspend fun remove(hash: String, deleteData: Boolean) = Unit
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) {
            writes += priorities
            files = files.map { f -> priorities[f.index]?.let { f.copy(priority = it) } ?: f }
        }
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = Unit
        override suspend fun recheck(hash: String) = Unit
    }

    @Test fun aWaitingMagnetRequestIsShownAndCanBeCancelled() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val scope = FinishInOrderScopes.protocol("waiting-" + System.nanoTime())
        val store = FinishInOrderStore(context, scope)
        org.junit.Assert.assertTrue(store.requestClientOrder(hash))
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column { ClientOrderWaiting(hash, scope) } } }
        val cancel = "Don’t set up Finish in Order"
        rule.waitUntil(10_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText(cancel)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText(cancel).performClick()
        rule.waitUntil(10_000) { store.clientOrderRequests().isEmpty() }
    }

    @Test fun categoryChoiceChangesOnlyFutureReviewsForThisAccount() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val scope = "rtorrent-review-" + System.nanoTime()
        val files = Episodes().files.map(ClientFinishInOrderPort::asPlannerFile)
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(
                    androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                    ServerFinishInOrderPanel(hash, scope, files, false, "Fixture", { false }, true,
                        step = { error("No priority changes") }, supportsCategoryAdds = true,
                        onMutationStarted = { error("No remote writes") }, onSettled = {})
                }
            }
        }
        fun tap(text: String) {
            rule.waitUntil(5000) { runCatching { rule.onNodeWithText(text).assertExists(); true }.getOrDefault(false) }
            rule.onNodeWithText(text).performScrollTo().performClick()
        }
        rule.waitUntil(5000) {
            runCatching { rule.onNodeWithText("Finish in Order…").assertIsEnabled(); true }.getOrDefault(false)
        }
        tap("Finish in Order…")
        tap("TV episodes · Use general default")
        tap("Tick for TV episodes")
        val store = FinishInOrderStore(context, scope)
        rule.waitUntil(5000) { store.forReview(FinishOrderCategory.EPISODES, false) }
        assertEquals(null, store.get(hash))
        assertEquals(false, FinishInOrderStore(context, scope + "2").forReview(FinishOrderCategory.EPISODES, false))
    }

    @Test fun pauseAndReorderRetainPinsAndNeverInvokeTheRemoteStep() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val scope = FinishInOrderScopes.protocol("review-" + System.nanoTime())
        val store = FinishInOrderStore(context, scope)
        val files = Episodes().files.map(ClientFinishInOrderPort::asPlannerFile)
        val policy = FinishInOrderPlanner.policyFor(FinishInOrderPlanner.Mode.BALANCED, files, listOf(1, 0, 2))
        val before = FinishInOrderRecord(policy, pinned = setOf(2))
        assertEquals(true, store.saveNew(hash, before))
        var steps = 0
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(
                    androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                    ServerFinishInOrderPanel(hash, scope, files, false, "Fixture", { false }, true,
                        step = { steps++; null }, onMutationStarted = { true }, onSettled = {})
                }
            }
        }
        fun tap(text: String) {
            rule.waitUntil(5000) { runCatching { rule.onNodeWithText(text).assertExists(); true }.getOrDefault(false) }
            rule.onNodeWithText(text).performScrollTo().performClick()
        }
        tap("Pause Finish in Order")
        tap("Edit paused order…")
        rule.onNodeWithContentDescription("Move Show/Show S01E02.mkv earlier").performScrollTo().performClick()
        tap("Save and stay paused")
        rule.waitUntil(5000) { store.get(hash)?.policy?.order?.firstOrNull()?.index == 0 }
        rule.waitForIdle()
        val saved = requireNotNull(store.get(hash))
        assertEquals(setOf(2), saved.pinned)
        assertNotNull(saved.suspendedReason)
        assertEquals(0, steps)
        val renamed = files.map { it.copy(path = "other/" + it.path) }
        assertEquals(null, pausedRemoteOrder(saved, renamed, policy.mode, listOf(1, 0, 2)))
        assertEquals(null, pausedRemoteOrder(before, files, policy.mode, listOf(1, 0, 2)))
        assertEquals(null, pausedRemoteOrder(saved, files, policy.mode, listOf(1, 1, 2)))
    }

    @Test fun reviewedOrderStartsWithOneVerifiedWriteAndNoLowOnATwoBandClient() {
        val client = Episodes()
        val clientId = "qb-" + System.nanoTime()
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(
                    androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                    ProtocolClientOperationsPanel(
                        hash = hash, clientLabel = "Seedbox qB", sourceClientId = clientId, observedStarted = true,
                        current = true, sourceGeneration = "fixture-generation",
                        createOperations = { ClientOperations(client, 3, 1) }, onChanged = {})
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Files").performScrollTo().performClick()
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Finish in Order…").assertIsEnabled(); true }.getOrDefault(false) }
        rule.onNodeWithText("Finish in Order…").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("the current file gets High and the rest stay Normal", substring = true).assertExists()
        rule.onNodeWithText("Start Finish in Order").performScrollTo().performClick()
        rule.waitUntil(5_000) { client.writes.isNotEmpty() }
        rule.waitForIdle()
        assertEquals("one verified write", 1, client.writes.size)
        assertEquals(ClientFilePriority.HIGH, client.files.single { it.index == 1 }.priority) // E01
        assertEquals(true, client.writes.single().values.none { it == ClientFilePriority.LOW })
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertNotNull("saved under the exact client identity",
            FinishInOrderStore(context, FinishInOrderScopes.protocol(clientId)).get(hash))
    }
}
