package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A server magnet's Finish in Order choice waits for the file list, per exact client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientOrderRequestTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hash = "cd".repeat(20)

    private class Magnet : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        var listed = emptyList<ClientFile>()
        override suspend fun files(hash: String) = listed
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private val row = io.github.gamesbyian.chunks.rpc.ClientTorrent(hash, "Show",
        io.github.gamesbyian.chunks.rpc.ClientRunState.STOPPED, 1_000, 0, 0, 0, "/downloads")

    private fun episode(index: Int) =
        ClientFile(index, "Show/Show S01E0${index + 1}.mkv", 1_000, 0, ClientFilePriority.NORMAL)

    @Test fun theRequestWaitsForFilesThenBecomesAPolicyForThatClientOnly(): Unit = runBlocking {
        val store = FinishInOrderStore(context, FinishInOrderScopes.protocol("studio"))
        val other = FinishInOrderStore(context, FinishInOrderScopes.protocol("elsewhere"))
        val client = Magnet()
        val plan = suspend { planClientOrderRequests(store, { true }) { protocolOrderJob(ClientOperations(client), listOf(row), it) } }
        assertTrue(store.requestClientOrder(hash.uppercase()))
        assertEquals(emptySet<String>(), other.clientOrderRequests())
        assertTrue(FinishInOrderStore.scheduledPolicies(context).mayHaveWork(FinishInOrderScopes.protocol("studio")))
        plan()
        assertNull(store.get(hash))
        assertEquals(setOf(hash), store.clientOrderRequests())
        client.listed = listOf(episode(0), episode(1))
        plan()
        assertNotNull(store.get(hash))
        assertEquals(emptySet<String>(), store.clientOrderRequests())
    }

    @Test fun aRemovedTransferDropsItsRequest(): Unit = runBlocking {
        val store = FinishInOrderStore(context, FinishInOrderScopes.protocol("studio"))
        assertTrue(store.requestClientOrder(hash))
        planClientOrderRequests(store, { true }) { protocolOrderJob(ClientOperations(Magnet()), emptyList(), it) }
        assertEquals(emptySet<String>(), store.clientOrderRequests())
        assertNull(store.get(hash))
    }

    @Test fun theScheduledTickSetsUpAWaitingRequest(): Unit = runBlocking {
        val scope = FinishInOrderScopes.protocol("ticked")
        val store = FinishInOrderStore(context, scope)
        val magnet = Magnet().apply { listed = listOf(episode(0), episode(1)) }
        val client = object : TorrentClient by magnet {
            override suspend fun session() = io.github.gamesbyian.chunks.rpc.ClientSessionInfo(TorrentClientKind.QBITTORRENT,
                "v5.1.0", null, setOf(io.github.gamesbyian.chunks.rpc.ClientCapability.FILE_PRIORITIES),
                filePriorities = setOf(ClientFilePriority.NORMAL, ClientFilePriority.HIGH))
            override suspend fun torrents() = listOf(row)
        }
        assertTrue(store.requestClientOrder(hash))
        tickProtocolRemotePolicies(context, "ticked", FinishInOrderStore.scheduledPolicies(context), { true },
            ProtocolOperationReceiptOwner()) { ClientOperations(client) }
        assertNotNull("the periodic tick turned the saved request into a policy", store.get(hash))
        assertEquals(emptySet<String>(), store.clientOrderRequests())
    }

    @Test fun filesWithoutAnOrderAreReportedInsteadOfDroppedSilently(): Unit = runBlocking {
        val store = FinishInOrderStore(context, FinishInOrderScopes.protocol("plain"))
        val client = Magnet().apply {
            listed = listOf(episode(0).copy(path = "Set/alpha.bin"), episode(1).copy(path = "Set/beta.bin"))
        }
        assertTrue(store.requestClientOrder(hash))
        planClientOrderRequests(store, { true }) { protocolOrderJob(ClientOperations(client), listOf(row), it) }
        assertNull(store.get(hash))
        assertEquals(emptySet<String>(), store.clientOrderRequests())
        assertTrue(store.unordered(hash))
        assertTrue(store.setUnordered(hash, false))
        assertTrue(!store.unordered(hash))
    }

    @Test fun anArrangedOrderBindsOnlyToTheReviewedFiles() {
        val layout = listOf(DeclaredAddFile(0, "Set/alpha.bin", 5), DeclaredAddFile(1, "Set/beta.bin", 7))
        val text = AddFinishOrder.encoded(io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode.FINISH_FIRST, listOf(1, 0))
        val arranged = requireNotNull(AddFinishOrder.decode(text, layout))
        assertNull("a skipped file leaves the order", AddFinishOrder.decode(text, layout, setOf(1)))
        fun file(index: Int, path: String, size: Long) =
            io.github.gamesbyian.chunks.engine.LocalTransferFile(index, path, size, 0, true)
        val same = AddFinishOrder.plan(listOf(file(0, "alpha.bin", 5), file(1, "Set/beta.bin", 7)), arranged)
        assertEquals(listOf(1, 0), same.policy?.order?.map { it.index })
        val other = AddFinishOrder.plan(listOf(file(0, "alpha.bin", 5), file(1, "beta.bin", 8)), arranged)
        assertNull(other.policy)
        assertNotNull(other.refusal)
    }

    @Test fun theOrderShownOnTheFormIsTheOneSetUpWhateverTheRootFolderIsCalled() {
        fun file(index: Int, path: String, size: Long) =
            io.github.gamesbyian.chunks.engine.LocalTransferFile(index, path, size, 0, true)
        val layout = listOf(DeclaredAddFile(0, "Set Extras/part 2.bin", 5), DeclaredAddFile(1, "Set Extras/part 1.bin", 7))
        val shown = requireNotNull(AddFinishOrder.shown(null, layout))
        val reported = layout.map { file(it.index, it.path, it.sizeBytes) } + file(2, "Set Extras/.pad/9", 4)
        assertEquals(listOf(1, 0), AddFinishOrder.plan(reported, shown).policy?.order?.map { it.index })
        // Without a reviewed list, padding never takes a place in the order.
        val found = AddFinishOrder.plan(listOf(file(0, "Set/part 2.bin", 5), file(1, "Set/.pad/1", 4),
            file(2, "Set/part 1.bin", 7)), null)
        assertEquals(listOf(2, 0), found.policy?.order?.map { it.index })
    }

    @Test fun reAddingAJobWhoseOrderHadFinishedSetsUpANewOne(): Unit = runBlocking {
        val store = FinishInOrderStore(context, FinishInOrderScopes.protocol("again"))
        val client = Magnet().apply { listed = listOf(episode(0), episode(1)) }
        suspend fun ask() {
            assertTrue(store.requestClientOrder(hash))
            planClientOrderRequests(store, { true }) { protocolOrderJob(ClientOperations(client), listOf(row), it) }
            assertEquals(emptySet<String>(), store.clientOrderRequests())
        }
        ask()
        val first = requireNotNull(store.get(hash))
        val finished = first.copy(lastApplied = mapOf(0 to 7), finished = true)
        assertTrue(store.save(hash, finished))
        ask()
        assertEquals("a finished order belonged to the earlier copy", first, store.get(hash))
        // An order that still has something to settle is never replaced.
        for (kept in listOf(first.copy(lastApplied = mapOf(0 to 7)), finished.copy(suspendedReason = "Paused"))) {
            assertTrue(store.save(hash, kept))
            ask()
            assertEquals(kept, store.get(hash))
        }
    }
}
