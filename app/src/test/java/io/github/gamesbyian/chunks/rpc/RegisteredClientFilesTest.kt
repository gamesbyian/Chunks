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

    /** O185: names, field lists and sizes that public torrents really have, added stopped and read back by both clients. */
    @Test fun ordinaryUnicodeNamesAndLargeDefinitionsAreAddedAndConfirmed() = runBlocking {
        fun b(text: String) = text.toByteArray().let { "${it.size}:".toByteArray() + it }
        fun define(name: String, files: List<Pair<String, Long>>, extra: String = ""): ClientAddSource.TorrentFile {
            val out = java.io.ByteArrayOutputStream()
            fun put(vararg parts: Any) = parts.forEach { out.write(if (it is ByteArray) it else (it as String).toByteArray()) }
            put("d4:infod5:filesl")
            for ((path, size) in files) {
                put("d$extra", "6:lengthi${size}e4:pathl"); path.split('/').forEach { put(b(it)) }; put("ee")
            }
            val pieces = ByteArray(((files.sumOf { it.second } + 16383) / 16384 * 20).toInt()) { (it * 31 + name.hashCode()).toByte() }
            put("e4:name", b(name), "12:piece lengthi16384e6:pieces${pieces.size}:", pieces, "e8:url-listl22:http://127.0.0.1:2/f/xee")
            return ClientAddSource.TorrentFile(out.toByteArray())
        }
        val tag = System.nanoTime().toString()
        val sources = listOf(
            define("[Group] Ünïcødé 日本語 & It's, Vol. 1 [1080p] $tag", listOf("Привет.mkv" to 10L, "sub [1]/emoji 😀.srt" to 11L, "a:b?.txt" to 12L), "5:crc328:aabbccdd"),
            define("Many $tag", (1..1200).map { "disc ${it / 100}/file number %05d.flac".format(it) to 10L }),
            define("Large $tag", listOf("a.bin" to 16384L * 70_000, "b.bin" to 1L)))
        assertTrue(sources[2].sizeBytes > 1_048_576)
        val folded = define("x", listOf("é.mkv" to 1L, "e\u0301.mkv" to 1L))
        assertNull("two names that one server may keep as one", BiglyBtAddPlan.review(folded, "/data"))
        assertNull(BiglyBtAddPlan.review(define("x", listOf("a\"b" to 1L)), "/data"))
        val huge = define("Huge $tag", listOf("a.bin" to 16384L * 90_000, "b.bin" to 1L))
        assumeTrue("Needs real aria2 and BiglyBT", env("ARIA2_URL").isNotBlank() && env("BIGLYBT_URL").isNotBlank())
        val aria = Aria2Rpc(env("ARIA2_URL"), env("ARIA2_SECRET"))
        val bigly = BiglyBtRpc(RemoteCredentials(env("BIGLYBT_URL"), env("BIGLYBT_USER"), env("BIGLYBT_PASS")))
        for (source in sources) for (kind in listOf("aria2", "biglybt")) {
            val into = if (kind == "aria2") aria.AddClient("a") { true } else bigly.AddClient(null) { true }
            val folder = requireNotNull(into.session().defaultDownloadDirectory) + "/Größe [new]"
            val added = asOwner { ClientOperations(into, 20, 250).add(ClientAddRequest(source, folder, false)) }
            assertTrue("$kind ${source.preview.name.take(8)} $added", added is ClientOperationOutcome.Verified)
            asOwner {
                val job = if (kind == "aria2") aria.inspectForLifecycle().let { requireNotNull(RegisteredClientFiles.aria2(it, source.infoHash)) }
                    else bigly.transfers().let { requireNotNull(RegisteredClientFiles.biglyBt(bigly.Reports(it), source.infoHash)) }
                assertEquals(source.preview.files.size, job.read(5_000).size)
                job.operations().remove(source.infoHash, deleteData = false)
            }
        }
        // The fixture has aria2's own request limit of 2 MiB. Chunks says so and sends nothing.
        val refused = asOwner { ClientOperations(aria.AddClient("a") { true }).add(ClientAddRequest(huge, null, false)) }
        assertTrue("$refused", refused is ClientOperationOutcome.Refused && "rpc-max-request-size" in refused.reason)
        println("CHUNKS_NATIVE_ADD: unicode=true files=1200 metainfo=${sources[2].sizeBytes} clients=aria2,biglybt")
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
