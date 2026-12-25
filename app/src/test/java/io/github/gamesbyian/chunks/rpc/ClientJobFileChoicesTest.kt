package io.github.gamesbyian.chunks.rpc

import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O013: a job-only copy keeps the source's file choices, also into aria2 and BiglyBT. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientJobFileChoicesTest {
    /** A public v1 torrent of three files in one folder; nothing has to exist for a stopped job. */
    private fun definition(name: String): ByteArray {
        fun b(text: String) = "${text.toByteArray().size}:$text"
        fun file(length: Int, path: String) = "d6:lengthi${length}e4:pathl${b(path)}ee"
        val pieces = MessageDigest.getInstance("SHA-1").digest(name.toByteArray()).joinToString("") { (it.toInt() and 63 or 64).toChar().toString() }
        return ("d8:announce" + b("http://127.0.0.1:16969/announce") + "4:infod5:filesl" + file(4000, "a.mkv") +
            file(5000, "b.mkv") + file(700, "notes.txt") + "e4:name" + b(name) + "12:piece lengthi16384e6:pieces" + b(pieces) + "ee")
            .toByteArray(Charsets.ISO_8859_1)
    }
    private val source = ClientAddSource.TorrentFile(definition("choices"))
    private fun files(vararg levels: ClientFilePriority) = source.preview.files.mapIndexed { index, file ->
        ClientFile(index, file.path, file.sizeBytes, 0, levels[index])
    }
    private fun session(levels: Set<ClientFilePriority>, caps: Set<ClientCapability> = ClientCapability.entries.toSet()) =
        ClientSessionInfo(TorrentClientKind.QBITTORRENT, "1", "/d", caps, levels)

    @Test fun choicesFollowTheDefinitionAndWhatTheDestinationStores() {
        val all = ClientFilePriority.entries.toSet()
        val listed = files(ClientFilePriority.HIGH, ClientFilePriority.LOW, ClientFilePriority.SKIP)
        val full = JobFileChoices.plan(source, listed, true, session(all))
        assertEquals(mapOf(2 to source.preview.files[2].path), full.skipped)
        assertEquals(mapOf(0 to ClientFilePriority.HIGH, 1 to ClientFilePriority.LOW), full.levels.mapValues { it.value.priority })
        assertNull(full.note)
        val noLow = JobFileChoices.plan(source, listed, true, session(all - ClientFilePriority.LOW))
        assertEquals(setOf(0), noLow.levels.keys)
        assertTrue(noLow.note, noLow.note!!.contains("1 files") && !noLow.skipsLost)
        // A renamed file keeps its place; a different file list is never guessed.
        val renamed = listed.map { if (it.index == 2) it.copy(path = "other name.txt") else it }
        assertEquals(setOf(2), JobFileChoices.plan(source, renamed, true, session(all)).skipped.keys)
        val changed = listed.map { if (it.index == 2) it.copy(sizeBytes = 9) else it }
        assertTrue(JobFileChoices.plan(source, changed, true, session(all)).run { skipsLost && skipped.isEmpty() })
        val magnet = ClientAddSource.Magnet("magnet:?xt=urn:btih:" + source.infoHash)
        assertTrue(JobFileChoices.plan(magnet, listed, true, session(all)).run { skipsLost && note != null })
        assertTrue(JobFileChoices.plan(magnet, null, true, session(all)).skipsLost)
        // No metadata yet, or nothing chosen: there is nothing to lose.
        assertNull(JobFileChoices.plan(magnet, null, false, session(all)).note)
        val normal = files(ClientFilePriority.NORMAL, ClientFilePriority.NORMAL, ClientFilePriority.NORMAL)
        assertFalse(JobFileChoices.plan(magnet, normal, true, session(all)).run { skipsLost || note != null })
    }

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()
    private fun credentials(kind: String) = RemoteCredentials(env("${kind}_URL"), env("${kind}_USER"), env("${kind}_PASS"))
    private suspend fun <T> asOwner(block: suspend () -> T) =
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) { block() }

    private fun fresh() = ClientAddSource.TorrentFile(definition("Chunks copy " + System.nanoTime()))
    private fun qbittorrent() = QBittorrentClient(credentials("QBITTORRENT"))

    private suspend fun seeded(client: TorrentClient, file: ClientAddSource.TorrentFile, skipped: Boolean): ClientOperations {
        val operations = ClientOperations(client, 40, 500)
        val skips = if (skipped) mapOf(2 to file.preview.files[2].path) else emptyMap()
        val added = asOwner { operations.add(ClientAddRequest(file, null, false, skips)) }
        assertTrue("$added", added is ClientOperationOutcome.Verified)
        return operations
    }

    private suspend fun moved(from: ClientOperations, to: ClientOperations, hash: String, start: Boolean): ClientJobTransfer.CopyResult.Copied {
        val transfer = ClientJobTransfer(from, from.client, to, to.client, "from", "to")
        val copied = asOwner { transfer.copy(hash, null, start) }
        assertTrue("$copied", copied is ClientJobTransfer.CopyResult.Copied)
        val retired = asOwner { transfer.retireSource(hash, copied as ClientJobTransfer.CopyResult.Copied) }
        assertTrue("$retired", retired is ClientOperationOutcome.Verified)
        assertNull(from.client.torrent(hash))
        return copied as ClientJobTransfer.CopyResult.Copied
    }

    @Test fun aRealJobMovesIntoAria2WithItsSkippedFile() = runBlocking {
        assumeTrue("Needs real qBittorrent and aria2", env("QBITTORRENT_URL").isNotBlank() && env("ARIA2_URL").isNotBlank())
        val file = fresh()
        val from = seeded(qbittorrent(), file, skipped = true)
        val rpc = Aria2Rpc(env("ARIA2_URL"), env("ARIA2_SECRET"))
        assertNull("aria2 lists what it already holds", rpc.AddClient("a") { true }.torrent(file.infoHash))
        val copied = moved(from, ClientOperations(rpc.AddClient("a") { true }, 20, 250), file.infoHash, start = true)
        // aria2 kept the skipped file, so the job also starts there. A later visit finds the same job.
        assertNull(copied.note)
        assertEquals(ClientRunState.DOWNLOADING, rpc.AddClient("a") { true }.torrent(file.infoHash)?.runState)
        assertTrue(asOwner { rpc.inspectForLifecycle().operations(file.infoHash).setStarted(file.infoHash, false) } is ClientOperationOutcome.Verified)
        val held = rpc.inspectForLifecycle().operations(file.infoHash)
        assertEquals(listOf(true, true, false), held.files(file.infoHash).sortedBy { it.index }.map { it.priority != ClientFilePriority.SKIP })
        assertTrue(asOwner { held.remove(file.infoHash, deleteData = false) } is ClientOperationOutcome.Verified)
        println("CHUNKS_JOB_COPY: QBITTORRENT->ARIA2 choices=kept source=retired")
    }

    @Test fun aRealJobMovesIntoBiglyBtAndItsLinkMovesOut() = runBlocking {
        assumeTrue("Needs real qBittorrent, Transmission and BiglyBT", env("QBITTORRENT_URL").isNotBlank() &&
            env("TRANSMISSION_URL").isNotBlank() && env("BIGLYBT_URL").isNotBlank())
        val rpc = BiglyBtRpc(credentials("BIGLYBT"))
        fun target(instance: String) = ClientOperations(rpc.AddClient(instance) { true }, 20, 250)
        val file = fresh()
        val instance = requireNotNull(rpc.transfers().instance)
        val copied = moved(seeded(qbittorrent(), file, skipped = false), target(instance), file.infoHash, start = false)
        assertNull(copied.note)
        // Skipped files cannot go into BiglyBT, so the copy says so and stays stopped.
        val chosen = fresh()
        val lost = moved(seeded(qbittorrent(), chosen, skipped = true), target(instance), chosen.infoHash, start = true)
        assertTrue(lost.note, lost.note.orEmpty().contains("skipped files could not be copied"))
        val transmission = ClientOperations(TransmissionClient(credentials("TRANSMISSION")), 40, 500)
        for (hash in listOf(file.infoHash, chosen.infoHash)) {
            val now = rpc.transfers()
            val bigly = ClientOperations(BiglyBtLifecycleClient(rpc.Reports(now), now.jobs.single { it.catalogIdentity?.v1 == hash }), 20, 250)
            val out = moved(bigly, transmission, hash, start = false)
            assertFalse(out.viaMetainfo)
            assertNotNull(transmission.client.torrent(hash))
            assertTrue(asOwner { transmission.remove(hash, deleteData = false) } is ClientOperationOutcome.Verified)
        }
        println("CHUNKS_JOB_COPY: QBITTORRENT->BIGLYBT->TRANSMISSION copied=2 retired=4")
    }
}
