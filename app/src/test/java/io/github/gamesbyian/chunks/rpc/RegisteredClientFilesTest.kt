package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.RegisteredClientFiles
import io.github.gamesbyian.chunks.SelectedFilePriority
import io.github.gamesbyian.chunks.SelectedFileSearch
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O202: one file search and one reviewed priority across real aria2 and BiglyBT jobs, which have no operations on their profile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RegisteredClientFilesTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()
    private suspend fun <T> asOwner(block: suspend () -> T) =
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) { block() }

    private fun torrent(name: String): ClientAddSource.TorrentFile {
        fun b(text: String) = "${text.toByteArray().size}:$text"
        fun file(length: Int, path: String) = "d6:lengthi${length}e4:pathl${b(path)}ee"
        val pieces = MessageDigest.getInstance("SHA-1").digest(name.toByteArray()).joinToString("") { (it.toInt() and 63 or 64).toChar().toString() }
        return ClientAddSource.TorrentFile(("d8:announce" + b("http://127.0.0.1:16969/announce") + "4:infod5:filesl" + file(4000, "a.mkv") +
            file(5000, "b.mkv") + file(700, "notes.txt") + "e4:name" + b(name) + "12:piece lengthi16384e6:pieces" + b(pieces) + "ee")
            .toByteArray(Charsets.ISO_8859_1))
    }

    @Test fun oneSearchFindsAndChangesFilesInRealAria2AndBiglyBtJobs() = runBlocking {
        assumeTrue("Needs real aria2 and BiglyBT", env("ARIA2_URL").isNotBlank() && env("BIGLYBT_URL").isNotBlank())
        val aria = Aria2Rpc(env("ARIA2_URL"), env("ARIA2_SECRET"))
        val bigly = BiglyBtRpc(RemoteCredentials(env("BIGLYBT_URL"), env("BIGLYBT_USER"), env("BIGLYBT_PASS")))
        val inAria = torrent("Chunks search " + System.nanoTime())
        val inBigly = torrent("Chunks search " + System.nanoTime())
        val folder = requireNotNull(aria.AddClient("a") { true }.session().defaultDownloadDirectory)
        val first = asOwner { ClientOperations(aria.AddClient("a") { true }, 20, 250).add(ClientAddRequest(inAria, folder, false)) }
        assertTrue("$first", first is ClientOperationOutcome.Verified)
        val into = bigly.AddClient(requireNotNull(bigly.transfers().instance)) { true }
        val second = asOwner { ClientOperations(into, 20, 250).add(ClientAddRequest(inBigly, into.session().defaultDownloadDirectory, false)) }
        assertTrue("$second", second is ClientOperationOutcome.Verified)
        suspend fun ariaFiles() = aria.inspectForLifecycle().let { requireNotNull(RegisteredClientFiles.aria2(it, inAria.infoHash)) }
        suspend fun biglyFiles() = bigly.transfers().let { requireNotNull(RegisteredClientFiles.biglyBt(bigly.Reports(it), inBigly.infoHash)) }
        val keys = listOf(UnifiedTransferKey.of(EnvironmentId("a".repeat(64)), inAria.infoHash),
            UnifiedTransferKey.of(EnvironmentId("b".repeat(64)), inBigly.infoHash))
        try {
            assertNull(RegisteredClientFiles.aria2(aria.inspectForLifecycle(), inBigly.infoHash))
            suspend fun find(): Pair<List<SelectedFileSearch.Match>, Map<UnifiedTransferKey, SelectedFilePriority.Writer>> {
                val files = keys.zip(listOf(ariaFiles(), biglyFiles())).toMap()
                val outcome = SelectedFileSearch.scan("mkv", files.map { (key, job) ->
                    SelectedFileSearch.Target(key, "client", "job", false, { job.read(SelectedFileSearch.MAX_FILES_PER_TRANSFER) }, { true }) }, { true })
                val result = (outcome as SelectedFileSearch.Outcome.Observed).result
                assertEquals("$result", false, result.hasCoverageGap)
                return result.matches to files.mapValues { (_, job) -> SelectedFilePriority.Writer("now", { true }, operations = job.operations) }
            }
            suspend fun change(priority: ClientFilePriority, pick: (SelectedFileSearch.Match) -> Boolean): Map<UnifiedTransferKey, SelectedFilePriority.State> {
                val (matches, writers) = find()
                val results = ArrayList<SelectedFilePriority.FileResult>()
                SelectedFilePriority.apply(matches.filter(pick), priority, writers, ProtocolOperationReceiptOwner()) { results += it }
                assertTrue("$results", results.isNotEmpty())
                return results.associate { it.match.key to it.state }
            }
            assertEquals(listOf(2, 2), keys.map { key -> find().first.count { it.key == key } })
            val changed = SelectedFilePriority.State.CHANGED
            assertEquals(keys.associateWith { changed }, change(ClientFilePriority.SKIP) { it.path.endsWith("b.mkv") })
            assertEquals(keys.associateWith { ClientFilePriority.SKIP }, find().first.filter { it.path.endsWith("b.mkv") }.associate { it.key to it.priority })
            // aria2 has no High. Its refusal does not hold back the other client.
            assertEquals(mapOf(keys[0] to SelectedFilePriority.State.REFUSED, keys[1] to changed),
                change(ClientFilePriority.HIGH) { it.path.endsWith("a.mkv") })
            assertEquals(keys.associateWith { changed }, change(ClientFilePriority.NORMAL) { it.path.endsWith("b.mkv") })
            println("CHUNKS_FILE_SEARCH: aria2=skip,normal biglybt=skip,high,normal mixed=true")
        } finally {
            asOwner { ariaFiles().operations().remove(inAria.infoHash, deleteData = false) }
            asOwner { biglyFiles().operations().remove(inBigly.infoHash, deleteData = false) }
        }
    }
}
