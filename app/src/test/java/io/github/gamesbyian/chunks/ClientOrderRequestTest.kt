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

    private fun episode(index: Int) =
        ClientFile(index, "Show/Show S01E0${index + 1}.mkv", 1_000, 0, ClientFilePriority.NORMAL)

    @Test fun theRequestWaitsForFilesThenBecomesAPolicyForThatClientOnly(): Unit = runBlocking {
        val store = FinishInOrderStore(context, FinishInOrderScopes.protocol("studio"))
        val other = FinishInOrderStore(context, FinishInOrderScopes.protocol("elsewhere"))
        val client = Magnet()
        val plan = suspend { planClientOrderRequests(ClientOperations(client), store, setOf(hash)) { true } }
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
        planClientOrderRequests(ClientOperations(Magnet()), store, emptySet()) { true }
        assertEquals(emptySet<String>(), store.clientOrderRequests())
        assertNull(store.get(hash))
    }
}
