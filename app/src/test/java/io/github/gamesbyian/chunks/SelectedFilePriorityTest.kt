package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** O202 over the real Local engine: files found in several jobs, one reviewed change, per-file outcomes. */
class SelectedFilePriorityTest {
    @get:Rule val temp = TemporaryFolder()
    private val local = EnvironmentId("local-test")
    private var engine: LocalTorrentEngine? = null

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engine?.close() }

    private fun client(place: File): LocalTorrentClient {
        val live = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engine = it }
        return LocalTorrentClient({ live }, places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.canonicalPath
            override fun resolve(directory: String?) = if (directory == null) place.canonicalFile
                else LocalClientPlaces.within(listOf(place), directory)
        }, fence = LocalWriteFence.singleWriter)
    }

    private suspend fun add(client: TorrentClient, place: File, name: String): UnifiedTransferKey {
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf("one.mkv", "two.mkv", "notes.txt").map { file ->
                val bytes = (name + file).toByteArray().copyOf(40_000)
                TorrentMetainfoBuilder.Entry(listOf(file), bytes.size.toLong()) { bytes.inputStream() }
            }, pieceLength = 16 * 1024)) as TorrentMetainfoBuilder.Result
        val added = ClientOperations(client, 20, 50).add(ClientAddRequest(ClientAddSource.TorrentFile(built.torrent),
            File(place, name).apply { mkdirs() }.absolutePath, false))
        assertTrue("$added", added is ClientOperationOutcome.Verified)
        return UnifiedTransferKey.of(local, built.infoHashV1)
    }

    private suspend fun videos(client: TorrentClient, vararg keys: UnifiedTransferKey): List<SelectedFileSearch.Match> {
        val outcome = SelectedFileSearch.scan("", keys.map { key ->
            SelectedFileSearch.Target(key, "Device", key.infoHash.take(4), false,
                read = { client.searchFiles(key.infoHash, 100) }, authorized = { true })
        }, { true }, filters = SelectedFileSearch.Filters(extension = "mkv"))
        return (outcome as SelectedFileSearch.Outcome.Observed).result.matches
    }

    private suspend fun priorities(client: TorrentClient, key: UnifiedTransferKey) =
        client.files(key.infoHash).associate { it.path.substringAfterLast('/') to it.priority }

    @Test fun onlyTheChosenFilesChangeAndEachTransferKeepsItsOwnOutcome() = runBlocking {
        val place = temp.newFolder("place").canonicalFile
        val client = client(place)
        val first = add(client, place, "first")
        val stale = add(client, place, "stale")
        val typed = add(client, place, "typed")
        val lost = add(client, place, "lost")
        val files = videos(client, first, stale, typed, lost)
        assertEquals(8, files.size)
        // Someone else changes one reviewed file after the search.
        val moved = files.first { it.key == stale }
        assertTrue(ClientOperations(client, 20, 50).setFilePriorities(stale.infoHash,
            mapOf(moved.index to ClientFilePriority.HIGH)) is ClientOperationOutcome.Verified)

        val receipts = ProtocolOperationReceiptOwner()
        val normal = SelectedFilePriority.Writer("session", { true }) { ClientOperations(client, 20, 50) }
        var lostWrites = 0
        val dropping = object : TorrentClient by client {
            override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>,
                                                   validateSnapshot: (List<ClientFile>) -> Boolean) {
                lostWrites++
                throw ClientWriteUncertainException("lost")
            }
        }
        val writers = mapOf(first to normal, stale to normal,
            lost to SelectedFilePriority.Writer("session", { true }) { ClientOperations(dropping, 2, 10) })
        val results = ArrayList<SelectedFilePriority.FileResult>()
        SelectedFilePriority.apply(files, ClientFilePriority.SKIP, writers, receipts) { results += it }

        fun states(key: UnifiedTransferKey) = results.filter { it.match.key == key }.map { it.state }.distinct()
        assertEquals(files.size, results.size)
        assertEquals(listOf(SelectedFilePriority.State.CHANGED), states(first))
        assertEquals(listOf(SelectedFilePriority.State.REFUSED), states(stale))
        assertEquals(listOf(SelectedFilePriority.State.NOT_SENT), states(typed))
        assertEquals(listOf(SelectedFilePriority.State.UNKNOWN), states(lost))
        assertEquals(mapOf("one.mkv" to ClientFilePriority.SKIP, "two.mkv" to ClientFilePriority.SKIP,
            "notes.txt" to ClientFilePriority.NORMAL), priorities(client, first))
        assertFalse(ClientFilePriority.SKIP in priorities(client, stale).values)
        assertEquals(setOf(ClientFilePriority.NORMAL), priorities(client, typed).values.toSet())

        // The lost reply holds later commands for that exact job; it is never sent twice.
        fun key(of: UnifiedTransferKey) = ProtocolOperationReceiptOwner.Key(local.value, of.storedIdentity())
        assertTrue(receipts.blocksWrite(key(lost)))
        assertNull(receipts.receipt(key(first)))
        assertNull(receipts.receipt(key(stale)))
        results.clear()
        SelectedFilePriority.apply(files.filter { it.key == lost }, ClientFilePriority.SKIP, writers, receipts) { results += it }
        assertEquals(listOf(SelectedFilePriority.State.NOT_SENT), states(lost))
        assertEquals(1, lostWrites)
    }

    @Test fun aV2JobOnQBittorrentChangesOneFileAtATimeAndStopsAtTheFirstDoubt() = runBlocking {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("two", listOf("a.mkv", "b.mkv", "c.mkv").map { name ->
            TorrentMetainfoBuilder.Entry(listOf(name), 16384) { ByteArray(16384) { name[0].code.toByte() }.inputStream() }
        }, pieceLength = 16384), v2Only = true).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val locator = requireNotNull(id.v2).take(40)
        val job = QBittorrentReportedIdentity(locator, id, 42L, "/jobs")
        val claims = """"infohash_v1":"","infohash_v2":"${id.v2}","total_size":49152,"save_path":"/jobs""""
        for (scenario in listOf("ok", "lost", "running")) {
            val levels = intArrayOf(1, 1, 1)
            var writes = 0
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.3.1")
                        "app/preferences" -> ok("""{"queueing_enabled":false,"temp_path_enabled":false,
                            "incomplete_files_ext":false,"preallocate_all":false,"use_unwanted_folder":false}""")
                        "torrents/info" -> ok("""[{"hash":"$locator",$claims,"added_on":42,"size":49152,
                            "state":"${if (scenario == "running") "stalledDL" else "stoppedDL"}",
                            "content_path":"/jobs/two","download_path":"","completed":0,"downloaded":0}]""")
                        "torrents/properties" -> ok("""{$claims,"pieces_num":3,"piece_size":16384}""")
                        "torrents/export" -> ok("").copy(raw = bytes)
                        "torrents/files" -> ok(listOf("a", "b", "c").withIndex().joinToString(",", "[", "]") { (i, name) ->
                            """{"index":$i,"name":"two/$name.mkv","size":16384,"piece_range":[$i,$i],"progress":0.0,"priority":${levels[i]}}""" })
                        "torrents/filePrio" -> {
                            writes++
                            if (scenario == "lost" && writes == 2) throw java.io.IOException("lost")
                            val index = requireNotNull(call.body).decodeToString().substringAfter("id=").substringBefore('&').toInt()
                            levels[index] = 6
                            ok("")
                        }
                        else -> error("Unexpected request ${call.url.path}")
                    }
                })
            val key = UnifiedTransferKey.verified(EnvironmentId("ab".repeat(32)), id)
            val files = listOf("a", "b", "c").mapIndexed { i, name -> SelectedFileSearch.Match(key, "qB", "two", i,
                "two/$name.mkv", 16384, 0, 0, ClientFilePriority.NORMAL) }
            val results = ArrayList<SelectedFilePriority.FileResult>()
            SelectedFilePriority.apply(files, ClientFilePriority.HIGH, mapOf(key to SelectedFilePriority.Writer("s", { true },
                reported = job) { ClientOperations(client, 2, 10) }), ProtocolOperationReceiptOwner()) { results += it }
            val states = results.map { it.state }
            when (scenario) {
                "ok" -> assertEquals(List(3) { SelectedFilePriority.State.CHANGED }, states)
                "lost" -> assertEquals(listOf(SelectedFilePriority.State.CHANGED, SelectedFilePriority.State.UNKNOWN,
                    SelectedFilePriority.State.NOT_SENT), states)
                else -> assertEquals(listOf(SelectedFilePriority.State.REFUSED, SelectedFilePriority.State.NOT_SENT,
                    SelectedFilePriority.State.NOT_SENT), states)
            }
            assertEquals(mapOf("ok" to 3, "lost" to 2, "running" to 0)[scenario], writes)
        }
    }

    @Test fun revokedAuthorityAndStopSendNothing() = runBlocking {
        val place = temp.newFolder("place").canonicalFile
        val client = client(place)
        val job = add(client, place, "job")
        val files = videos(client, job)
        var opened = 0
        val revoked = mapOf(job to SelectedFilePriority.Writer("session", { false }) {
            opened++
            ClientOperations(client)
        })
        val results = ArrayList<SelectedFilePriority.FileResult>()
        SelectedFilePriority.apply(files, ClientFilePriority.HIGH, revoked, ProtocolOperationReceiptOwner()) { results += it }
        val allowed = mapOf(job to SelectedFilePriority.Writer("session", { true }) { opened++; ClientOperations(client) })
        SelectedFilePriority.apply(files, ClientFilePriority.HIGH, allowed, ProtocolOperationReceiptOwner(), { true }) { results += it }
        assertEquals(List(4) { SelectedFilePriority.State.NOT_SENT }, results.map { it.state })
        assertEquals(0, opened)
        assertEquals(setOf(ClientFilePriority.NORMAL), priorities(client, job).values.toSet())
    }
}
