package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalActiveImportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlyNativeWriterFillsFinalGapWithoutPeerCredit() {
        DesktopLibtorrent.ensureLoaded()
        val bytes = kotlin.random.Random(747).nextBytes(65536)
        val root = temp.newFolder()
        val file = root.resolve("active.bin").apply { writeBytes(bytes) }
        val meta = TorrentBuilder().path(file).pieceSize(32768).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val partial = bytes.copyOf().apply { fill(0, 0, 32768) }
        file.writeBytes(partial)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder())
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val row = (engine.addStopped(meta, root) as LocalAddResult.AddedStopped).status
            val key = row.infoHash
            val plan = requireNotNull(StoppedPieceComparison.review(meta, TorrentIdentity(key, null)))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(key).outcome)
            fun status() = requireNotNull(engine.status(key))
            var intents = 0
            fun attempt(review: LocalTransferStatus = status(), image: ByteArray = bytes, allowed: Boolean = true) =
                engine.importActivePieces(review, plan, listOf(0), { image.copyOfRange(it * 32768, (it + 1) * 32768) }, { allowed }) { intents++ }
            assertEquals(LocalCommandOutcome.REFUSED, attempt())
            assertEquals(LocalUploadOnlyOutcome.APPLIED, engine.setUploadOnly(key, true))
            val active = status()
            assertEquals(LocalCommandOutcome.REFUSED, attempt(active.copy(nativeReviewToken = "stale")))
            assertEquals(LocalCommandOutcome.REFUSED, attempt(image = partial))
            assertEquals(LocalCommandOutcome.REFUSED, attempt(allowed = false))
            assertEquals(LocalCommandOutcome.REFUSED,
                engine.importActivePieces(active, plan, listOf(0), { bytes.copyOfRange(it * 32768, (it + 1) * 32768) }, { true }, { index ->
                    assertFalse(Thread.holdsLock(engine))
                    assertEquals(0, index)
                    false
                }) { intents++ })
            assertEquals(0, intents)
            assertArrayEquals(partial, file.readBytes())
            assertEquals(LocalCommandOutcome.VERIFIED, attempt())
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(active.payloadDownloadedBytes, status().payloadDownloadedBytes)
            assertFalse(status().stopped)
            assertEquals(LocalCommandOutcome.REFUSED, attempt(active))
            assertEquals(1, intents)
        }
    }
}
