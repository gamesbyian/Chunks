package io.github.gamesbyian.chunks.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.*

/**
 * Pinned JNI capability witness only. Both jobs are unmanaged, stopped and exclusively
 * owned by the fixture. No user job is eligible for injection on this evidence alone.
 */
class LocalStoppedPieceImportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pureV2AndHybridComparisonsRequireActualMerkleEvidenceAcrossPieceWidths() {
        DesktopLibtorrent.ensureLoaded()
        val payload = ByteArray(65_537).also { java.util.Random(44).nextBytes(it) }
        val original = temp.newFile("episode.bin").apply { writeBytes(payload) }
        fun plan(width: Int, pure: Boolean): StoppedPieceComparison {
            val definition = TorrentBuilder().path(original).pieceSize(width).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val identity = LocalResumeIdentity.read(TorrentInfo.bdecode(definition))
            return requireNotNull(StoppedPieceComparison.review(definition, identity))
        }
        val first = payload.copyOf().apply { fill(0, 32_768, size) }
        val last = payload.copyOf().apply { fill(0, 0, 32_768) }
        for (source in listOf(plan(16_384, true), plan(16_384, false))) {
            val target = plan(32_768, true)
            fun compare() = target.compare(source, first, listOf(true, true, false, false, false),
                last, listOf(false, true, true)) { false }
            assertEquals(StoppedPieceComparison.Evidence(32_769, 32_768, 32_768, listOf(0)), compare())
            last[last.lastIndex] = (last.last().toInt() xor 1).toByte()
            assertNull(compare())
            last[last.lastIndex] = payload.last()
        }
    }

    @Test fun pausedComplementaryV1PiecesSurviveSessionCloseRecheckAndRealSeeding() {
        DesktopLibtorrent.ensureLoaded()
        StoppedPieceImportFixture.run(temp)
    }
}
