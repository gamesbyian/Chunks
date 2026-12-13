package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Aria2ProtocolProfileTest {
    private val kind = RemoteBackendKind.ARIA2
    private val hash = "1a".repeat(20)
    private val torrent = Aria2Rpc.Torrent(
        "1234567890abcdef", hash, "Fixture", "/fixture", Aria2Rpc.State.WAITING, false,
        100L, 25L, 0L, 0L, 0L, 2
    )
    private fun reader(rows: List<Aria2Rpc.Torrent>) = RemoteProtocolReadOnlyClient({
        RemoteProtocolReadOnlyClient.ProtocolResponse.Aria2(
            Aria2Rpc.Snapshot("1.37.0", rows, 1, rows.size + 1)
        )
    }, { 123L })

    @Test fun reconnectRetainsScopeAndPublishesOnlyReadOnlyTorrents() = runBlocking {
        val adapter = reader(listOf(torrent))
        val result = RemoteProtocolConnect.connect(kind, "https://box.example:6800", "unused",
            "fixture-secret", "", adapter)
        val config = result.configuration
        assertEquals("https://box.example:6800/jsonrpc", config.credentials.endpoint)
        assertEquals("", config.credentials.username)
        assertFalse(result.toString().contains("fixture-secret"))
        val transient = RemoteProtocolCombinedProfiles.transient(config, result.read, "Box", adapter)
        val saved = RememberedRemoteProtocolProfiles.Profile(transient.id, kind, "Box",
            config.credentials, null, 123L)
        val restored = RemoteProtocolCombinedProfiles.saved(listOf(saved), adapter).single()
        for (profile in listOf(transient, restored)) {
            assertNull(profile.operations)
            assertTrue(requireNotNull(profile.addOperations).invoke().client is Aria2Rpc.AddClient)
            val receipt = profile.inspect()
            val row = receipt.snapshot.transfers.single()
            assertEquals(transient.id, receipt.snapshot.environment.value)
            assertEquals(hash, row.key.infoHash)
            assertEquals(250_000, row.progressPpm)
            assertEquals(true, row.waitingToDownload)
            assertNull(row.started)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RemoteProtocolCombinedProfiles.saved(listOf(saved.copy(
                credentials = saved.credentials.copy(endpoint = "https://other.example/jsonrpc")
            )), adapter)
        }
        Unit
    }

    @Test fun rejectWrongPathPrincipalDaemonAndDuplicateTorrent() {
        val adapter = reader(listOf(torrent))
        val config = runBlocking {
            RemoteProtocolConnect.connect(kind, "https://box.example/", "", "fixture", "", adapter)
        }.configuration
        for (invalid in listOf(
            config.copy(credentials = config.credentials.copy(username = "not-an-account")),
            config.copy(credentials = config.credentials.copy(endpoint = "https://box.example/rpc")),
            config.copy(delugeDaemonHostId = "host")
        )) assertThrows(IllegalArgumentException::class.java) { runBlocking { adapter.inspect(invalid) } }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { reader(listOf(torrent, torrent.copy(gid = "b".repeat(16)))).inspect(config) }
        }
    }
}
