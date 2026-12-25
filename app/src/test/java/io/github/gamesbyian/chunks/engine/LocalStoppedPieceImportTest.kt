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

    @Test fun nativeImportWithPartialPeerAndLateCorruptReply() {
        DesktopLibtorrent.ensureLoaded()
        for (family in 1..3) ActivePiecePauseFixture.exercise(temp.newFolder(), family, contention = true)
    }

    @Test fun activeNativePiecePause() {
        DesktopLibtorrent.ensureLoaded()
        ActivePiecePauseFixture.run(temp)
    }

    @Test fun suggestionsMatchOnlyMissingHashesWithSourceCoverage() {
        DesktopLibtorrent.ensureLoaded()
        val bytes = ByteArray(65537).also { java.util.Random(44).nextBytes(it) }
        fun plan(name: String, payload: ByteArray, v2: Boolean, width: Int = 16384): StoppedPieceComparison {
            val file = temp.newFile(name).apply { writeBytes(payload) }
            val definition = TorrentBuilder().path(file).pieceSize(width)
                .flags(if (v2) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY).generate().entry().bencode()
            return requireNotNull(StoppedPieceComparison.review(definition, LocalResumeIdentity.read(TorrentInfo.bdecode(definition))))
        }
        val all = List(5) { true }
        val missing = listOf(false, true, true, true, false)
        for (v2 in listOf(false, true)) {
            val target = plan("wanted-$v2", bytes, v2)
            val source = plan("source-$v2", bytes, v2)
            val first = target.suggestedPieces(source, listOf(true, false, false, false, false), missing)
            val last = target.suggestedPieces(source, listOf(false, false, false, false, true), missing)
            val busyTail = requireNotNull(target.coverage(missing, listOf(first, first, last), last))
            assertEquals(16385, busyTail.matched)
            assertEquals(1L, busyTail.activeMatched)
            assertEquals(0, busyTail.gapCount)
            assertNull(target.coverage(all, listOf(first), null))
            assertNull(target.coverage(missing, listOf(java.util.BitSet().apply { set(5) }), null))
            val ranked = target.rank(List(33) { it to first } + listOf(33 to last))
            assertEquals(32, ranked.size)
            assertEquals(Triple(0, 16384L, 16384L), ranked.first())
            assertEquals(Triple(33, 1L, 1L), ranked[1])
            assertEquals(Triple(1, 16384L, 0L), ranked[2])
            assertEquals(16385, ranked.sumOf { it.third })
            val prefix = bytes.copyOf().apply { fill(0, 16384) }
            val suffix = bytes.copyOf().apply { fill(0, 0, lastIndex) }
            val prefixMap = listOf(true, false, false, false, false)
            val suffixMap = listOf(false, false, false, false, true)
            val lastSource = plan("last-$v2", bytes, !v2)
            val extraSource = plan("copy-$v2", bytes, v2)
            val confirmed = target.rank(listOf(
                0 to requireNotNull(target.donorMatches(source, prefix, prefixMap, missing) { false }),
                1 to requireNotNull(target.donorMatches(extraSource, prefix, prefixMap, missing) { false }),
                2 to requireNotNull(target.donorMatches(lastSource, suffix, suffixMap, missing) { false })))
            assertEquals(listOf(Triple(0, 16384L, 16384L), Triple(2, 1L, 1L), Triple(1, 16384L, 0L)), confirmed)
            assertEquals(16385, target.suggestedBytes(source, all, missing))
            assertEquals(1, target.suggestedBytes(source, listOf(false, true, true, true, true), missing))
            assertEquals(0, target.suggestedBytes(source, all, all))
            assertEquals(0, target.suggestedBytes(target, all, missing))
            assertEquals(0, target.suggestedBytes(source, all.drop(1), missing))
            assertEquals(0, target.suggestedBytes(plan("wrong-$v2", ByteArray(bytes.size), v2), all, missing))
            val reordered = bytes.copyOfRange(16384, 65536) + bytes.copyOfRange(0, 16384)
            assertEquals(16384, target.suggestedBytes(plan("shifted-$v2", reordered, v2), all.take(4), missing))
            val wide = plan("wide-$v2", bytes, v2, 32768)
            assertEquals(if (v2) 16384 else 0, target.suggestedBytes(wide, listOf(true, false, false), missing))
            assertEquals(1, target.suggestedBytes(wide, listOf(false, false, true), missing))
            assertEquals(0, target.suggestedBytes(plan("wrong-offset-$v2", bytes.copyOf(32768) + bytes.last(), v2, 32768),
                listOf(false, true), missing))
        }
    }

    @Test fun smallerV2PieceLayersFindShiftedWindowsOnlyWithCompleteCoverage() {
        DesktopLibtorrent.ensureLoaded()
        val data = ByteArray(131072).also { java.util.Random(83).nextBytes(it) }
        fun plan(name: String, payload: ByteArray, width: Int, pure: Boolean): StoppedPieceComparison {
            val file = temp.newFile(name).apply { writeBytes(payload) }
            val definition = TorrentBuilder().path(file).pieceSize(width).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            return requireNotNull(StoppedPieceComparison.review(definition, LocalResumeIdentity.read(TorrentInfo.bdecode(definition))))
        }
        val wanted = data.copyOfRange(65536, 131072) + ByteArray(65536)
        val missing = listOf(false, true)
        for (pure in listOf(true, false)) {
            val source = plan("donor-$pure", data, 16384, pure)
            val target = plan("wanted-$pure", wanted, 65536, !pure)
            val all = List(8) { true }
            assertEquals(65536, target.suggestedBytes(source, all, missing))
            for (gap in 4..7) assertEquals(0, target.suggestedBytes(source, List(8) { it != gap }, missing))
            val existing = ByteArray(wanted.size)
            val review = requireNotNull(target.compare(source, data, all, existing, missing) { false })
            assertEquals(mapOf(0 to 65536L), review.shiftedOffsets)
            assertArrayEquals(wanted, target.reconstruct(data, existing, missing, review) { false })
        }
    }

    @Test fun hybridAndV1SuggestionsUseSharedHashesInEitherDirection() {
        DesktopLibtorrent.ensureLoaded()
        val data = ByteArray(32768).also { java.util.Random(83).nextBytes(it) }
        fun plan(name: String, payload: ByteArray, hybrid: Boolean): StoppedPieceComparison {
            val file = temp.newFile(name).apply { writeBytes(payload) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (!hybrid) flags(TorrentBuilder.V1_ONLY)
            }.generate().entry().bencode()
            val id = LocalResumeIdentity.read(TorrentInfo.bdecode(bytes))
            assertEquals(hybrid, id.v2 != null)
            assertNotNull(id.v1)
            return requireNotNull(StoppedPieceComparison.review(bytes, id))
        }
        val hybrid = plan("mixed", data, true)
        val v1 = plan("legacy", data.copyOfRange(16384, 32768) + data.copyOfRange(0, 16384), false)
        val first = listOf(true, false)
        val second = listOf(false, true)
        assertEquals(16384, hybrid.suggestedBytes(v1, first, first))
        assertEquals(16384, v1.suggestedBytes(hybrid, second, second))
        assertEquals(0, v1.suggestedBytes(hybrid, first, second))
        assertNull(io.github.gamesbyian.chunks.rpc.HybridV1Piece(ByteArray(20), 1).unpaddedKey())
    }

    @Test fun shiftedWindowNeedsItsEntireSourcePieceAndTheReviewedDestinationHash() {
        DesktopLibtorrent.ensureLoaded()
        val file = temp.newFile("reordered.bin")
        fun plan(bytes: ByteArray, width: Int, v2: Boolean): StoppedPieceComparison {
            file.writeBytes(bytes)
            val definition = TorrentBuilder().path(file).pieceSize(width)
                .flags(if (v2) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY).generate().entry().bencode()
            return requireNotNull(StoppedPieceComparison.review(definition, LocalResumeIdentity.read(TorrentInfo.bdecode(definition))))
        }
        val bytes = ByteArray(131_072).also { java.util.Random(91).nextBytes(it) }
        val donor = plan(bytes, 65_536, true)
        val wanted = bytes.copyOfRange(65_536, 98_304) + bytes.copyOfRange(0, 32_768)
        val existing = wanted.copyOf().apply { fill(0, 0, 32_768) }
        val have = listOf(false, true)
        for (v2 in listOf(false, true)) {
            val target = plan(wanted, 32_768, v2)
            val all = listOf(true, true)
            assertEquals(java.util.BitSet().apply { set(0) }, target.donorMatches(donor, bytes, all, have) { false })
            assertNull(target.donorMatches(donor, bytes, all, have) { true })
            assertNull(target.donorMatches(donor, bytes, all, all) { false })
            val approved = requireNotNull(target.compare(donor, bytes, listOf(true, true), existing, have) { false })
            assertEquals(mapOf(0 to 65_536L), approved.shiftedOffsets)
            assertArrayEquals(wanted, target.reconstruct(bytes, existing, have, approved) { false })
            for (offset in listOf(-1L, 0L, 65_537L, 131_072L, Long.MAX_VALUE))
                assertNull(target.reconstruct(bytes, existing, have,
                    approved.copy(shiftedOffsets = mapOf(0 to offset))) { false })
            val broken = bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            // The requested bytes still match, but the rest of the donor's native piece changed.
            assertNull(target.donorMatches(donor, broken, all, have) { false })
            assertTrue(requireNotNull(target.donorMatches(donor, broken, listOf(true, false), have) { false }).isEmpty)
            assertNull(target.compare(donor, broken, listOf(true, true), existing, have) { false })
            val missing = requireNotNull(target.compare(donor, broken, listOf(true, false), existing, have) { false })
            assertTrue(missing.pieces.isEmpty())
            assertFalse(missing.recoverable)
        }
    }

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

    @Test fun shortOriginalNeverProvesAnUnreadablePieceOrAStagedReceipt() {
        DesktopLibtorrent.ensureLoaded()
        val payload = ByteArray(65536).also { java.util.Random(71).nextBytes(it) }
        val prefix = payload.copyOf(32769)
        val have = listOf(true, true, false, false)
        for (family in 1..3) {
            fun plan(name: String): StoppedPieceComparison {
                val file = temp.newFile("$name-$family").apply { writeBytes(payload) }
                val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
                    if (family == 1) flags(TorrentBuilder.V1_ONLY)
                    if (family == 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                return requireNotNull(StoppedPieceComparison.review(bytes, LocalResumeIdentity.read(TorrentInfo.bdecode(bytes))))
            }
            val source = plan("source")
            val target = plan("target")
            val all = List(4) { true }
            assertTrue(target.verifiedOriginalMap(prefix, have) { false })
            assertFalse(target.verifiedMap(prefix, have) { false })
            assertNull(target.stagedImage(prefix, have, have) { false })
            assertNull(target.compare(source, prefix, all, prefix, have) { false })
            assertNull(target.compare(source, payload, all, prefix.copyOf(32767), have) { false })
            assertNull(target.compare(source, payload, all, payload.copyOf(65537), have) { false })
            val none = List(4) { false }
            val empty = byteArrayOf()
            val insufficient = requireNotNull(target.compare(source, prefix, have, empty, none) { false })
            assertFalse(insufficient.recoverable)
            assertNull(target.reconstruct(prefix, empty, none, insufficient) { false })
            val whole = requireNotNull(target.compare(source, payload, all, empty, none) { false })
            assertArrayEquals(payload, target.reconstruct(payload, empty, none, whole) { false })
            assertNull(target.compare(source, payload, all, empty, have) { false })
            val proof = requireNotNull(target.compare(source, payload, all, prefix, have) { false })
            assertArrayEquals(payload, target.reconstruct(payload, prefix, have, proof) { false })
            assertNull(target.reconstruct(payload, prefix.copyOf(32767), have, proof) { false })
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
