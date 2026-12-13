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
            val missing = ByteArray(payload.size)
            val none = List(3) { false }
            val incomplete = requireNotNull(target.compare(source, first, listOf(true, true, false, false, false),
                missing, none) { false })
            assertEquals(32_768, incomplete.compatible)
            assertFalse(incomplete.recoverable)
            assertNull(target.reconstruct(first, missing, none, incomplete) { false })
            val whole = requireNotNull(target.compare(source, payload, List(5) { true }, missing, none) { false })
            assertTrue(whole.recoverable)
            assertArrayEquals(payload, target.reconstruct(payload, missing, none, whole) { false })
            assertNull(target.reconstruct(payload, missing, none, whole.copy(pieces = listOf(0, 1))) { false })
            last[last.lastIndex] = (last.last().toInt() xor 1).toByte()
            assertNull(compare())
            last[last.lastIndex] = payload.last()
        }
    }

    @Test fun partialCopyRejectsZeroFillThatWouldManufactureAValidPieceAndStaleMaps() {
        DesktopLibtorrent.ensureLoaded()
        val file = temp.newFile("partial.bin")
        val payload = ByteArray(65_537).also { java.util.Random(75).nextBytes(it) }
        fun plan(width: Int): StoppedPieceComparison {
            val definition = TorrentBuilder().path(file).pieceSize(width)
                .flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
            return requireNotNull(StoppedPieceComparison.review(definition,
                LocalResumeIdentity.read(TorrentInfo.bdecode(definition))))
        }
        for (zeroMiddle in listOf(false, true)) {
            if (zeroMiddle) payload.fill(0, 32_768, 65_536)
            file.writeBytes(payload)
            val source = plan(16_384)
            val target = plan(32_768)
            val first = payload.copyOf().apply { fill(7, 32_768, size) }
            val last = payload.copyOf().apply { fill(2, 0, 65_536) }
            val have = listOf(false, false, true)
            val evidence = requireNotNull(target.compare(source, first, listOf(true, true, false, false, false),
                last, have) { false })
            assertEquals(StoppedPieceComparison.Evidence(1, 65_536, 32_768, listOf(0)), evidence)
            val result = target.reconstruct(first, last, have, evidence) { false }
            if (zeroMiddle) assertNull(result)
            else assertArrayEquals(payload.copyOf().apply { fill(0, 32_768, 65_536) }, result)
            assertNull(target.reconstruct(first, last, have, evidence.copy(pieces = listOf(0, 0))) { false })
            assertNull(target.reconstruct(first, last, have, evidence) { true })
            first[1] = (first[1].toInt() xor 1).toByte()
            assertNull(target.reconstruct(first, last, have, evidence) { false })
        }
    }

    @Test fun pausedComplementaryV1PiecesSurviveSessionCloseRecheckAndRealSeeding() {
        DesktopLibtorrent.ensureLoaded()
        StoppedPieceImportFixture.run(temp)
    }
}
