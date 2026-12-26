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
        val show = define("Show", listOf("a.mkv" to 1L, "b.mkv" to 1L))
        // BiglyBT adds no second folder inside one that already has the job's name.
        assertEquals("/data/Show", BiglyBtAddPlan.review(show, "/data/Show")?.reportedFolder)
        assertEquals("/data/show/Show", BiglyBtAddPlan.review(show, "/data/show")?.reportedFolder)
        assertTrue(requireNotNull(BiglyBtAddPlan.review(show, "/data/Show")).overlaps("/data/Show/Extras"))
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

    /** O103: names and folders of a finished job on BiglyBT's own disk, which this test can read. */
    @Test fun realBiglyBtRenamesAndMovesAFinishedJobAndLeavesOtherFilesAlone() = runBlocking {
        assumeTrue("Needs a real BiglyBT on this disk", env("BIGLYBT_URL").isNotBlank())
        val bigly = BiglyBtRpc(RemoteCredentials(env("BIGLYBT_URL"), env("BIGLYBT_USER"), env("BIGLYBT_PASS")))
        val base = java.io.File(requireNotNull(bigly.AddClient(null) { true }.session().defaultDownloadDirectory))
        assumeTrue("BiglyBT writes elsewhere", base.isDirectory && base.canWrite())
        val tag = "chunks-names-" + System.nanoTime()
        val root = java.io.File(base, "$tag-folder").apply { mkdirs() }
        val bytes = listOf(ByteArray(20_000) { (it * 7).toByte() }, ByteArray(30_000) { (it * 13).toByte() })
        fun b(text: String) = "${text.toByteArray().size}:$text"
        val whole = bytes[0] + bytes[1]
        val pieces = (whole.indices step 16384).map { MessageDigest.getInstance("SHA-1").digest(whole.copyOfRange(it, minOf(it + 16384, whole.size))) }
            .reduce { a, c -> a + c }
        val source = ClientAddSource.TorrentFile(("d4:infod5:filesld6:lengthi20000e4:pathl5:a.mkveed6:lengthi30000e4:pathl3:sub5:b.binee" +
            "e4:name" + b(tag) + "12:piece lengthi16384e6:pieces${pieces.size}:").toByteArray() + pieces + "ee".toByteArray())
        val hash = source.infoHash
        suspend fun client() = bigly.transfers().let { BiglyBtLifecycleClient(bigly.Reports(it), it.jobs.single { job -> job.catalogIdentity?.v1 == hash }) }
        suspend fun rename(name: String, index: Int?): ClientOperationOutcome {
            val view = requireNotNull(client().folders())
            val files = view.files(hash)
            return asOwner { ClientOperations(view, 20, 250).rename(hash, files,
                listOf(ClientRename.named(index, if (index == null) files[0].path.substringBefore('/') else files[index].path, name))) }
        }
        try {
            val into = bigly.AddClient(null) { true }
            val added = asOwner { ClientOperations(into, 20, 250).add(ClientAddRequest(source, root.path, false)) }
            assertTrue("$added", added is ClientOperationOutcome.Verified)
            java.io.File(root, "$tag/sub").mkdirs()
            java.io.File(root, "$tag/a.mkv").writeBytes(bytes[0]); java.io.File(root, "$tag/sub/b.bin").writeBytes(bytes[1])
            asOwner { client().recheck(hash) }
            for (i in 0 until 40) { if (requireNotNull(client().folders()).files(hash).all { it.completedBytes == it.sizeBytes }) break; Thread.sleep(250) }
            java.io.File(root, "$tag/taken.mkv").writeText("keep")
            val taken = rename("taken.mkv", 0)
            assertTrue("$taken", taken is ClientOperationOutcome.Refused)
            val file = rename("Movie (2020).mkv", 0)
            assertTrue("$file", file is ClientOperationOutcome.Verified)
            java.io.File(root, "Other/sub").mkdirs(); java.io.File(root, "Other/sub/b.bin").writeText("keep")
            val folder = rename("Other", null)
            assertTrue("$folder", folder is ClientOperationOutcome.Refused)
            assertEquals("the title is put back", tag, bigly.transfers().jobs.single { it.catalogIdentity?.v1 == hash }.name)
            val named = rename("New name", null)
            assertTrue("$named", named is ClientOperationOutcome.Verified)
            val moved = asOwner { ClientOperations(requireNotNull(client().folders()), 20, 250).setLocation(hash, root.path + "/library", moveData = true) }
            assertTrue("$moved", moved is ClientOperationOutcome.Pending && "new folder" in moved.reason)
            assertTrue(java.io.File(root, "library/New name/Movie (2020).mkv").readBytes().contentEquals(bytes[0]))
            assertTrue(java.io.File(root, "library/New name/sub/b.bin").readBytes().contentEquals(bytes[1]))
            assertEquals("keep", java.io.File(root, "Other/sub/b.bin").readText())
            println("CHUNKS_BIGLYBT_NAMES: file=true folder=true move=true occupied_refused=true title_restored=true")
        } finally {
            runCatching { asOwner { client().remove(hash, deleteData = false) } }
            root.deleteRecursively()
        }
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
