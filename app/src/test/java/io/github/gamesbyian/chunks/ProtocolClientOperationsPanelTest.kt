package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import io.github.gamesbyian.chunks.rpc.Aria2Admission
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.Aria2WaitingQueue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertTextContains
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2400dp")
class ProtocolClientOperationsPanelTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)
    private val testReceipts = ProtocolOperationReceiptOwner()

    @Test fun reviewedStartSettlesAcrossARefreshThatHoldsTheDisplayInventory() {
        val victim = "bb".repeat(20)
        val live = mutableStateOf(true)
        val refreshPending = mutableStateOf(false)
        val targetSent = CompletableDeferred<Unit>()
        val completeTargetReply = CompletableDeferred<Unit>()
        val states = linkedMapOf(victim to "downloading", hash to "stoppedDL")
        val writes = java.util.concurrent.CopyOnWriteArrayList<String>()
        val wire = object : QBittorrentReadOnlyRpc.Wire {
            override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
                currentCoroutineContext()[RemoteWriteOwnerFence]?.ensureCurrent()
                fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                return when (val path = request.url.path.substringAfter("/api/v2/")) {
                    "auth/login" -> QBittorrentReadOnlyRpc.Response(204, "",
                        mapOf("Set-Cookie" to listOf("QBT_SID_8080=queue-fixture")))
                    "app/version" -> ok("v5.3.1")
                    "app/webapiVersion" -> ok("2.11.2")
                    "app/defaultSavePath" -> ok("/fixture")
                    "app/preferences" -> ok("""{"queueing_enabled":true,"max_active_downloads":1,"max_active_uploads":1,"max_active_torrents":1,"dont_count_slow_torrents":false}""")
                    "torrents/info" -> ok(synchronized(states) {
                        states.entries.mapIndexed { index, (id, state) ->
                            """{"hash":"$id","infohash_v1":"$id","infohash_v2":"","priority":${index + 1},"added_on":1711111111,"state":"$state","save_path":"/fixture","download_path":"","completed":0,"total_size":16384,"force_start":false,"name":"job-${index + 1}"}"""
                        }.joinToString(",", "[", "]")
                    })
                    "torrents/stop" -> {
                        assertEquals("hashes=$victim", requireNotNull(request.body).decodeToString())
                        writes += path
                        synchronized(states) { states[victim] = "stoppedDL" }
                        QBittorrentReadOnlyRpc.Response(204, "")
                    }
                    "torrents/start" -> {
                        assertEquals("hashes=$hash", requireNotNull(request.body).decodeToString())
                        writes += path
                        synchronized(states) { states[hash] = "downloading" }
                        targetSent.complete(Unit)
                        completeTargetReply.await()
                        QBittorrentReadOnlyRpc.Response(204, "")
                    }
                    else -> QBittorrentReadOnlyRpc.Response(404, "")
                }
            }
        }
        val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "fixture", "fixture"), wire)
        val operations = ClientOperations(client, 2, 1)
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ProtocolClientOperationsPanel(hash = hash, clientLabel = "Box", sourceClientId = "queue-refresh",
                    observedStarted = false, current = live.value, sourceGeneration = "exact",
                    createOperations = { operations }, onChanged = {}, receiptOwner = testReceipts,
                    reviewedQueueReadPending = { refreshPending.value })
            }
        } }
        fun waitFor(text: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        fun click(text: String) {
            waitFor(text)
            rule.onNodeWithText(text).performClick()
        }
        click("Start")
        click("Select all for Stop")
        click("Review Make room and start")
        click("Apply stops and start")
        try {
            rule.waitUntil(10_000) { targetSent.isCompleted }
            rule.runOnIdle {
                refreshPending.value = true
                live.value = false
            }
            waitFor("The transfer list is out of date")
        } finally {
            completeTargetReply.complete(Unit)
        }
        waitFor("Download admitted on qBittorrent after 1 confirmed stops")
        assertEquals(listOf("torrents/stop", "torrents/start"), writes)
    }

    @Test fun exactDraftChangesSurvivePagingAndPathSearchAndResetTogether() {
        val files = (1..42).map { ClientFile(it * 2, "Folder$it/movie.bin", 5, 0, ClientFilePriority.NORMAL) }
        val original = files.associate { it.index to it.priority }
        val draft = mutableStateOf(original)
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ProtocolPriorityRows(files, draft.value, ClientFilePriority.entries.toSet(),
                    false, false, false, false, true) { draft.value = it }
            }
        } }
        fun click(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()
        click("Next 40")
        rule.onNodeWithContentDescription("Folder42/movie.bin, priority normal", substring = true).performScrollTo().performClick()
        rule.onNodeWithText("Filter files by path").performScrollTo().performTextReplacement("folder2/")
        rule.onNodeWithContentDescription("Folder2/movie.bin, priority normal", substring = true).performScrollTo().performClick()
        assertEquals(original + mapOf(84 to ClientFilePriority.HIGH, 4 to ClientFilePriority.HIGH), draft.value)
        click("Show all draft changes")
        rule.onNodeWithContentDescription("Folder42/movie.bin, priority high", substring = true).assertExists()
        rule.onNodeWithContentDescription("Folder2/movie.bin, priority high", substring = true).assertExists()
        assertEquals(2, rule.onAllNodesWithText("Normal → High").fetchSemanticsNodes().size)
        click("Discard draft changes")
        assertEquals(original, draft.value)
        rule.onNodeWithContentDescription("Folder2/movie.bin, priority normal", substring = true).assertExists()
        rule.onNodeWithContentDescription("Folder42/movie.bin", substring = true).assertDoesNotExist()
    }

    @Test fun biglyCannotDraftANewSkipWhenBytesArePresentOrUnknown() {
        val files = listOf(5L, null, 0L).mapIndexed { index, bytes ->
            ClientFile(index, "part$index", 5, bytes, ClientFilePriority.HIGH)
        }
        val draft = mutableStateOf(files.associate { it.index to it.priority })
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ProtocolPriorityRows(files, draft.value, ClientFilePriority.entries.toSet(),
                    true, false, false, false, true) { draft.value = it }
            }
        } }
        for (index in 0..2) rule.onNodeWithContentDescription("#$index · part$index, priority high", substring = true).performScrollTo().performClick()
        assertEquals(listOf(ClientFilePriority.LOW, ClientFilePriority.LOW, ClientFilePriority.SKIP),
            files.map { draft.value[it.index] })
    }

    private inner class Fake(override val kind: TorrentClientKind = TorrentClientKind.QBITTORRENT) : TorrentClient {
        var state = ClientRunState.STOPPED
        var present = true
        var writes = 0
        var lose = false
        var afterStartWrite: suspend () -> Unit = {}
        var afterRemoveWrite: suspend () -> Unit = {}
        var dir = "/d"
        var movedData: Boolean? = null
        var lastRemoveDeleteData: Boolean? = null
        var sessions = 0
        var fileReads = 0
        override suspend fun session(): ClientSessionInfo {
            sessions++
            return ClientSessionInfo(kind, "5", "/d", ClientCapability.entries.toSet())
        }
        override suspend fun torrents() = listOfNotNull(torrent(hash))
        override suspend fun torrent(hash: String) =
            if (present && hash == this@ProtocolClientOperationsPanelTest.hash)
                ClientTorrent(hash, "n", state, 1, 0, 0, 0, dir) else null
        override suspend fun files(hash: String): List<ClientFile> {
            fileReads++
            return listOf(ClientFile(0, "a", 1, 0, ClientFilePriority.NORMAL))
        }
        private fun write(apply: () -> Unit) {
            writes++
            if (lose) throw ClientWriteUncertainException("lost")
            apply()
        }
        override suspend fun add(request: ClientAddRequest) = write {}
        override suspend fun setStarted(hash: String, started: Boolean) {
            write { state = if (started) ClientRunState.DOWNLOADING else ClientRunState.STOPPED }
            afterStartWrite()
        }
        override suspend fun remove(hash: String, deleteData: Boolean) {
            lastRemoveDeleteData = deleteData
            write { present = false }
            afterRemoveWrite()
        }
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = write {}
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) =
            write { dir = directory; movedData = moveData }
        override suspend fun recheck(hash: String) = write {}
        override suspend fun transferSource(hash: String) =
            io.github.gamesbyian.chunks.rpc.ClientMagnets.build(hash, "n", emptyList())
        var directions = false
        override val reportsPeerDirections get() = directions
        override suspend fun peerDirections(hash: String) =
            io.github.gamesbyian.chunks.model.RemotePeerDirections(1, 1, 0, 0, 0)
        var trackers = false
        override val reportsTrackerStatus get() = trackers
        override suspend fun trackerStatus(hash: String) = io.github.gamesbyian.chunks.model.TrackerFacts(2, 0, 0, 2)
        var definition: ByteArray? = null
        var metainfoReads = 0
        override val reportsMetainfo get() = definition != null
        override suspend fun metainfo(hash: String): ByteArray? { metainfoReads++; return definition }
    }

    private inner class Target : TorrentClient {
        override val kind = TorrentClientKind.DELUGE
        var adds = 0
        var afterAdd: suspend () -> Unit = {}
        var present = false
        var defaultDirectory: String? = "/d"
        var capabilities = ClientCapability.entries.toSet()
        val sessionReads = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun session(): ClientSessionInfo =
            ClientSessionInfo(kind, "2", defaultDirectory, capabilities).also { sessionReads.incrementAndGet() }
        override suspend fun torrents() = listOfNotNull(torrent(hash))
        override suspend fun torrent(hash: String) = if (present) ClientTorrent(hash, "n",
            ClientRunState.STOPPED, 1, 0, 0, 0, "/d") else null
        override suspend fun files(hash: String) = emptyList<ClientFile>()
        override suspend fun add(request: ClientAddRequest) {
            adds++
            present = true
            afterAdd()
        }
        override suspend fun setStarted(hash: String, started: Boolean) = Unit
        override suspend fun remove(hash: String, deleteData: Boolean) = Unit
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = Unit
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = Unit
        override suspend fun recheck(hash: String) = Unit
    }

    @Test fun interruptedLimitEditNeedsAnAuthenticatedReadAfterRestartAndNeverReplays() = kotlinx.coroutines.runBlocking {
        for (present in listOf(true, false)) {
            val journal = object : ProtocolOperationReceiptOwner.Journal {
                var stored = emptyList<ProtocolOperationReceiptOwner.Persisted>()
                override fun load() = stored
                override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>): Boolean {
                    stored = entries
                    return true
                }
            }
            val key = ProtocolOperationReceiptOwner.Key("profile", hash)
            val first = ProtocolOperationReceiptOwner().apply { attach(journal) }
            val ticket = requireNotNull(first.begin(key, "generation", ProtocolOperationKind.TRANSFER_LIMIT))
            check(first.possibleWrite(ticket))
            val restored = ProtocolOperationReceiptOwner().apply { attach(journal) }
            val receipt = requireNotNull(restored.receipt(key))
            assertEquals(ProtocolOperationKind.TRANSFER_LIMIT, receipt.ticket.kind)
            assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, receipt.phase)
            check(restored.blocksWrite(key))
            val row = org.json.JSONObject().put("gid", "1".repeat(16)).put("status", "paused")
            if (present) row.put("infoHash", hash).put("dir", "/d").put("totalLength", "42")
                .put("bittorrent", org.json.JSONObject().put("info", org.json.JSONObject().put("name", "fixture")))
                .put("completedLength", "0").put("uploadLength", "0").put("downloadSpeed", "0").put("uploadSpeed", "0")
            val fixture = io.github.gamesbyian.chunks.rpc.Aria2ReadOnlyRpcTest.Fixture(
                row, org.json.JSONObject().put("gid", "2".repeat(16)).put("status", "paused"))
            val rpc = Aria2Rpc("https://example.invalid/jsonrpc", "fixture-test-secret", fixture.wire)
            val read = rpc.inspectForLifecycle()
            suspend fun reconcile() = checkRetainedProtocolReceipt(restored, receipt,
                if (present) read.operations(hash) else null, aria = read.takeUnless { present }) { true }
            val original = fixture.session
            fixture.session = "b".repeat(40)
            assertEquals(ProtocolReceiptCheck.READ_FAILED, reconcile())
            check(restored.blocksWrite(key))
            fixture.session = original
            assertEquals(ProtocolReceiptCheck.RELEASED, reconcile())
            check(journal.stored.isEmpty() && !restored.blocksWrite(key) && fixture.writes.isEmpty())
        }
    }

    @Test fun transferLimitReviewExpiresOnReplacementAndWritesOnceThroughTheReceipt() {
        val gid = "1".repeat(16)
        val row = Aria2Rpc.Torrent(gid, hash, "fixture", "/d", Aria2Rpc.State.PAUSED, false, 42, 0, 0, 0, 0)
        val status = org.json.JSONObject().put("gid", gid).put("infoHash", hash).put("status", "paused")
            .put("bittorrent", org.json.JSONObject().put("info", org.json.JSONObject().put("name", row.name)))
            .put("dir", "/d").put("totalLength", "42").put("completedLength", "0")
            .put("uploadLength", "0").put("downloadSpeed", "0").put("uploadSpeed", "0")
        val fixture = io.github.gamesbyian.chunks.rpc.Aria2ReadOnlyRpcTest.Fixture(
            status, org.json.JSONObject().put("gid", "2".repeat(16)).put("status", "paused"), expectedStatusFields = setOf("gid", "infoHash"))
        fixture.jobOptions = org.json.JSONObject().put("max-download-limit", "0").put("max-upload-limit", "512")
            .put("bt-max-peers", "55")
        fixture.options = org.json.JSONObject().put("max-overall-download-limit", "1000").put("max-overall-upload-limit", "0")
        val rpc = Aria2Rpc("https://example.invalid/jsonrpc", "fixture-test-secret", fixture.wire)
        fun operations() = rpc.RegistrationRead(fixture.session,
            Aria2Rpc.Snapshot("1.37.0", listOf(row), 0, 1)).operations(hash)
        var selected by mutableStateOf(operations())
        var refreshed = 0
        rule.setContent {
            val owner = selected
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProtocolClientOperationsPanel(hash, "aria2", "profile", false, true, "generation",
                        createOperations = { owner }, onChanged = { refreshed++ }, receiptOwner = testReceipts)
                }
            }
        }
        fun click(text: String) {
            rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(text).performScrollTo().performClick()
        }
        fun review() {
            click("Review transfer limits")
            click("Peer limit · 55 peers")
            rule.onNodeWithText("Review transfer limit").assertIsNotEnabled()
            val input = rule.onNode(androidx.compose.ui.test.hasSetTextAction())
            input.performTextReplacement("10001")
            rule.onNodeWithText("Review transfer limit").assertIsNotEnabled()
            input.performTextReplacement("42")
            click("Review transfer limit")
            rule.onNodeWithText("Peer limit · 55 peers → 42 peers").assertExists()
            assertEquals(0, fixture.writes.size)
        }
        review()
        click("Close transfer limits")
        review()
        rule.runOnIdle { selected = operations() }
        rule.onNodeWithText("Apply transfer limit").assertDoesNotExist()
        review()
        click("Apply transfer limit")
        rule.waitUntil(5_000) { refreshed == 1 }
        rule.onNodeWithText("Transfer limit · Peer limit · 42 peers: confirmed on aria2.").assertExists()
        assertEquals(listOf("bt-max-peers" to "42"), fixture.writes)
        assertEquals(emptyList<ProtocolOperationReceiptOwner.Receipt>(), testReceipts.checkable("profile"))
    }

    @Test fun ariaPausesRequireFinalReviewAndDoNotSurviveAnIdenticalReplacement() {
        val rpc = Aria2Rpc("https://example.invalid/jsonrpc", "fixture")
        val active = Aria2Rpc.Torrent("1".repeat(16), "a".repeat(40), "first", "/d",
            Aria2Rpc.State.ACTIVE, false, 4096, 0, 0, 0, 0)
        val second = active.copy(gid = "2".repeat(16), infoHash = "b".repeat(40), name = "second")
        val target = active.copy(gid = "3".repeat(16), infoHash = hash, name = "target", state = Aria2Rpc.State.PAUSED)
        val waiting = Aria2WaitingQueue.Row(target.gid, target, target.state, "/d", 4096, 0, 0)
        fun review(): Aria2Admission {
            val owner = rpc.RegistrationRead("c".repeat(40),
                Aria2Rpc.Snapshot("1.37.0", listOf(active, second, target.copy(waitingPosition = 1)), 0, 1))
            return Aria2Admission(owner, target.gid, setOf(active, second), Aria2WaitingQueue(2, 0, listOf(waiting)), 2)
        }
        var plan by mutableStateOf(review())
        val submissions = mutableListOf<List<Aria2Rpc.Torrent>>()
        var cancelled = 0
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Aria2AdmissionReview(plan, "test account", cancel = { cancelled++ }) { submissions.add(it) }
                }
            }
        }
        fun click(text: String) {
            rule.onNodeWithText(text).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        }
        val firstLabel = "Pause · first · ${active.infoHash}"
        val secondLabel = "Pause · second · ${second.infoHash}"
        rule.onNodeWithText("Start · test account · $hash").assertExists()
        click(secondLabel)
        click(firstLabel)
        click("Review pauses and start")
        rule.onNodeWithText("Active slots after Start · 1 of 2").assertExists()
        click("Edit choices")
        click(firstLabel)
        click("Review pauses and start")
        rule.onNodeWithText("Active slots after Start · 2 of 2").assertExists()
        rule.onNodeWithText(firstLabel).assertDoesNotExist()
        click("Keep paused")
        rule.runOnIdle {
            assertEquals(1, cancelled)
            assertEquals(0, submissions.size)
            plan = review()
        }
        rule.onNodeWithText("Confirm pauses and start").assertDoesNotExist()
        rule.onNodeWithText("Queue when a slot opens").assertExists()
        click(firstLabel)
        click("Exclude · first · ${active.infoHash}")
        rule.onNodeWithText(firstLabel).assertDoesNotExist()
        click("Select eligible matches for Pause")
        rule.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextReplacement("FIRST")
        rule.onNodeWithText(secondLabel).assertExists()
        click("Review pauses and start")
        click("Confirm pauses and start")
        rule.runOnIdle { assertEquals(listOf(listOf(second)), submissions) }
    }

    @Test fun newAriaRegistrationDropsOldFileAndRemovalReviewsEvenWithIdenticalHashAndAccount() {
        val first = Fake(TorrentClientKind.ARIA2)
        val second = Fake(TorrentClientKind.ARIA2)
        var active by mutableStateOf(first)
        rule.setContent {
            val selected = active
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "aria2", sourceClientId = "same-account",
                    observedStarted = false, current = true,
                    createOperations = { ClientOperations(selected, 3, 1) }, onChanged = {},
                    sourceGeneration = "same-credentials", receiptOwner = testReceipts
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Files").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Hide files").fetchSemanticsNodes().size == 1 }
        rule.onNodeWithText("aria2 selection requires at least two files. Selection is read only here.").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM).assertExists()
        rule.runOnIdle { active = second }
        rule.waitForIdle()
        rule.onNodeWithText("Files").assertExists()
        rule.onNodeWithText("Hide files").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM).assertDoesNotExist()
        assertEquals(0, first.writes + second.writes)
    }

    @Test fun cancelledCopyRetainsTheDestinationReceiptAcrossDetailsNavigation() {
        val receipts = ProtocolOperationReceiptOwner()
        val source = Fake()
        val target = Target().apply { afterAdd = { kotlinx.coroutines.awaitCancellation() } }
        val destination = ProtocolMoveTarget("copy-target", "Destination") { ClientOperations(target, 3, 1) }
        var shown by mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                if (shown) ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Source", sourceClientId = "copy-source",
                    observedStarted = false, current = true,
                    createOperations = { ClientOperations(source, 3, 1) }, onChanged = {},
                    moveTargets = listOf(destination), sourceGeneration = "g1", receiptOwner = receipts
                )
                }
            }
        }
        rule.waitForIdle()
        val copyTag = ChunksSemantics.PROTOCOL_MOVE + ".copy-target"
        val targetKey = ProtocolOperationReceiptOwner.Key("copy-target", hash)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(copyTag).performClick()
        rule.waitUntil(5_000) { target.adds == 1 }
        rule.runOnIdle {
            assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE, receipts.receipt(targetKey)?.phase)
            shown = false
        }
        rule.waitForIdle()
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, receipts.receipt(targetKey)?.phase)
        rule.runOnIdle { shown = true }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(copyTag).assertIsNotEnabled()
        rule.onNodeWithText("Check job on Destination").performScrollTo().performClick()
        rule.waitUntil(5_000) { receipts.receipt(targetKey)?.phase == ProtocolOperationReceiptOwner.Phase.RECONCILED_PRESENT }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).assertDoesNotExist()
        assertEquals(1, target.adds)
        assertEquals(true, source.present)
    }

    @Test fun v2OnlyMoveSourceCannotAcquireAnUnsupportedDestinationLease() {
        val source = Fake()
        val target = Target()
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = "ab".repeat(32), clientLabel = "This device", sourceClientId = "local",
                    observedStarted = false, current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { ClientOperations(source, 3, 1) }, onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("destination", "Destination") { ClientOperations(target, 3, 1) }),
                    moveOnly = true
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".destination").assertIsNotEnabled()
        assertEquals(0, target.adds)
    }

    @Test fun moveCopiesJobThenRetiresSourceOnlyAfterSecondTap() {
        val fake = Fake()
        val target = Target()
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Seedbox qB", sourceClientId = "source-qb", observedStarted = false,
                    current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { ClientOperations(fake, 3, 1) }, onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("t", "Box Deluge") { ClientOperations(target, 3, 1) })
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".t").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE) and isEnabled()).fetchSemanticsNodes().size == 1
        }
        rule.onNodeWithText("Job copied to Box Deluge (confirmed). Its files download there separately.").assertExists()
        assertEquals(1, target.adds)
        assertEquals("source untouched until the second tap", true, fake.present)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).performClick()
        rule.waitUntil(5_000) { !fake.present }
        assertEquals(1, target.adds)
    }

    @Test fun failedCopyClearanceWithholdsRetirementUntilDurableDestinationRead() {
        val source = Fake()
        val target = Target()
        var allowClear = false
        testReceipts.attach(object : ProtocolOperationReceiptOwner.Journal {
            override fun load() = emptyList<ProtocolOperationReceiptOwner.Persisted>()
            override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>) =
                !target.present || entries.isNotEmpty() || allowClear
        })
        val operations = ClientOperations(source, 3, 1)
        val targets = listOf(ProtocolMoveTarget("t", "Destination") { ClientOperations(target, 3, 1) })
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Source", sourceClientId = "source", observedStarted = false,
                    current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { operations }, onChanged = {}, moveTargets = targets
                )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".t").performClick()
        // The button is off while the copy finishes its records and while a check runs; a tap then would be lost.
        fun waitForCheck() = rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Check job on Destination") and isEnabled()).fetchSemanticsNodes().size == 1
        }
        waitForCheck()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).assertDoesNotExist()
        rule.onNodeWithText("Check job on Destination").performScrollTo().performClick()
        waitForCheck()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).assertDoesNotExist()
        rule.runOnIdle { allowClear = true }
        rule.onNodeWithText("Check job on Destination").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).fetchSemanticsNodes().size == 1
        }
        assertEquals(1, target.adds)
        assertEquals(true, source.present)
    }

    @Test fun replacedTargetConnectionWithdrawsTheFinishMoveAction() {
        val source = Fake()
        val target = Target()
        val sourceOperations = { ClientOperations(source, 3, 1) }
        var targetRevision by mutableStateOf(1)
        var targetListed by mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Source", sourceClientId = "source",
                    observedStarted = false, current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = sourceOperations, onChanged = {},
                    moveConnections = mapOf("t" to targetRevision),
                    moveTargets = listOfNotNull(ProtocolMoveTarget("t", "Target", connectionWitness = targetRevision) {
                        ClientOperations(target, 3, 1)
                    }.takeIf { targetListed })
                )
            }
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".t").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).fetchSemanticsNodes().size == 1
        }
        val retire = rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE)
        rule.runOnIdle { targetListed = false }
        retire.assertExists()
        rule.runOnIdle { targetRevision = 2 }
        retire.assertDoesNotExist()
        rule.runOnIdle { targetRevision = 1 }
        retire.assertDoesNotExist()
        assertEquals(0, source.writes)
        assertEquals(true, source.present)
        assertEquals(1, target.adds)
    }

    @Test fun aConfirmedCopyCarriesTheChunksNameButNeverOverwritesTheTargets() {
        val aliases = TransferAliasStore(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val sourceScope = ProtocolAliasScope.of("source-qb")
        val targetScope = ProtocolAliasScope.of("t")
        assertEquals(true, aliases.save(sourceScope, hash, "Named On Source"))
        aliases.save(targetScope, hash, null)
        val fake = Fake()
        val target = Target()
        val activity = mutableStateOf<StripItem?>(null)
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Seedbox qB", sourceClientId = "source-qb", observedStarted = false,
                    current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { ClientOperations(fake, 3, 1) }, onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("t", "Box Deluge", targetScope) { ClientOperations(target, 3, 1) }),
                    sourceAliasScope = sourceScope,
                    operationActivity = { activity.value = it }
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".t").performClick()
        rule.waitUntil(5_000) { aliases.get(targetScope, hash) != null }
        rule.waitUntil(5_000) { activity.value?.justNow == true }
        rule.runOnIdle { assertEquals(true, activity.value?.text.orEmpty().contains("Job copied to Box Deluge")) }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_OPERATION_STATUS).assertDoesNotExist()
        assertEquals("Named On Source", aliases.get(targetScope, hash))
        assertEquals("the source keeps its name", "Named On Source", aliases.get(sourceScope, hash))
        // A name already on the target is the person's own: a later carry never replaces it.
        assertEquals(true, aliases.save(targetScope, hash, "Target's Own"))
        assertEquals(TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET,
            aliases.carryVerifiedMoveAlias(sourceScope, targetScope, hash))
        assertEquals("Target's Own", aliases.get(targetScope, hash))
    }

    @Test fun rtorrentSourceUsesSameMoveReceiptWithoutDuplicateLifecycleControls() {
        val source = Fake()
        val destination = Target()
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "rTorrent", sourceClientId = "rtorrent-account",
                    observedStarted = false, current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { ClientOperations(source, 3, 1) }, onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("other-deluge", "Deluge") {
                        ClientOperations(destination, 3, 1)
                    }), moveOnly = true
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".other-deluge").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE) and isEnabled()).fetchSemanticsNodes().size == 1
        }
        assertEquals("Only an explicit second tap retires the source job", true, source.present)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).performClick()
        rule.waitUntil(5_000) { !source.present }
        assertEquals(1, destination.adds)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).assertDoesNotExist()
    }

    @Test fun moveOnlyRetirementSurvivesNavigationAndChecksAnAbsentSourceWithoutReplay() {
        val owner = ProtocolOperationReceiptOwner()
        val source = Fake().apply { afterRemoveWrite = { kotlinx.coroutines.awaitCancellation() } }
        val destination = Target()
        val sourceOperations = { ClientOperations(source, 3, 1) }
        val targets = listOf(ProtocolMoveTarget("target", "Deluge") { ClientOperations(destination, 3, 1) })
        var shown by mutableStateOf(true)
        var generation by mutableStateOf("rt-1")
        var current by mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                if (shown) ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "rTorrent", sourceClientId = "rtorrent-account",
                    sourceGeneration = generation, observedStarted = false, current = current,
                    canReconcile = true, createOperations = sourceOperations, onChanged = {},
                    moveTargets = targets, moveOnly = true, receiptOwner = owner
                )
            }
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".target").performClick()
        val finish = rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE)
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE) and isEnabled()).fetchSemanticsNodes().size == 1
        }
        finish.performClick()
        rule.waitUntil(5_000) { source.writes == 1 }
        val key = ProtocolOperationReceiptOwner.Key("rtorrent-account", hash)
        rule.runOnIdle {
            assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE, owner.receipt(key)?.phase)
            shown = false
        }
        rule.waitForIdle()
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
        rule.runOnIdle {
            generation = "rt-2"
            current = false
            shown = true
        }
        finish.assertDoesNotExist()
        rule.onNodeWithText("Check this transfer without changing it").performClick()
        rule.waitUntil(5_000) { owner.receipt(key)?.phase == ProtocolOperationReceiptOwner.Phase.RECONCILED_ABSENT }
        assertEquals(1, source.writes)
        assertEquals(1, destination.adds)
    }

    private fun render(fake: Fake, current: Boolean = true, reportedDirectory: String? = fake.dir, name: String? = null) {
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Seedbox qB", sourceClientId = "source-qb", observedStarted = false,
                    current = current, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { ClientOperations(fake, 3, 1) },
                    onChanged = {}, observedDownloadDirectory = reportedDirectory, transferName = name
                )
            }
        }
        rule.waitForIdle()
    }

    @Test fun startIsConfirmedOnlyAfterExactReadback() {
        val fake = Fake()
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).performClick()
        rule.waitUntil(5_000) { fake.state == ClientRunState.DOWNLOADING }
        rule.waitForIdle()
        rule.onNodeWithText("Start: confirmed on Seedbox qB.").assertExists()
        assertEquals(1, fake.writes)
    }

    @Test fun lostReplyIsUnknownAndLocksFurtherCommands() {
        val fake = Fake().apply { lose = true }
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Commands are paused until a read-only check.").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
        assertEquals(1, fake.writes)
    }

    @Test fun cancelledDispatchedCommandSurvivesNavigationAndSameProfileReconnect() {
        val owner = ProtocolOperationReceiptOwner()
        val transportHeld = CompletableDeferred<Unit>()
        val releaseTransport = CompletableDeferred<Unit>()
        val fake = Fake().apply {
            afterStartWrite = {
                withContext(NonCancellable) {
                    transportHeld.complete(Unit)
                    releaseTransport.await()
                }
                currentCoroutineContext().ensureActive()
            }
        }
        val factory = { ClientOperations(fake, 3, 1) }
        var show by mutableStateOf(true)
        var generation by mutableStateOf("g1")
        var profile by mutableStateOf("profile-a")
        rule.setContent {
            ChunksTheme {
                if (show) ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Seedbox qB", sourceClientId = profile,
                    observedStarted = false, current = true,
                    createOperations = factory, onChanged = {},
                    sourceGeneration = generation, receiptOwner = owner
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).performClick()
        val key = ProtocolOperationReceiptOwner.Key("profile-a", hash)
        try {
            rule.waitUntil(5_000) { transportHeld.isCompleted }
            rule.runOnIdle {
                assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE, owner.receipt(key)?.phase)
                show = false
            }
            rule.onNodeWithTag(ChunksSemantics.PROTOCOL_OPERATIONS).assertDoesNotExist()
            rule.runOnIdle { generation = "g2"; show = true }
            rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
            rule.onNodeWithText("Check this transfer without changing it").assertDoesNotExist()
            assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE, owner.receipt(key)?.phase)
        } finally {
            releaseTransport.complete(Unit)
        }
        rule.waitUntil(5_000) { owner.receipt(key)?.phase == ProtocolOperationReceiptOwner.Phase.UNKNOWN }
        rule.onNodeWithText("Commands are paused until a read-only check.").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
        rule.runOnIdle { profile = "profile-b" }
        rule.waitForIdle()
        rule.onNodeWithText("Commands are paused until a read-only check.").assertDoesNotExist()
        rule.runOnIdle { profile = "profile-a" }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
        rule.onNodeWithText("Check this transfer without changing it").performClick()
        rule.waitUntil(5_000) { owner.receipt(key)?.phase == ProtocolOperationReceiptOwner.Phase.RECONCILED_PRESENT }
        rule.onNodeWithText("Commands are paused until a read-only check.").assertDoesNotExist()
        assertEquals("Read-only reconciliation and navigation never repeat the write", 1, fake.writes)
    }

    @Test fun outOfDateControlsOfferOnlyAReadOnlyListRefreshInPlace() {
        // #2109: a failed post-command refresh disabled Details controls with
        // an instruction to refresh but no way to do so from Details.
        val fake = Fake()
        var refreshes = 0
        var current by mutableStateOf(false)
        var refreshing by mutableStateOf(false)
        var failed by mutableStateOf(false)
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Seedbox qB", sourceClientId = "profile-a",
                    observedStarted = false, current = current,
                    createOperations = { ClientOperations(fake, 3, 1) }, onChanged = {},
                    sourceGeneration = "g1", receiptOwner = ProtocolOperationReceiptOwner(),
                    onRefreshList = { refreshes++ }, listRefreshing = refreshing,
                    listRefreshFailed = failed
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REFRESH_LIST).assertIsEnabled().performClick()
        assertEquals(1, refreshes)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REFRESH_LIST_STATUS).assertDoesNotExist()
        rule.runOnIdle { refreshing = true }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REFRESH_LIST).assertIsNotEnabled()
        rule.onNodeWithText("Refreshing transfer list…").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REFRESH_LIST_STATUS)
            .assertTextContains("Reading the transfer list", substring = true)
        // A failed read says so in place, and the refresh can be tried again.
        rule.runOnIdle { refreshing = false; failed = true }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REFRESH_LIST_STATUS)
            .assertTextContains("Could not read the transfer list", substring = true)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REFRESH_LIST).assertIsEnabled()
        rule.runOnIdle { failed = false; current = true }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REFRESH_LIST).assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsEnabled()
        assertEquals("a list refresh is never a command", 0, fake.writes)
    }

    @Test fun policyLeaseTemporarilyDisablesManualCommandsWithoutOfferingReconciliation() {
        val owner = ProtocolOperationReceiptOwner()
        val fake = Fake()
        val lease = requireNotNull(owner.reservePolicy("profile-a", hash, ProtocolOperationKind.SMART_SEEDING))
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Seedbox qB", sourceClientId = "profile-a",
                    observedStarted = false, current = true,
                    createOperations = { ClientOperations(fake, 3, 1) }, onChanged = {},
                    sourceGeneration = "g1", receiptOwner = owner
                )
            }
        }
        rule.onNodeWithText("Smart Seeding is checking this transfer.").assertExists()
        rule.onNodeWithText("Check this transfer without changing it").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
        rule.runOnIdle { lease.close() }
        rule.onNodeWithText("Smart Seeding is checking this transfer.").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsEnabled().performClick()
        rule.waitUntil(5_000) { fake.writes == 1 }
    }

    /** Invariant control `protocol-controls-enabled-when-busy`: no second command while one is in flight. */
    @Test fun everyControlIsDisabledWhileACommandIsInFlight() {
        val gate = CompletableDeferred<Unit>()
        val fake = Fake().apply { afterStartWrite = { gate.await() } }
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsEnabled().performClick()
        rule.waitUntil(5_000) { fake.writes == 1 }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).assertIsNotEnabled()
        rule.runOnIdle { gate.complete(Unit) }
        rule.waitForIdle()
        assertEquals("exactly one write", 1, fake.writes)
    }

    @Test fun removeKeepsFilesUnlessExplicitlyChosen() {
        val fake = Fake()
        render(fake, reportedDirectory = null)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick()
        rule.onNodeWithText("Also delete its downloaded files on the remote client").assertDoesNotExist()
        rule.onNodeWithText("Remove, keep files").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM).performClick()
        rule.waitUntil(5_000) { !fake.present }
        rule.waitForIdle()
        rule.onNodeWithText("Remove: confirmed on Seedbox qB.").assertExists()
    }

    /** Invariant control `protocol-remove-data-default-on`: deleting files is never pre-selected. */
    @Test fun deletingFilesIsNotPreselectedEvenWhenTheFolderIsKnown() {
        val fake = Fake()
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick()
        rule.onNodeWithText("Also delete its downloaded files on the remote client").assertExists()
        rule.onNodeWithText("Remove, keep files").assertExists()
        rule.onAllNodesWithText("Remove and delete files").assertCountEquals(0)
        rule.onNodeWithText("Folder on Seedbox qB: /d").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM).performClick()
        rule.waitUntil(5_000) { !fake.present }
        assertEquals("the plain confirmation sent a keep-files removal", false, fake.lastRemoveDeleteData)
    }

    /** Invariant control `protocol-remove-review-keeps-earlier-delete-choice`. */
    @Test fun reopeningTheRemoveReviewNeverCarriesAnEarlierDeleteFilesChoice() {
        val fake = Fake()
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick()
        rule.onNodeWithText("Also delete its downloaded files on the remote client").performClick()
        rule.onNodeWithText("Remove and delete files").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick() // Cancel remove
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick() // review again
        rule.onNodeWithText("Remove, keep files").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM).performClick()
        rule.waitUntil(5_000) { !fake.present }
        assertEquals(false, fake.lastRemoveDeleteData)
    }

    @Test fun dataRemovalReportsRegistrationSeparatelyFromUnverifiedPayload() {
        val fake = Fake()
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick()
        rule.onNodeWithText("Also delete its downloaded files on the remote client").performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM).performClick()
        rule.waitUntil(5_000) { !fake.present }
        rule.waitForIdle()
        rule.onNodeWithText("Transfer removed from Seedbox qB. Downloaded-file deletion was requested but could not be independently verified. Check the files on the remote client.").assertExists()
        rule.onNodeWithText("Remove and delete files: confirmed on Seedbox qB.").assertDoesNotExist()
        assertEquals(1, fake.writes)
    }

    @Test fun movingTheSameJobAfterReviewRefusesPayloadDeletionWithoutSendingAWrite() {
        val fake = Fake()
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE).performClick()
        rule.onNodeWithText("Also delete its downloaded files on the remote client").performClick()
        rule.onNodeWithText("Folder on Seedbox qB: /d").assertExists()
        rule.runOnIdle { fake.dir = "/other" }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("no longer in the reviewed folder", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, fake.writes)
        assertEquals(true, fake.present)
    }

    @Test fun peerDirectionCheckIsOfferedWhereTheClientReportsIt() {
        val fake = Fake().apply { directions = true }
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_PEER_DIRECTIONS).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Seedbox qB accepted a connection from the internet", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals("a read-only check writes nothing", 0, fake.writes)
    }

    @Test fun peerDirectionCheckIsNotOfferedWhereTheClientCannotReportIt() {
        render(Fake())
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_PEER_DIRECTIONS).assertDoesNotExist()
    }

    @Test fun trackerCheckIsOfferedWhereTheClientReportsIt() {
        val fake = Fake().apply { trackers = true }
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Tested: every tracker failed its latest announce", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals("a read-only check writes nothing", 0, fake.writes)
    }

    @Test fun trackerCheckIsNotOfferedWhereTheClientCannotReportIt() {
        render(Fake())
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS).assertDoesNotExist()
    }

    @Test fun metainfoReviewIsOfferedWhereTheClientExportsItAndAnotherTransfersDefinitionIsNeverShown() {
        // The fake's transfer is "ab"x20; this definition is a different transfer, so it must be refused, not shown.
        val torrent = "d8:announce45:https://tracker.example.org/SECRET99/announce4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1eee"
            .toByteArray(Charsets.ISO_8859_1)
        val fake = Fake().apply { definition = torrent }
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_METAINFO_REVIEW).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("did not match this transfer's info hash", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, fake.metainfoReads)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_METAINFO_SHARE).assertDoesNotExist()
        assertEquals(0, rule.onAllNodesWithText("tracker.example.org", substring = true).fetchSemanticsNodes().size)
        assertEquals("a read-only review writes nothing", 0, fake.writes)
    }

    @Test fun aStaleListCannotStartAMetainfoRead() {
        val fake = Fake().apply { definition = ByteArray(1) }
        render(fake, current = false)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_METAINFO_REVIEW).assertIsNotEnabled()
        assertEquals(0, fake.metainfoReads)
    }

    @Test fun aReadOnlyDefinitionShowsVerifiedHostNamesAndNoSharingActions() {
        val bytes = ("d8:announce45:https://tracker.example.org/SECRET99/announce" +
            "4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1eee")
            .toByteArray()
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(bytes).infoHashV1
        val reads = java.util.concurrent.atomic.AtomicInteger()
        rule.setContent {
            MetainfoReviewSection(
                exact, read = { reads.incrementAndGet(); bytes }, enabled = true,
                reviewTag = ChunksSemantics.DETAILS_RTORRENT_METAINFO_REVIEW, shareTag = null,
                explainFailure = null)
        }
        assertEquals(0, reads.get())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RTORRENT_METAINFO_REVIEW)
            .assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("tracker.example.org", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, reads.get())
        rule.onNodeWithText("Name in the definition: Film").assertExists()
        rule.onNodeWithText("SECRET99", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Share copy without trackers").assertDoesNotExist()
        rule.onNodeWithText("Share with trackers…").assertDoesNotExist()
    }

    /** TRANSFER-SHARING: a client with no definition export still shares the exact identity, never a tracker. */
    @Test fun aClientWithoutADefinitionExportSharesATrackerlessMagnetAndReadsNothing() {
        val fake = Fake()
        render(fake, name = "Film & Co")
        val clipboard = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSystemService(android.content.ClipboardManager::class.java)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_METAINFO_SHARE + ".copy_magnet").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals("magnet:?xt=urn:btih:$hash&dn=Film%20%26%20Co", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        rule.onNodeWithText("For a private transfer, a magnet link without its tracker usually finds no peers", substring = true).assertExists()
        rule.onNodeWithText("Copied a magnet link without trackers. Nothing was added, started or changed.").assertExists()
        assertEquals("sharing an identity reads and writes nothing", 0, fake.writes + fake.metainfoReads)
    }

    @Test fun aStaleListCannotShareAMagnet() {
        render(Fake(), current = false, name = "Film")
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_METAINFO_SHARE + ".magnet").assertIsNotEnabled()
    }

    @Test fun metainfoReviewIsNotOfferedWhereTheClientCannotExportIt() {
        render(Fake())
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_METAINFO_REVIEW).assertDoesNotExist()
    }

    @Test fun staleListOffersNoCommands() {
        val fake = Fake()
        render(fake, current = false)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertIsNotEnabled()
        assertEquals(0, fake.writes)
    }

    @Test fun changeFolderShowsTheCurrentFolderDefaultsToNoFileMoveAndVerifiesByReadback() {
        // qBittorrent itself can only change the folder by moving the files.
        val fake = Fake(TorrentClientKind.TRANSMISSION)
        render(fake)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("Current folder on Seedbox qB: /d", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
        // The same folder, or a relative one, can't be confirmed: nothing is sent.
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_FOLDER).performTextReplacement("/d/")
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_FOLDER).performTextReplacement("relative/x")
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_FOLDER).performTextReplacement("/srv/new")
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM).performClick()
        rule.waitUntil(5_000) { fake.dir == "/srv/new" }
        rule.waitForIdle()
        assertEquals("files are only moved on explicit request", false, fake.movedData)
        assertEquals(1, fake.writes)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_OPERATION_STATUS).assertTextContains("confirmed", substring = true)
    }

    @Test fun moveOnlyPanelCostsNoServerCallUntilCopyOrMoveIsTapped() {
        // Regression: an eager per-view (and per-recomposition) session read on
        // rTorrent Details starved the next remote Add in the installed journey.
        val source = Fake()
        val created = java.util.concurrent.atomic.AtomicInteger()
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "rTorrent", sourceClientId = "rt", observedStarted = false,
                    current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { created.incrementAndGet(); ClientOperations(source, 3, 1) },
                    onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("local", "This device") { ClientOperations(Fake(), 3, 1) }),
                    moveOnly = true)
            }
        }
        rule.waitForIdle()
        assertEquals("opening Details reads nothing from the server", 0, source.sessions)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.waitForIdle()
        rule.waitUntil(5_000) { source.sessions >= 1 }
        rule.waitForIdle()
        assertEquals("one read after the tap, not one per recomposition", 1, source.sessions)
        assertEquals("one adapter for the exact client, not one per recomposition", 1, created.get())
    }

    @Test fun smartRoutingMoveSuggestionIsShownFirstAndNeverActsByItself() {
        val source = Fake(); val destination = Target()
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "rTorrent", sourceClientId = "rt", observedStarted = false,
                    current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = { ClientOperations(source, 3, 1) }, onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("other", "Other") { ClientOperations(Fake(), 3, 1) },
                        ProtocolMoveTarget("de", "Seedbox Deluge") { ClientOperations(destination, 3, 1) }),
                    moveOnly = true, suggestedTarget = "de" to "tv episode rule")
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.waitForIdle()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION)
            .assertTextContains("Seedbox Deluge (tv episode rule)", substring = true)
        rule.waitForIdle()
        assertEquals("a suggestion never copies anything", 0, destination.adds)
        org.junit.Assert.assertTrue(source.present)
    }

    @Test fun moveAdviceRequiresTheCurrentDestinationsDefaultAndCapabilities() {
        val source = Fake()
        val verified = Target()
        val noPlace = Target().apply { defaultDirectory = null }
        val noStopped = Target().apply { capabilities -= ClientCapability.ADD_STOPPED }
        val sourceOperations = { ClientOperations(source, 3, 1) }
        var destination by mutableStateOf(verified)
        rule.setContent {
            ChunksTheme {
                val selected = destination
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "Source", sourceClientId = "source", observedStarted = false,
                    current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = sourceOperations, onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("same-id", "Destination",
                        connectionWitness = selected) { ClientOperations(selected, 3, 1) }),
                    suggestedTarget = "same-id" to "tv episode rule"
                )
            }
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        val suggestion = rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION).fetchSemanticsNodes().isNotEmpty()
        }
        for (unsupported in listOf(noPlace, noStopped)) {
            rule.runOnIdle { destination = unsupported }
            val manualTarget = rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".same-id")
            // Read Compose semantics after replacing the connection so the
            // recomposition starts the new probe before we await its result.
            manualTarget.assertExists()
            rule.waitUntil(5_000) { unsupported.sessionReads.get() > 0 }
            suggestion.assertDoesNotExist()
            assertEquals("one read for the replacement connection", 1, unsupported.sessionReads.get())
        }
        assertEquals(0, source.writes)
        assertEquals(0, verified.adds + noPlace.adds + noStopped.adds)
    }

    @Test fun openingMoveRefinesTheSuggestionFromTheJobsOwnFilesWithoutWriting() {
        val source = Fake(); val destination = Target()
        val sourceOperations = { ClientOperations(source, 3, 1) }
        var destinationCurrent by mutableStateOf(true)
        var metadataPending by mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                ProtocolClientOperationsPanel(
                    hash = hash, clientLabel = "rTorrent", sourceClientId = "rt", observedStarted = false,
                    current = true, sourceGeneration = "fixture-generation", receiptOwner = testReceipts,
                    createOperations = sourceOperations, onChanged = {},
                    moveTargets = listOf(ProtocolMoveTarget("other", "Other") { ClientOperations(Fake(), 3, 1) },
                        ProtocolMoveTarget("de", "Seedbox Deluge") { ClientOperations(destination, 3, 1) }),
                    moveOnly = true, suggestedTarget = null,
                    routingMetadataPending = metadataPending,
                    suggestForFiles = { names ->
                        if (destinationCurrent && names == listOf("a")) "de" to "book rule" else null
                    })
            }
        }
        rule.waitForIdle()
        assertEquals("nothing is read before Copy/Move is opened", 0, source.fileReads)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        val suggestion = rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION)
        suggestion.assertDoesNotExist()
        assertEquals("an open Move review must wait for known pending metadata", 0, source.fileReads)
        rule.runOnIdle { metadataPending = false }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION).fetchSemanticsNodes().isNotEmpty()
        }
        suggestion.assertTextContains("Seedbox Deluge (book rule)", substring = true)

        rule.runOnIdle { destinationCurrent = false }
        suggestion.assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".de").assertExists()
        rule.runOnIdle { destinationCurrent = true }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION).fetchSemanticsNodes().isNotEmpty()
        }
        suggestion.assertTextContains("Seedbox Deluge (book rule)", substring = true)
        assertEquals("target refreshes reuse the exact job's file read", 1, source.fileReads)
        assertEquals("reading files writes nothing", 0, source.writes)
        assertEquals(0, destination.adds)
    }
}
