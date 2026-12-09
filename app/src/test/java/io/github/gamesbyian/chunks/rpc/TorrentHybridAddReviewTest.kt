package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.LocalAddExecution
import io.github.gamesbyian.chunks.SharedTorrentDocument
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.TorrentIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Public Add review of BEP 52 metainfo (E1): a hybrid is reviewed with both
 * exact digests only after its v2 definition and v1 layout agree; v2-only is
 * refused honestly; the strict v1 [TorrentMetainfoReader.preview] used by every
 * remote submission boundary still refuses both; and the shared Local Add
 * executor registers a hybrid only through the verified path.
 */
class TorrentHybridAddReviewTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun hybridReviewCarriesBothVerifiedDigestsAndItsV1Layout() {
        val bytes = fixture("hybrid")
        val reviewed = TorrentMetainfoReader.reviewForAdd(bytes)
        assertEquals(HYBRID_V1, reviewed.infoHashV1)
        assertEquals(HYBRID_V2, reviewed.v2InfoHash)
        assertEquals(TorrentIdentity(HYBRID_V1, HYBRID_V2), reviewed.hybridIdentity())
        assertEquals(TorrentMetainfoReader.inspectV2(bytes).identity, reviewed.hybridIdentity())
        // The payload files reviewed for file choices are the definition's own, pads marked.
        val definition = TorrentMetainfoReader.inspectV2(bytes)
        assertEquals(definition.files.map { it.length }, reviewed.files.filterNot { it.padding }.map { it.sizeBytes })
        assertTrue(TorrentMetainfoReader.declaresV2(bytes))
        // Same bytes read through the shared Android document parser.
        val shared = SharedTorrentDocument.readStream(bytes.inputStream())
        assertEquals(reviewed, shared.preview)
    }

    @Test fun strictV1PreviewStillRefusesHybridAndV2ForEveryRemoteBoundary() {
        for (format in listOf("hybrid", "v2")) {
            val bytes = fixture(format)
            assertThrows(IllegalArgumentException::class.java) { TorrentMetainfoReader.preview(bytes) }
            assertThrows(IllegalArgumentException::class.java) { TorrentMetainfoReader.forNewRemoteAdd(bytes) }
            // Typed clients and rTorrent both construct this before any request.
            assertTrue(runCatching { ClientAddSource.TorrentFile(bytes) }.isFailure)
        }
    }

    @Test fun v2OnlyIsRefusedWithTheExplicitReason() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            TorrentMetainfoReader.reviewForAdd(fixture("v2"))
        }
        assertEquals(TorrentMetainfoReader.V2_ONLY_ADD_REFUSED, failure.message)
    }

    @Test fun v1ReviewIsUnchangedAndCarriesNoV2Identity() {
        val v1 = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("v1-review",
            listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), 3) { ByteArray(3).inputStream() }),
            trackerTiers = emptyList(), pieceLength = 16 * 1024)).torrent
        assertFalse(TorrentMetainfoReader.declaresV2(v1))
        val reviewed = TorrentMetainfoReader.reviewForAdd(v1)
        assertEquals(TorrentMetainfoReader.preview(v1), reviewed)
        assertNull(reviewed.v2InfoHash)
        assertNull(reviewed.hybridIdentity())
    }

    @Test fun inconsistentHybridLayoutIsRefusedByTheAddReview() {
        val bytes = fixture("hybrid")
        // Rename the v1 file entry only: the v2 tree no longer agrees with the v1 layout.
        val text = bytes.toString(Charsets.ISO_8859_1)
        val v1Entry = text.indexOf("4:pathl")
        assertTrue(v1Entry > 0)
        val nameAt = text.indexOf("5:a.bin", v1Entry)
        assertTrue(nameAt > 0)
        val mismatched = (text.substring(0, nameAt) + "5:z.bin" + text.substring(nameAt + 7))
            .toByteArray(Charsets.ISO_8859_1)
        assertThrows(RuntimeException::class.java) { TorrentMetainfoReader.reviewForAdd(mismatched) }
    }

    @Test fun theSharedExecutorRoutesHybridOnlyThroughVerifiedStorage() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val bytes = fixture("hybrid")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val place = temp.newFolder("place").canonicalFile
            // The shared executor routes the hybrid through the verified path; without
            // the durable verified store it is refused before any native registration.
            val executed = LocalAddExecution.torrent(engine, bytes, place, skipsRequested = false,
                reviewedSkips = { null }, startNow = true)
            assertTrue("${executed.added}", executed.added is LocalAddResult.Refused)
            assertNull(executed.start)
            assertTrue(engine.list().isEmpty())
            // v2-only never reaches the engine through the executor.
            val v2 = LocalAddExecution.torrent(engine, fixture("v2"), place, skipsRequested = false,
                reviewedSkips = { null }, startNow = false)
            assertTrue("${v2.added}", v2.added is LocalAddResult.Refused)
            assertTrue(engine.list().isEmpty())
            assertEquals(0, place.listFiles()?.size)
        }
    }

    private fun fixture(format: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/bep52/$format.torrent")).use { it.readBytes() }

    private companion object {
        const val HYBRID_V1 = "b70fcdad793557516af6ac2a212113772ef6d95e"
        const val HYBRID_V2 = "833747dc06519439e142a286baeade438898b2a13abce011308593a4c5a46a51"
    }
}
