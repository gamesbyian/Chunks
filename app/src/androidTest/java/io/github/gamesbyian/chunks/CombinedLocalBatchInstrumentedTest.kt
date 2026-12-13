package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.CommandEvidence
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * Emulator evidence that combined-view Start/Stop drives the real native
 * engine under the shared local mutation fence, and that the fence then
 * blocks another local command until a post-command list is accepted.
 */
@RunWith(AndroidJUnit4::class)
class CombinedLocalBatchInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    // A removed checked Add still owns its backing path for the session. Each
    // case uses a different digest and must own an independent destination.
    private val work by lazy { Files.createTempDirectory(context.filesDir.toPath(), "combined-batch-").toFile() }
    private var fixture: Fixture? = null

    private class Fixture(val engine: LocalTorrentEngine, val key: UnifiedTransferKey) {
        fun live() = EnvironmentSnapshots.local(LocalInventoryFrame(engine.list(), stale = false),
            confirmed = true, locked = false, observedAtEpochMillis = 1)

        suspend fun change(start: Boolean) = runCombinedLifecycle(setOf(key), start, listOf(live()), null, null)
    }

    @After fun tearDown() {
        fixture?.let { owned ->
            assertTrue("Retire the Combined batch test registration", owned.engine.removeKeepingData(owned.key.infoHash))
            val fence = LocalMutationFence.revision
            val revision = fence.snapshot()
            val inventory = requireNotNull(owned.engine.completeIdentityInventory())
            assertFalse("Owned registration is absent from complete inventory", owned.key.infoHash in inventory)
            assertTrue("Accept the Combined batch test's post-command inventory", fence.acceptObservation(revision, inventory))
            assertFalse("The Combined batch test left its mutation fence blocked", fence.blocksMutations())
        }
        assertTrue("Remove the Combined batch fixture", work.deleteRecursively())
    }

    private fun register(seed: Long, hybrid: Boolean = false): Fixture {
        val root = File(work, "Combined fixture").apply { mkdirs() }
        val payload = File(root, "data.bin").apply {
            writeBytes(ByteArray(48_000).also { Random(seed).nextBytes(it) })
        }
        // The native builder defaults to hybrid. An unchecked Add can acquire its
        // durable second digest mid-test, invalidating an earlier v1-only selection.
        val torrent = TorrentBuilder().path(if (hybrid) payload else root).pieceSize(16 * 1024).apply {
            if (!hybrid) flags(TorrentBuilder.V1_ONLY)
        }.generate().entry().bencode()
        val engine = LocalEngineHolder.get(context)
        val key = if (hybrid) {
            val identity = requireNotNull(TorrentMetainfoReader.reviewForAdd(torrent).hybridIdentity())
            val added = engine.addStoppedChecked(torrent, root, identity)
            check(added is LocalAddResult.AddedStopped) { "Expected a checked hybrid registration" }
            check(added.status.verifiedV2Identity == identity)
            UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, identity)
        } else {
            val added = engine.addStopped(torrent, work) as LocalAddResult.AddedStopped
            UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, added.status.infoHash)
        }
        return Fixture(engine, key).also { fixture = it }
    }

    @Test fun startThenStopAreReadbackVerifiedAndFenceAwaitsFreshList() = runBlocking {
        val owned = register(seed = 578)
        val engine = owned.engine
        val hash = owned.key.infoHash
        val fence = LocalMutationFence.revision

        fun acceptFreshRead() = assertTrue(fence.acceptObservation(fence.snapshot(), engine.list()))

        // An earlier test in this process may have left the shared fence awaiting a read.
        fence.acceptObservation(fence.snapshot(), engine.list())
        assertFalse("fence must be free before this test", fence.blocksMutations())
        assertEquals(owned.key, owned.live().transfers.single { it.key.infoHash == hash }.key)
        val started = owned.change(start = true)
        assertEquals(CommandEvidence.VERIFIED, started.items.single().evidence)
        assertFalse(engine.status(hash)!!.stopped)
        // Until a list read after the command is accepted, no further local command may run.
        assertTrue(fence.blocksMutations())
        val blocked = owned.change(start = false)
        assertEquals("waiting for a fresh local list", blocked.items.single().reason)
        assertFalse(engine.status(hash)!!.stopped)

        acceptFreshRead()
        val stopped = owned.change(start = false)
        assertEquals(CommandEvidence.VERIFIED, stopped.items.single().evidence)
        assertTrue(engine.status(hash)!!.stopped)
        acceptFreshRead()
        assertFalse(fence.blocksMutations())
    }

    @Test fun capacityStartRevalidatesBothNativeDigestsAndTheSelectedGeneration() = runBlocking {
        val job = register(seed = 582, hybrid = true)
        val owner = ProtocolOperationReceiptOwner()
        val token = requireNotNull(job.engine.exactStatus(job.key.identity)).nativeReviewToken
        val hash = job.key.infoHash
        suspend fun start(key: UnifiedTransferKey, generation: String) =
            LocalCapacityStartReview(job.engine, hash, setOf(hash), { true }, { true }, mutableListOf(),
                owner, key, generation).start { null }
        val conflict = UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, job.key.identity.copy(v2 = "f".repeat(64)))
        assertEquals(LocalCommandOutcome.REFUSED, start(conflict, token))
        assertEquals(LocalCommandOutcome.REFUSED, start(job.key, "expired"))
        assertTrue(requireNotNull(job.engine.exactStatus(job.key.identity)).stopped)
        assertEquals(LocalCommandOutcome.VERIFIED, start(job.key, token))
        assertFalse(requireNotNull(job.engine.exactStatus(job.key.identity)).stopped)
        assertTrue(owner.checkable(EnvironmentSnapshots.LOCAL.value).isEmpty())
    }

    @Test fun interruptedHybridStartChecksTheExactLivePairWithoutReplaying() {
        val job = register(seed = 581, hybrid = true)
        val owner = ProtocolOperationReceiptOwner()
        val key = ProtocolOperationReceiptOwner.Key(job.key.environment.value, job.key.storedIdentity())
        val token = requireNotNull(job.engine.exactStatus(job.key.identity)).nativeReviewToken
        val ticket = requireNotNull(owner.begin(key, token, ProtocolOperationKind.START))
        assertTrue(owner.possibleWrite(ticket))
        owner.cancel(ticket)
        val legacy = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, job.key.infoHash)
        assertFalse(checkLocalStartReceipt(owner, ticket, legacy, token, job.engine) { true })
        assertFalse(checkLocalStartReceipt(owner, ticket, job.key, "stale", job.engine) { true })
        assertFalse(checkLocalStartReceipt(owner, ticket, job.key, token, job.engine) { false })
        assertTrue(owner.blocksWrite(key))
        assertTrue(checkLocalStartReceipt(owner, ticket, job.key, token, job.engine) { true })
        assertFalse(owner.blocksWrite(key))
        assertTrue(requireNotNull(job.engine.exactStatus(job.key.identity)).stopped)
    }

    @Test fun hybridCommandsRequireTheBoundPairAndRejectAnEarlierSingleDigestSelection() = runBlocking {
        val owned = register(seed = 580, hybrid = true)
        val fence = LocalMutationFence.revision
        fun refresh() = assertTrue(fence.acceptObservation(fence.snapshot(), owned.engine.list()))
        refresh()
        assertEquals(owned.key, owned.live().transfers.single { it.key.infoHash == owned.key.infoHash }.key)
        val stale = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, owned.key.infoHash)
        val refused = runCombinedLifecycle(setOf(stale), true, listOf(owned.live()), null, null)
        assertEquals(CommandEvidence.REFUSED, refused.items.single().evidence)
        assertTrue(requireNotNull(owned.engine.exactStatus(owned.key.identity)).stopped)
        refresh()
        assertEquals(CommandEvidence.VERIFIED, owned.change(true).items.single().evidence)
        assertFalse(requireNotNull(owned.engine.exactStatus(owned.key.identity)).stopped)
        assertTrue(fence.blocksMutations())
        assertEquals("waiting for a fresh local list", owned.change(false).items.single().reason)
        refresh()
        assertEquals(CommandEvidence.VERIFIED, owned.change(false).items.single().evidence)
        assertTrue(requireNotNull(owned.engine.exactStatus(owned.key.identity)).stopped)
        refresh()
        assertFalse(fence.blocksMutations())
    }

    @Test fun interruptedBeforeReadbackLeavesCleanupToTheOwningTest() = runBlocking {
        val owned = register(seed = 579)
        val fence = LocalMutationFence.revision
        assertTrue(fence.acceptObservation(fence.snapshot(), requireNotNull(owned.engine.completeIdentityInventory())))
        assertEquals(CommandEvidence.VERIFIED, owned.change(start = true).items.single().evidence)
        assertTrue("The command left a readback obligation for teardown", fence.blocksMutations())
        // Leave the obligation intact. The shared @After must remove the exact
        // registration and clear the latch through a complete native observation.
    }
}
