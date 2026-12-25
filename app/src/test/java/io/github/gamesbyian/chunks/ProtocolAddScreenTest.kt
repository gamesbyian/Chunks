package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProtocolAddScreenTest {
    @Test fun fullTopicMagnetRequiresStoppedAndKeepsTheCompleteReceipt() = fullTopicAdd(false)

    @Test fun metadataConsentSendsOneNativeStopConditionWithoutStartingPayload() = fullTopicAdd(true)

    @Test fun metadataConsentAlsoUsesNativeStopOn531() = fullTopicAdd(true, "v5.3.1")

    private fun fullTopicAdd(lookup: Boolean, version: String = "v5.1.0") {
        val endpoint = "https://example.invalid/"
        val profile = io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(
            RemoteBackendKind.QBITTORRENT, endpoint, "alice").value
        val digest = hash.repeat(2).take(64)
        val writes = java.util.concurrent.atomic.AtomicInteger()
        val client = QBittorrentClient(RemoteCredentials(endpoint, "alice", "test"), QBittorrentReadOnlyRpc.Wire { call ->
            fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
            when (call.url.path.substringAfter("/api/v2/")) {
                "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                    mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                "app/version" -> ok(version)
                "app/webapiVersion" -> ok("2.11.3")
                "app/preferences" -> ok("""{"temp_path_enabled":false,"queueing_enabled":false,"add_trackers_enabled":false,"add_trackers_from_url_enabled":false}""")
                "app/defaultSavePath" -> ok("/data")
                "torrents/info" -> if (writes.get() == 0) ok("[]") else ok(
                    """[{"hash":"$hash","infohash_v1":"","infohash_v2":"$digest","state":"stoppedDL",
                        "save_path":"/data","added_on":42,"size":16384,"completed":0,"total_size":${if (lookup) 16384 else -1}}]""")
                "torrents/add" -> {
                    assertEquals(lookup, requireNotNull(call.body).decodeToString().contains("&stopCondition=MetadataReceived"))
                    writes.incrementAndGet()
                    ok("Ok.")
                }
                else -> error("Unexpected request")
            }
        })
        val attempt = ProtocolAddAttempt()
        val start = mutableStateOf(true)
        val draft = mutableStateOf("magnet:?xt=urn:btmh:1220$digest")
        val torrent = mutableStateOf<PendingLocalAdd?>(null)
        val create = { ClientOperations(client) }
        rule.setContent {
            ChunksTheme {
                ProtocolAddScreen(profileId = profile, clientLabel = "Box", createOperations = create,
                    destinationPicker = {}, sourceDraft = draft, reviewedTorrent = torrent, startState = start,
                    attempt = attempt, attemptScope = androidx.compose.runtime.rememberCoroutineScope(), onViewTransfer = {})
            }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("Turn off Start to register this magnet stopped."))
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsNotEnabled()
        rule.runOnIdle { start.value = false }
        if (lookup) rule.onNodeWithText("Fetch metadata on Add, then stop").performScrollTo().performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(10_000) { attempt.outcome != null }
        rule.runOnIdle {
            assertEquals(digest, attempt.coordinator(profile).receiptIdentity?.v2)
            assertTrue(attempt.outcome is ClientOperationOutcome.Verified)
            assertEquals(1, writes.get())
        }
    }

    @Test fun fillUsesOnlyExactClientFoldersAndPreservesManualDrafts() {
        val exact = "/remote/Film library/"
        org.junit.Assert.assertEquals(exact, protocolFolderSeed("", exact))
        for (invalid in listOf(null, "", "relative", "/other/../folder", "/other\nfolder", "/space ")) {
            org.junit.Assert.assertNull(protocolFolderSeed("", invalid))
        }
        for (draft in listOf(" ", "/", "unfinished", "/custom"))
            org.junit.Assert.assertNull(protocolFolderSeed(draft, exact))
    }

    @get:Rule val rule = createComposeRule()
    private val hash = "cd".repeat(20)

    private inner class Fake(
        val levels: Set<ClientFilePriority> = ClientFilePriority.entries.toSet()
    ) : TorrentClient {
        override val kind = TorrentClientKind.DELUGE
        var added: ClientAddRequest? = null
        var writes = 0
        var loseNextWrite = false
        /** Stop at a real suspend boundary so a newer source can arrive before the old response. */
        var beforeAddCompletion: CompletableDeferred<Unit>? = null
        /** The write lands on the client, but its reply is lost. */
        var landThenLoseNextWrite = false
        var reads = 0
        var sessionReads = 0
        var failFirstProbe = false
        override suspend fun session(): ClientSessionInfo {
            if (++sessionReads == 1 && failFirstProbe) throw java.io.IOException("offline")
            return ClientSessionInfo(kind, "2.1", "/srv/dl", ClientCapability.entries.toSet(), levels)
        }
        override suspend fun torrents() = listOfNotNull(torrent(hash))
        override suspend fun torrent(hash: String): ClientTorrent? = also { reads++ }.added?.takeIf { hash == this@ProtocolAddScreenTest.hash }?.let {
            ClientTorrent(hash, "x", if (it.startNow) ClientRunState.DOWNLOADING else ClientRunState.STOPPED,
                null, null, null, null, it.directory ?: "/srv/dl")
        }
        override suspend fun files(hash: String) = emptyList<io.github.gamesbyian.chunks.rpc.ClientFile>()
        override suspend fun add(request: ClientAddRequest) {
            writes++
            beforeAddCompletion?.await()
            if (loseNextWrite) { loseNextWrite = false; throw io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException("lost") }
            added = request
            if (landThenLoseNextWrite) { landThenLoseNextWrite = false; throw io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException("lost") }
        }
        override suspend fun setStarted(hash: String, started: Boolean) = Unit
        override suspend fun remove(hash: String, deleteData: Boolean) = Unit
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = Unit
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = Unit
        override suspend fun recheck(hash: String) = Unit
    }

    @Test fun retryConnectionKeepsTheSourceAndNeverSubmits() {
        val fake = Fake().apply { failFirstProbe = true }
        val source = "magnet:?xt=urn:btih:$hash&dn=x"
        val draft = mutableStateOf(source)
        renderMagnetAdd(fake, ProtocolAddAttempt(), draft)
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsNotEnabled()
        rule.onNodeWithText("Check connection again").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Check connection again").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsEnabled()
        assertEquals(source, draft.value)
        assertEquals(2, fake.sessionReads)
        assertEquals(0, fake.writes)
    }

    @Test fun stoppedMagnetAddIsSubmittedOnceAndConfirmedByReadback() {
        val fake = Fake()
        val attempt = ProtocolAddAttempt()
        val start = mutableStateOf(false)
        val draft = mutableStateOf("")
        val torrent = mutableStateOf<PendingLocalAdd?>(null)
        rule.setContent {
            ChunksTheme {
                ProtocolAddScreen(
                    profileId = "p", clientLabel = "Box Deluge",
                    createOperations = { ClientOperations(fake, 3, 1) },
                    destinationPicker = {},
                    sourceDraft = draft, reviewedTorrent = torrent,
                    startState = start, attempt = attempt, attemptScope = androidx.compose.runtime.rememberCoroutineScope(),
                    onViewTransfer = {}
                )
            }
        }
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).performTextInput("magnet:?xt=urn:btih:$hash&dn=x")
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo()
            .assertIsEnabled().performClick()
        rule.waitUntil(5_000) { attempt.outcome != null }
        rule.waitForIdle()
        // The one shared receipt: verified by the coordinator's evidence, not prose.
        rule.onNodeWithText("Added to Box Deluge").performScrollTo()
        rule.onNode(androidx.compose.ui.test.hasStateDescription("Verified")).assertExists()
        assertEquals(1, fake.writes)
        assertFalse(fake.added!!.startNow)
        assertEquals(hash, (fake.added!!.source as ClientAddSource.Magnet).infoHash)
        // A settled attempt must be explicitly cleared; no second submission.
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, fake.writes)
    }

    @Test fun ariaSkipsAreFrozenIntoOnePausedAddWithoutPriorityOrRetry() {
        val bytes = ("d4:infod5:filesl" +
            "d6:lengthi1e4:pathl1:aeed6:lengthi1e4:pathl1:beed6:lengthi1e4:pathl1:ceee" +
            "4:name1:x12:piece lengthi16384e6:pieces20:12345678901234567890ee").encodeToByteArray()
        val source = mutableStateOf<PendingLocalAdd?>(
            PendingLocalAdd(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(bytes), bytes))
        fun sibling(id: String) = org.json.JSONObject().put("gid", id.repeat(16)).put("status", "paused")
        val fixture = io.github.gamesbyian.chunks.rpc.Aria2ReadOnlyRpcTest.Fixture(sibling("1"), sibling("2"))
        fixture.options = org.json.JSONObject().put("dir", "/fixture")
        // Even with Start chosen the Add itself is paused, and an unconfirmed Add is never started.
        val writes = mutableListOf<String>()
        val client = io.github.gamesbyian.chunks.rpc.Aria2Rpc(
            "https://example.invalid/jsonrpc", "fixture-test-secret") { url, body ->
            val request = org.json.JSONObject(body.decodeToString())
            if (request.getString("method") != "aria2.addTorrent") fixture.wire.exchange(url, body)
            else {
                val params = request.getJSONArray("params")
                val options = params.getJSONObject(3)
                assertEquals("true", options.getString("pause"))
                writes += options.getString("select-file")
                throw java.io.IOException("lost")
            }
        }.AddClient("aria") { true }
        val attempt = ProtocolAddAttempt()
        val start = mutableStateOf(false)
        rule.setContent {
            ChunksTheme {
                ProtocolAddScreen(profileId = "aria", clientLabel = "aria2",
                    createOperations = { ClientOperations(client, 1, 0) }, destinationPicker = {},
                    sourceDraft = mutableStateOf(""), reviewedTorrent = source,
                    startState = start, attempt = attempt,
                    attemptScope = androidx.compose.runtime.rememberCoroutineScope(), onViewTransfer = {})
            }
        }
        rule.onNodeWithTag(ChunksSemantics.ADD_FILE_CHOICE).performScrollTo().performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_FILE_PRIORITY + ".0").assertDoesNotExist()
        fun toggle(name: String) = rule.onNodeWithText(name).performScrollTo().performClick()
        toggle("b")
        toggle("a")
        toggle("c")
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsNotEnabled()
        toggle("a")
        toggle("c")
        rule.runOnIdle { start.value = true }
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsEnabled()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(5_000) { attempt.outcome != null }
        assertTrue(attempt.outcome is ClientOperationOutcome.Uncertain)
        assertEquals(listOf("1,3"), writes)
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun addTimeHighIsOfferedOnlyAtLevelsTheClientStoresAndFrozenIntoTheOneAdd() {
        // Deluge-like: no distinct Low. The cycle is Normal -> High -> Normal only.
        val fake = Fake(levels = setOf(ClientFilePriority.SKIP, ClientFilePriority.NORMAL, ClientFilePriority.HIGH))
        val bytes = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request("pack", listOf(
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("one.bin"), 20_000L) {
                    ByteArray(20_000).inputStream() },
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("two.bin"), 20_000L) {
                    ByteArray(20_000) { 1 }.inputStream() }),
                trackerTiers = emptyList(), pieceLength = 16 * 1024)).torrent
        val torrent = mutableStateOf<PendingLocalAdd?>(
            PendingLocalAdd(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(bytes), bytes))
        val attempt = ProtocolAddAttempt()
        rule.setContent {
            ChunksTheme {
                ProtocolAddScreen(
                    profileId = "p", clientLabel = "Box Deluge",
                    createOperations = { ClientOperations(fake, 3, 1) },
                    destinationPicker = {},
                    sourceDraft = mutableStateOf(""), reviewedTorrent = torrent,
                    startState = mutableStateOf(false), attempt = attempt,
                    attemptScope = androidx.compose.runtime.rememberCoroutineScope(),
                    onViewTransfer = {}
                )
            }
        }
        rule.onNodeWithTag(ChunksSemantics.ADD_FILE_CHOICE).performScrollTo().performClick()
        rule.waitForIdle()
        val one = rule.onNodeWithTag(ChunksSemantics.ADD_FILE_PRIORITY + ".0")
        one.performScrollTo().assertTextEquals("Normal").performClick()
        rule.waitForIdle()
        one.assertTextEquals("High").performClick()
        rule.waitForIdle()
        one.assertTextEquals("Normal").performClick()   // never Low on this client
        rule.waitForIdle()
        one.assertTextEquals("High")
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(5_000) { attempt.outcome != null }
        assertEquals("one Add", 1, fake.writes)
        val sent = fake.added!!
        assertEquals(setOf(0), sent.filePriorities.keys)
        assertEquals(ClientFilePriority.HIGH, sent.filePriorities.getValue(0).priority)
        assertEquals("one.bin", sent.filePriorities.getValue(0).path.substringAfterLast('/'))
        assertEquals(emptyMap<Int, String>(), sent.skippedFiles)
    }

    private fun renderMagnetAdd(fake: Fake, attempt: ProtocolAddAttempt, draft: androidx.compose.runtime.MutableState<String>) {
        rule.setContent {
            ChunksTheme {
                ProtocolAddScreen(
                    profileId = "p", clientLabel = "Box Deluge",
                    createOperations = { ClientOperations(fake, 3, 1) },
                    destinationPicker = {},
                    sourceDraft = draft, reviewedTorrent = mutableStateOf(null),
                    startState = mutableStateOf(false), attempt = attempt,
                    attemptScope = androidx.compose.runtime.rememberCoroutineScope(),
                    onViewTransfer = {}
                )
            }
        }
        rule.waitForIdle()
    }

    @Test fun anUnresolvedAddCannotBeDismissedOrSubmittedAgain() {
        val fake = Fake().apply { loseNextWrite = true }
        val attempt = ProtocolAddAttempt()
        val draft = mutableStateOf("magnet:?xt=urn:btih:$hash&dn=x")
        renderMagnetAdd(fake, attempt, draft)
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitUntil(5_000) { attempt.outcome != null }
        rule.waitForIdle()
        assertEquals(1, fake.writes)
        // Add is unavailable while the uncertain write is unresolved: no blind second write.
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsNotEnabled().performClick()
        rule.waitForIdle()
        assertEquals("no blind second write after an uncertain Add", 1, fake.writes)
        rule.onNodeWithText("Couldn't confirm Add on Box Deluge").assertExists()
        rule.onNodeWithTag(ChunksSemantics.ADD_ANOTHER).assertDoesNotExist()
        rule.runOnIdle { assertFalse(attempt.clearSettled("p")) }
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsNotEnabled()
        assertEquals("no second write after an attempted reset", 1, fake.writes)
    }

    @Test fun aVerifiedAddDoesNotBlockTheNextReviewedSource() {
        val fake = Fake()
        val attempt = ProtocolAddAttempt()
        val draft = mutableStateOf("magnet:?xt=urn:btih:$hash&dn=x")
        renderMagnetAdd(fake, attempt, draft)
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitUntil(5_000) { attempt.outcome is ClientOperationOutcome.Verified }
        val other = "ef".repeat(20)
        rule.runOnIdle { draft.value = "magnet:?xt=urn:btih:$other&dn=y"; fake.added = null }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitUntil(5_000) { fake.writes == 2 }
        assertEquals(other, (fake.added!!.source as ClientAddSource.Magnet).infoHash)
    }

    @Test fun acknowledgingOldProtocolAddKeepsNewerMagnetDraft() {
        val fake = Fake()
        val attempt = ProtocolAddAttempt()
        val draft = mutableStateOf("magnet:?xt=urn:btih:$hash&dn=old")
        renderMagnetAdd(fake, attempt, draft)
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitUntil(5_000) { attempt.outcome is ClientOperationOutcome.Verified }
        val newer = "magnet:?xt=urn:btih:" + "ef".repeat(20) + "&dn=new"
        rule.runOnIdle { draft.value = newer }
        rule.onNodeWithTag(ChunksSemantics.ADD_ANOTHER).performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals("An older receipt may not erase a newer shared magnet", newer, draft.value)
            assertEquals("No second Add until a new explicit submission", 1, fake.writes)
        }
    }

    @Test fun submittedProtocolSourceFingerprintIsExactAndCannotEraseANewDocument() {
        val bytes = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request("exact-review",
                listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(
                    listOf("one.bin"), 1024L) { ByteArray(1024).inputStream() }),
                trackerTiers = emptyList(), pieceLength = 16 * 1024)).torrent
        val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(bytes)
        val first = PendingLocalAdd(preview, bytes)
        val attempt = ProtocolAddAttempt()
        val selectedText = "magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Fprivate.one"
        assertTrue(attempt.claim("p", hash, selectedText, first))
        assertTrue(attempt.submittedTextStillSelected(selectedText))
        assertTrue(attempt.submittedFileStillSelected(first))
        assertFalse(attempt.submittedTextStillSelected(
            "magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Fprivate.two"))
        // A newly reviewed file object, even with the same infohash and
        // identical bytes, is a distinct user source and must survive.
        assertFalse(attempt.submittedFileStillSelected(PendingLocalAdd(preview, bytes.copyOf())))
        first.bytes[0] = (first.bytes[0].toInt() xor 1).toByte()
        assertFalse(attempt.submittedFileStillSelected(first))
        attempt.releaseUnwritten("p", hash)
        assertFalse(attempt.submittedTextStillSelected(selectedText))
        assertFalse(attempt.submittedFileStillSelected(first))
    }

    @Test fun lateOldAddVerificationCannotResetNewSourceArtworkOptOut() {
        val gate = CompletableDeferred<Unit>()
        val fake = Fake().apply { beforeAddCompletion = gate }
        val attempt = ProtocolAddAttempt()
        val oldSource = "magnet:?xt=urn:btih:$hash&dn=old"
        val draft = mutableStateOf(oldSource)
        val artwork = mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                ProtocolAddScreen(
                    profileId = "p", clientLabel = "Box Deluge",
                    createOperations = { ClientOperations(fake, 3, 1) },
                    destinationPicker = {},
                    sourceDraft = draft, reviewedTorrent = mutableStateOf(null),
                    startState = mutableStateOf(false),
                    artworkState = artwork, attempt = attempt,
                    attemptScope = androidx.compose.runtime.rememberCoroutineScope(),
                    onViewTransfer = {}
                )
            }
        }
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitUntil(10_000) { fake.writes == 1 }
        // A genuine external Share can update the app-owned draft while
        // the previous wire call is still in flight. The new Add's opt-out
        // must not be reset by its predecessor's delayed positive outcome.
        val newSource = "magnet:?xt=urn:btih:" + "ef".repeat(20) + "&dn=new"
        rule.runOnIdle { draft.value = newSource; artwork.value = false }
        gate.complete(Unit)
        rule.waitUntil(10_000) { attempt.outcome is ClientOperationOutcome.Verified }
        rule.runOnIdle {
            assertEquals(newSource, draft.value)
            assertFalse("Old Add verification must not override a newer source's opt-out", artwork.value)
            assertEquals("One write for only the old source", 1, fake.writes)
        }
    }

    @Test fun differentProfileCannotReleaseSameHashInFlightClaim() {
        val attempt = ProtocolAddAttempt()
        assertTrue(attempt.claim("profile-A", hash, "magnet:?xt=urn:btih:$hash&dn=A"))
        attempt.releaseUnwritten("profile-B", hash)
        assertEquals("profile-A", attempt.profileId)
        assertTrue("Unrelated client may not release an in-flight Add", attempt.busy)
        attempt.releaseUnwritten("profile-A", hash)
        assertFalse(attempt.busy)
        assertEquals(null, attempt.profileId)
    }

    @Test fun anotherClientsAttemptBlocksSubmission() {
        val attempt = ProtocolAddAttempt().apply { claim("other", hash) }
        val draft = mutableStateOf("magnet:?xt=urn:btih:$hash")
        rule.setContent {
            ChunksTheme {
                ProtocolAddScreen(
                    profileId = "p", clientLabel = "Box", createOperations = { ClientOperations(Fake(), 3, 1) },
                    destinationPicker = {}, sourceDraft = draft,
                    reviewedTorrent = mutableStateOf(null), startState = mutableStateOf(true),
                    attempt = attempt, attemptScope = MainScope(), onViewTransfer = {}
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsNotEnabled()
    }

    @Test fun checkStatusReadsOnceAndConfirmsALandedJobWithoutASecondWrite() {
        val fake = Fake().apply { landThenLoseNextWrite = true }
        val attempt = ProtocolAddAttempt()
        val draft = mutableStateOf("magnet:?xt=urn:btih:$hash&dn=x")
        renderMagnetAdd(fake, attempt, draft)
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitUntil(5_000) { attempt.outcome != null }
        rule.waitForIdle()
        rule.onNodeWithText("Couldn't confirm Add on Box Deluge").assertExists()
        val readsBefore = fake.reads
        rule.onNodeWithTag(ChunksSemantics.ADD_CHECK_STATUS).performScrollTo().performClick()
        rule.waitUntil(5_000) { attempt.checkNote != null }
        rule.waitForIdle()
        // Exact job, folder and stopped state are confirmed, never attributed to this Add.
        rule.onNodeWithText("Found on Box Deluge").performScrollTo()
        assertEquals("one read-only exact-hash read", readsBefore + 1, fake.reads)
        assertEquals("never a second write", 1, fake.writes)
        rule.onNodeWithTag(ChunksSemantics.ADD_CHECK_STATUS).assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsNotEnabled()
        // Acknowledging the confirmed session retires the ticket without resending.
        rule.onNodeWithTag(ChunksSemantics.ADD_ANOTHER).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.EMPTY,
            attempt.coordinator("p").phase)
        assertEquals(1, fake.writes)
    }

    @Test fun checkStatusOfAJobThatNeverLandedKeepsTheFence() {
        val fake = Fake().apply { loseNextWrite = true }
        val attempt = ProtocolAddAttempt()
        val draft = mutableStateOf("magnet:?xt=urn:btih:$hash&dn=x")
        renderMagnetAdd(fake, attempt, draft)
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().performClick()
        rule.waitUntil(5_000) { attempt.outcome != null }
        rule.onNodeWithTag(ChunksSemantics.ADD_CHECK_STATUS).performScrollTo().performClick()
        rule.waitUntil(5_000) { attempt.checkNote != null }
        rule.waitForIdle()
        rule.onNodeWithText("Couldn't confirm Add on Box Deluge").assertExists()
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performScrollTo().assertIsNotEnabled()
        assertEquals(io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.READBACK_REQUIRED,
            attempt.coordinator("p").phase)
        assertEquals(1, fake.writes)
    }
}
