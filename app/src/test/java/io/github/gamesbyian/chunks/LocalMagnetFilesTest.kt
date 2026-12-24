package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalMagnetFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlyTheInteractiveDraftAcceptsBoundedSelections() {
        val topic = "magnet:?xt=urn:btmh:1220" + "a".repeat(64)
        assertEquals((0..299).toSet(), LocalMagnetSelection.forPicker("299,0-298"))
        assertNull(LocalMagnetSelection.forPicker("0-299,310"))
        assertNull(LocalMagnetSelection.forPicker("1-3,0-2"))
        assertNull(LocalMagnetSelection.forPicker("00000"))
        assertTrue((LocalTorrentLink.forDraft("$topic&so=1,1") as TorrentLinkCheck.Problem).message.contains("overlapping"))
        val mirror = "&ws=https%3A%2F%2Fmirror.example%2Ffiles%2F"
        assertNull(LocalPeerDefinition.forLocalReview(topic + mirror))
        assertNull(LocalPeerDefinition.forLocalDraft(topic + mirror + mirror))
        for (bad in listOf("ftp://example.org/", "http://user:pass@example.org/", "http://example.org:0/",
            "https://example.org/%23fragment", "https://example.org/%0A", "https://example.org:66666/"))
            assertNull(LocalPeerDefinition.forLocalDraft("$topic&ws=$bad"))
        assertNull(LocalPeerDefinition.parse("$topic&so=1"))
        assertNull(LocalPeerDefinition.forLocalReview("$topic&so=1"))
        // Named peers are kept as exact addresses, and a name is never looked up or silently dropped.
        assertEquals(listOf("203.0.113.9" to 51413, "2001:db8:0:0:0:0:0:7" to 6881),
            LocalPeerDefinition.forLocalDraft("$topic&x.pe=203.0.113.9:51413&x.pe=%5B2001%3Adb8%3A%3A7%5D%3A6881")
                ?.namedPeers?.map { it.address.hostAddress to it.port })
        for (bad in listOf("host.example:1", "203.0.113.9", "203.0.113.9:0", "203.0.113.9:70000", "0.0.0.0:1", "tcp://203.0.113.9:1"))
            assertNull(bad, LocalPeerDefinition.forLocalDraft("$topic&x.pe=$bad"))
        assertNull(LocalPeerDefinition.forLocalReview("$topic&x.pe=203.0.113.9:51413"))
        assertEquals(emptyList<Any>(), LocalPeerDefinition.forLocalDraft(
            "$topic&tr=https%3A%2F%2Ftracker.example%2Fa&x.pe=203.0.113.9:51413")?.lookupVia(0)?.namedPeers)
        for (value in listOf("", "-1", "2-1", "0-300", "0,0", "1-3,3", "0&so=2", "0&x.pe=host", "0+2"))
            assertNull(LocalPeerDefinition.forLocalDraft("$topic&so=$value"))
        assertEquals(setOf(0, 2, 3, 4), LocalPeerDefinition.forLocalDraft("$topic&so=0%2C2-4")?.selected)
    }

    @Test fun exactSourceSelectionStaysInTheInteractiveLocalDraft() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("set")
        for (i in 0..2) File(root, "$i.bin").writeBytes(ByteArray(32769) { (i + it).toByte() })
        val bytes = TorrentBuilder().path(root).pieceSize(16384).flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
        val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
        val topic = TorrentIdentityHandoff.topics(preview.identity)
        val source = "$topic&xs=https%3A%2F%2Fexample.org%2Fa.torrent%3Fkey%3DSECRET"
        val files = requireNotNull(AddFileChoices.declared(bytes))
        val middle = files[1].index
        fun link(index: Int) = LocalTorrentLink.forDraft("$source&so=$index") as TorrentLinkCheck.Fetchable
        fun review(link: TorrentLinkCheck.Fetchable) = LocalTorrentLink.fetchForDraft(link) {
            TorrentLinkResult.Fetched(bytes, preview, it.display)
        }
        assertTrue(LocalTorrentLink.inspect("$source&so=$middle") is TorrentLinkCheck.Problem)
        assertTrue(LocalTorrentLink.forDraft("$source&so=$middle&so=0") is TorrentLinkCheck.Problem)
        assertNotEquals(link(middle), link(files.first().index))
        assertFalse(link(middle).toString().contains("SECRET"))
        assertTrue(review(link(middle).copy(expectedV2 = "0".repeat(64))) is TorrentLinkResult.Refused)
        val pad = (0..files.last().index).first { index -> files.none { it.index == index } }
        assertTrue(review(link(pad)) is TorrentLinkResult.Refused)
        assertTrue(review(link(9999)) is TorrentLinkResult.Refused)
        val draft = review(link(middle)) as TorrentLinkResult.Fetched
        assertEquals(files.map { it.index }.toSet() - middle, requireNotNull(draft.proposedFiles).skipped)
    }

    @Test fun sparseAddEditsKeepAllLaterDefaultsInTheCheckpoint() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val expected = mutableMapOf<String, List<Int>>()
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            for (version in 1..3) for (skip in listOf(true, false)) {
                val root = temp.newFolder("src-$version-$skip")
                for (i in 0..2) File(root, "$i.bin").writeBytes(ByteArray(32769) { (i + it).toByte() })
                val bytes = TorrentBuilder().path(root).pieceSize(16384).apply {
                    if (version == 1) flags(TorrentBuilder.V1_ONLY)
                    if (version == 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val id = TorrentMetainfoReader.reviewLocalFile(bytes).identity
                var policy = false
                val result = LocalAddExecution.torrent(engine, bytes, temp.newFolder("dest-$version-$skip"),
                    skip, { listOf(it.first()) }, false, beforeStart = { policy = true }, reviewedFileIdentity = id,
                    reviewedPriorities = if (skip) null else { files -> mapOf(files.first().index to 7) })
                assertEquals("version=$version skip=$skip", LocalFileBatchOutcome.VERIFIED,
                    if (skip) result.skipOutcome else result.priorityOutcome)
                assertTrue(policy)
                val hash = id.legacyLocator()
                expected[hash] = listOf(if (skip) 0 else 7, 4, 4)
                val row = (result.added as LocalAddResult.AddedStopped).status
                val files = requireNotNull(engine.files(hash))
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.applyAddedPriorities(row, files,
                    mapOf(files[1].index to 1, 999 to 7)))
                assertEquals(expected[hash], engine.files(hash)?.map { it.priority })
            }
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            assertEquals(6, cold.list().size)
            for ((hash, values) in expected) {
                assertTrue(requireNotNull(cold.status(hash)).stopped)
                assertEquals(values, cold.files(hash)?.map { it.priority })
            }
        }
    }

    @Test fun documentReviewUsesNativeIndicesAndRegistersOnlyTheReviewedChoices() = verifyDocument(false)

    @Test fun offlineLayerRepairPreservesNativeSelectionsAndColdIdentity() = verifyDocument(true)

    private fun verifyDocument(repair: Boolean) = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            for (pure in listOf(true, false)) {
                val root = temp.newFolder("source-$pure")
                for (i in 0..2) File(root, "$i.bin").writeBytes(ByteArray(32769) { (i + it).toByte() })
                val bytes = TorrentBuilder().path(root).pieceSize(16384).apply {
                    if (pure) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val identity = TorrentMetainfoReader.inspectV2(bytes).identity
                val topic = TorrentIdentityHandoff.topics(identity)
                val files = requireNotNull(AddFileChoices.declared(bytes))
                val wanted = files[1].index
                val input = TorrentMetainfoReader.layerInput(bytes)
                val missing = "d4:info".toByteArray() + input.raw + "e".toByteArray()
                val copies = (0..2).map<Int, PieceBytes> { PieceBytes.Memory(File(root, "$it.bin").readBytes()) }
                if (repair) {
                    val request = requireNotNull(LocalPeerDefinition.forLocalDraft(topic))
                    assertNull(request.matchDocument(missing))
                    assertNull(request.matchDocument(missing, copies.drop(1)))
                    assertNull(request.matchDocument(missing, copies + copies.first()))
                    assertNull(request.matchDocument(missing, copies.dropLast(1) + PieceBytes.Memory(ByteArray(32769))))
                    val other = requireNotNull(LocalPeerDefinition.forLocalDraft("magnet:?xt=urn:btmh:1220" + "c".repeat(64)))
                    assertNull(other.matchDocument(missing, copies))
                    val fileRoot = requireNotNull(TorrentMetainfoReader.inspectV2(bytes).files.first().piecesRoot)
                    val layer = input.layers.getValue(fileRoot)
                    fun oneLayer(value: ByteArray) = "d4:info".toByteArray() + input.raw +
                        "12:piece layersd32:".toByteArray() + fileRoot.hexToByteArray() +
                        "${value.size}:".toByteArray() + value + "ee".toByteArray()
                    assertNull(request.matchDocument(oneLayer(ByteArray(layer.size)), copies))
                    val partial = oneLayer(layer)
                    val pristine = partial.copyOf()
                    val filled = requireNotNull(request.matchDocument(partial, copies.drop(1)))
                    assertArrayEquals(pristine, partial)
                    assertEquals(identity, TorrentMetainfoReader.inspectV2(filled).identity)
                    assertArrayEquals(input.raw, TorrentMetainfoReader.layerInput(filled).raw)
                    assertTrue(engine.list().isEmpty() || engine.list().none { it.infoHash == identity.legacyLocator() })
                }
                fun draft(index: Int): PendingLocalAdd? {
                    val mirrors = "&ws=https%3A%2F%2Fmirror.example%2Ffiles%2F&ws=https%3A%2F%2Fsecond.example%2F"
                    val proposal = requireNotNull(LocalPeerDefinition.forLocalDraft("$topic&so=$index$mirrors"))
                    assertEquals(listOf("mirror.example", "second.example"), proposal.mirrorHosts)
                    val lookup = requireNotNull(proposal.reviewedParameters(engine))
                    assertEquals(0, lookup.swig().url_seeds.size)
                    val definition = requireNotNull(if (repair) proposal.matchDocument(missing, copies.reversed())
                        else proposal.matchDocument(bytes))
                    return proposal.prepareDraft(definition)
                }
                assertNull(draft(9999))
                val padding = (0..files.last().index).first { index -> files.none { it.index == index } }
                assertNull(draft(padding))
                val review = requireNotNull(draft(wanted))
                assertEquals(identity, review.preview.identity)
                val selection = requireNotNull(review.proposedFiles)
                val skipped = selection.files.filter { it.index in selection.skipped }.associate { it.index to it.path }
                assertEquals(2, skipped.size)
                val place = temp.newFolder("target-$pure")
                val result = LocalAddExecution.torrent(engine, review.bytes, place, true,
                    { AddFileChoices.reviewedSkips(it, skipped) }, false, reviewedFileIdentity = identity,
                    reviewedPriorities = { mapOf(wanted to 7) })
                assertEquals(LocalFileBatchOutcome.VERIFIED, result.priorityOutcome)
                assertTrue(result.added is LocalAddResult.AddedStopped)
                assertEquals(LocalFileBatchOutcome.VERIFIED, result.skipOutcome)
                assertTrue(requireNotNull(engine.exactStatus(identity)).stopped)
                assertEquals(listOf(wanted), requireNotNull(engine.files(identity.legacyLocator()))
                    .filter { it.wanted }.map { it.index })
                assertTrue(place.listFiles().orEmpty().none { it.isFile && it.length() > 0L })
            }
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            assertEquals(2, cold.list().size)
            for (row in cold.list()) {
                assertTrue(row.stopped)
                assertNotNull(row.verifiedV2Identity)
                assertEquals(setOf("mirror.example", "second.example"),
                    requireNotNull(cold.webSeedView(row.infoHash)).seeds.map { it.second }.toSet())
                assertEquals(listOf(0, 7, 0), requireNotNull(cold.files(row.infoHash)).map { it.priority })
            }
        }
    }
}
