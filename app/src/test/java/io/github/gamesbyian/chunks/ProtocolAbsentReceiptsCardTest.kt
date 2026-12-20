package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #2026: a retained receipt whose job is no longer listed cannot be reached
 * from Details. Transfers offers its read-only check; it must read exactly
 * that hash once, never write, and release only that receipt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProtocolAbsentReceiptsCardTest {
    @get:Rule val rule = createComposeRule()
    private val removed = "cd".repeat(20)
    private val listed = "ab".repeat(20)
    private val profile = "profile-a"

    private class Probe(var present: Set<String> = emptySet()) : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        val reads = mutableListOf<String>()
        var writes = 0
        var failRead: Throwable? = null
        var answerHash: String? = null
        override suspend fun session() = ClientSessionInfo(kind, "4", "/d", ClientCapability.entries.toSet())
        override suspend fun torrents() = present.map { row(it) }
        override suspend fun torrent(hash: String): ClientTorrent? {
            reads += hash
            failRead?.let { throw it }
            return if (hash in present) row(answerHash ?: hash) else null
        }
        private fun row(hash: String) = ClientTorrent(hash, "n", ClientRunState.STOPPED, 1, 0, 0, 0, "/d")
        override suspend fun files(hash: String) = listOf(ClientFile(0, "a", 1, 0, ClientFilePriority.NORMAL))
        override suspend fun add(request: ClientAddRequest) { writes++ }
        override suspend fun setStarted(hash: String, started: Boolean) { writes++ }
        override suspend fun remove(hash: String, deleteData: Boolean) { writes++ }
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) { writes++ }
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) { writes++ }
        override suspend fun recheck(hash: String) { writes++ }
        override suspend fun transferSource(hash: String) =
            io.github.gamesbyian.chunks.rpc.ClientMagnets.build(hash, "n", emptyList())
    }

    /** A Remove whose reply was lost: possible write, then UNKNOWN. */
    private fun unknownRemove(owner: ProtocolOperationReceiptOwner, hash: String): ProtocolOperationReceiptOwner.Key {
        val key = ProtocolOperationReceiptOwner.Key(profile, hash)
        val ticket = requireNotNull(owner.begin(key, "g1", ProtocolOperationKind.REMOVE))
        assertTrue(owner.possibleWrite(ticket))
        owner.cancel(ticket)
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
        return key
    }

    private fun source(probe: Probe, listedHashes: Set<String>, current: () -> Boolean = { true }) =
        ProtocolReceiptCheckSource(profile, "Seedbox T", listedHashes, { ClientOperations(probe, 3, 1) }, current)

    @Test fun identicalLabelsAndShortReferencesStillExposeTheExactCheckedAccountAndTransfer() {
        val owner = ProtocolOperationReceiptOwner()
        val ids = listOf("a".repeat(64), "a".repeat(10) + "b".repeat(54))
        val probes = ids.map { Probe() }
        val sources = ids.mapIndexed { index, id ->
            val ticket = requireNotNull(owner.begin(ProtocolOperationReceiptOwner.Key(id, removed),
                "g1", ProtocolOperationKind.REMOVE))
            assertTrue(owner.possibleWrite(ticket))
            owner.cancel(ticket)
            ProtocolReceiptCheckSource(id, "Home", emptySet(), { ClientOperations(probes[index], 3, 1) }, { true })
        }
        rule.setContent { ChunksTheme { ProtocolAbsentReceiptsCard(sources, owner) } }
        rule.onNodeWithContentDescription("Check transfer $removed on Home · Account ${ids.first()} without changing it")
            .performClick()
        val key = ProtocolOperationReceiptOwner.Key(ids.first(), removed)
        rule.waitUntil(5_000) { owner.receipt(key)?.phase == ProtocolOperationReceiptOwner.Phase.RECONCILED_ABSENT }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + removed)
            .assertTextContains(ids.first(), substring = true).assertTextContains(removed, substring = true)
        assertEquals(listOf(removed), probes.first().reads)
        assertTrue(probes.last().reads.isEmpty())
        assertTrue(probes.all { it.writes == 0 })
    }

    @Test fun metadataOnlyReaderCannotReleaseEarlierRemovalOrAnotherProfile() = runBlocking {
        val owner = ProtocolOperationReceiptOwner()
        val removal = unknownRemove(owner, removed)
        val key = ProtocolOperationReceiptOwner.Key(profile, listed)
        val ticket = requireNotNull(owner.begin(key, "g", ProtocolOperationKind.ARIA_METADATA))
        assertTrue(owner.possibleWrite(ticket))
        owner.cancel(ticket)
        val fixture = io.github.gamesbyian.chunks.rpc.Aria2ReadOnlyRpcTest.Fixture(
            org.json.JSONObject().put("gid", "1".repeat(16)).put("status", "paused"),
            org.json.JSONObject().put("gid", "2".repeat(16)).put("status", "paused"))
        val rpc = io.github.gamesbyian.chunks.rpc.Aria2Rpc("https://example.invalid/jsonrpc",
            "fixture-test-secret", fixture.wire)
        val source = ProtocolReceiptCheckSource(profile, "aria2", emptySet(), {
            ClientOperations(rpc.AddClient(profile) { true })
        }, { true }, metadataOnly = true)
        val receipt = source.absent(owner).single()
        assertEquals(key, receipt.ticket.key)
        assertEquals(ProtocolReceiptCheck.NOT_CHECKABLE,
            checkRetainedProtocolReceipt(owner, receipt, ClientOperations(rpc.AddClient("other") { true })) { true })
        assertTrue(fixture.methods.isEmpty())
        assertEquals(ProtocolReceiptCheck.RELEASED,
            checkRetainedProtocolReceipt(owner, receipt, source.createOperations?.invoke()) { true })
        assertTrue(owner.blocksWrite(removal))
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun onlyCheckableReceiptsOfAbsentJobsOfThatProfileAreOffered() {
        val owner = ProtocolOperationReceiptOwner()
        unknownRemove(owner, removed)
        unknownRemove(owner, listed)
        val other = ProtocolOperationReceiptOwner.Key("profile-b", "ef".repeat(20))
        owner.begin(other, "g", ProtocolOperationKind.STOP) // PREFLIGHT: in flight, never checkable
        assertEquals(listOf(removed),
            absentJobReceipts(owner, profile, setOf(listed)).map { it.ticket.key.hash })
        assertTrue(absentJobReceipts(owner, "profile-b", emptySet()).isEmpty())
    }

    @Test fun readOnlyCheckReleasesOnlyTheExactAbsentReceiptWithoutAnyWrite() {
        val owner = ProtocolOperationReceiptOwner()
        val absentKey = unknownRemove(owner, removed)
        val listedKey = unknownRemove(owner, listed)
        val probe = Probe(present = setOf(listed))
        rule.setContent { ChunksTheme { ProtocolAbsentReceiptsCard(listOf(source(probe, setOf(listed))), owner) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + removed).performClick()
        rule.waitUntil(5_000) { owner.receipt(absentKey)?.phase == ProtocolOperationReceiptOwner.Phase.RECONCILED_ABSENT }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + removed)
            .assertTextContains("not registered", substring = true)
        assertEquals("exactly one read of the exact hash", listOf(removed), probe.reads)
        assertEquals("never a write", 0, probe.writes)
        assertEquals("the listed job's receipt stays for its own Details",
            ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(listedKey)?.phase)
    }

    @Test fun theCardStaysWithItsOutcomeAfterTheLastReceiptIsReleased() {
        // Regression from the hosted installed witness: the screen removed the
        // card together with the last released receipt, hiding the result.
        val owner = ProtocolOperationReceiptOwner()
        val key = unknownRemove(owner, removed)
        val probe = Probe()
        val sources = listOf(source(probe, emptySet()))
        val results = androidx.compose.runtime.mutableStateMapOf<ProtocolOperationReceiptOwner.Key, String>()
        rule.setContent {
            ChunksTheme {
                if (showAbsentReceiptsCard(owner, sources, results))
                    ProtocolAbsentReceiptsCard(sources, owner, results)
            }
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + removed).performClick()
        rule.waitUntil(5_000) { owner.receipt(key)?.phase == ProtocolOperationReceiptOwner.Phase.RECONCILED_ABSENT }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + removed)
            .assertTextContains("not registered", substring = true)
        assertTrue("no receipt is left to check", absentJobReceipts(owner, profile, emptySet()).isEmpty())
        assertTrue(showAbsentReceiptsCard(owner, sources, results))
        assertTrue("nothing to show for a profile without receipts or results",
            !showAbsentReceiptsCard(ProtocolOperationReceiptOwner(), sources, emptyMap()))
    }

    @Test fun aLockedProfilesOutcomeIsRetainedButNotShown() {
        val owner = ProtocolOperationReceiptOwner()
        val key = unknownRemove(owner, removed)
        val probe = Probe()
        val results = androidx.compose.runtime.mutableStateMapOf<ProtocolOperationReceiptOwner.Key, String>()
        var unlocked by androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                val sources = if (unlocked) listOf(source(probe, emptySet())) else emptyList()
                val visible: (ProtocolOperationReceiptOwner.Key) -> Boolean = { unlocked && it.profileId == profile }
                if (showAbsentReceiptsCard(owner, sources, results, visible))
                    ProtocolAbsentReceiptsCard(sources, owner, results, resultVisible = visible)
            }
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + removed).performClick()
        rule.waitUntil(5_000) { owner.receipt(key)?.phase == ProtocolOperationReceiptOwner.Phase.RECONCILED_ABSENT }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + removed).assertExists()
        rule.runOnIdle { unlocked = false }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPTS).assertDoesNotExist()
        rule.runOnIdle {
            assertTrue("the outcome is retained while hidden", key in results)
            unlocked = true
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + removed)
            .assertTextContains("not registered", substring = true)
        assertEquals(0, probe.writes)
    }

    @Test fun storageRetryRestoresTheExactCheckWithoutContactingTheClient() {
        val owner = ProtocolOperationReceiptOwner()
        val store = SharedPreferencesReceiptJournal(
            androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>())
        assertTrue(store.save(listOf(ProtocolOperationReceiptOwner.Persisted(profile, removed, "REMOVE", "UNKNOWN"))))
        val readable = java.util.concurrent.atomic.AtomicBoolean(false)
        owner.attach(object : ProtocolOperationReceiptOwner.Journal by store {
            override fun load() = if (readable.get()) store.load() else throw java.io.IOException("private")
        })
        assertTrue(showAbsentReceiptsCard(owner, emptyList(), emptyMap()))
        val probe = Probe()
        val button = ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + removed
        rule.setContent {
            ChunksTheme { ProtocolAbsentReceiptsCard(listOf(source(probe, emptySet())), owner) }
        }
        rule.onNodeWithTag(button).assertDoesNotExist()
        rule.onNodeWithText("Check saved requests again").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Still unable", substring = true).fetchSemanticsNodes().size == 1
        }
        readable.set(true)
        rule.onNodeWithText("Check saved requests again").performClick()
        rule.waitUntil(5_000) { !owner.restoreBlocked }
        rule.onNodeWithTag(button).assertExists()
        assertTrue(probe.reads.isEmpty())
        assertEquals(0, probe.writes)
        rule.onNodeWithTag(button).performClick()
        rule.waitUntil(5_000) { store.load().isEmpty() }
        assertEquals(listOf(removed), probe.reads)
        assertEquals(0, probe.writes)
    }

    @Test fun failedSaveAfterAnExactReadKeepsTheButtonAndRequiresAnotherReadWithoutAWrite() {
        val store = SharedPreferencesReceiptJournal(
            androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>())
        var failClear = false
        val owner = ProtocolOperationReceiptOwner().apply {
            attach(object : ProtocolOperationReceiptOwner.Journal by store {
                override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>) =
                    if (failClear && entries.isEmpty()) false else store.save(entries)
            })
        }
        val key = unknownRemove(owner, removed)
        val probe = Probe()
        val checked = mutableListOf<String>()
        failClear = true
        rule.setContent {
            ChunksTheme {
                ProtocolAbsentReceiptsCard(listOf(source(probe, emptySet())), owner, onChecked = { checked += it })
            }
        }
        val button = ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + removed
        val result = ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + removed
        rule.onNodeWithTag(button).performClick()
        rule.waitUntil(5_000) { probe.reads.size == 1 }
        rule.onNodeWithTag(result).assertTextContains("Could not save", substring = true)
        rule.runOnIdle {
            assertTrue(checked.isEmpty())
            assertTrue(owner.blocksWrite(key))
            assertTrue(ProtocolOperationReceiptOwner().apply { attach(store) }.blocksWrite(key))
            failClear = false
        }
        rule.onNodeWithTag(button).performClick()
        rule.waitUntil(5_000) { checked.size == 1 }
        rule.onNodeWithTag(result).assertTextContains("not registered", substring = true)
        assertEquals(listOf(profile), checked)
        assertEquals(listOf(removed, removed), probe.reads)
        assertEquals(0, probe.writes)
        assertTrue(store.load().isEmpty())
    }

    @Test fun failedReadKeepsTheReceiptUnresolvedAndSaysSo() {
        val owner = ProtocolOperationReceiptOwner()
        val key = unknownRemove(owner, removed)
        val probe = Probe().apply { failRead = java.io.IOException("offline") }
        rule.setContent { ChunksTheme { ProtocolAbsentReceiptsCard(listOf(source(probe, emptySet())), owner) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + removed).performClick()
        rule.waitUntil(5_000) { probe.reads.size == 1 }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + removed)
            .assertTextContains("remains unresolved", substring = true)
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
        assertEquals(0, probe.writes)
    }

    @Test fun ownerChangeDuringTheReadOrAWrongHashReplyNeverReleases() = runBlocking {
        val owner = ProtocolOperationReceiptOwner()
        val key = unknownRemove(owner, removed)
        val probe = Probe()
        var current = true
        val ops = ClientOperations(probe, 3, 1)
        // The owner changes while the read is in flight.
        probe.failRead = null
        val changed = checkRetainedProtocolReceipt(owner, requireNotNull(owner.receipt(key)), ops) {
            (current).also { current = false }
        }
        assertEquals(ProtocolReceiptCheck.OWNER_CHANGED, changed)
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
        // A reply that names another job proves nothing about this receipt.
        probe.present = setOf(removed)
        probe.answerHash = listed
        assertEquals(ProtocolReceiptCheck.READ_FAILED,
            checkRetainedProtocolReceipt(owner, requireNotNull(owner.receipt(key)), ops) { true })
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
        assertEquals(0, probe.writes)
    }

    @Test fun cancellationPropagatesAndLeavesTheReceiptUnresolved() {
        val owner = ProtocolOperationReceiptOwner()
        val key = unknownRemove(owner, removed)
        val probe = Probe().apply { failRead = CancellationException("left the screen") }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                checkRetainedProtocolReceipt(owner, requireNotNull(owner.receipt(key)),
                    ClientOperations(probe, 3, 1)) { true }
            }
        }
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
    }
}
