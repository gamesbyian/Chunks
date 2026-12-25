package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalResumeIdentity
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.TorrentIdentity
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import java.nio.file.Files

class LocalStoppedMergeReceiptTest {
    private val source = TorrentIdentity(null, "a".repeat(64))
    private val owner = TorrentIdentity("b".repeat(40), "c".repeat(64))
    private val digest = "d".repeat(64)
    private val full = "V1 ${source.encode()} ${owner.v1} 16384 65536 $digest"
    private val partial = "R2 ${source.encode()} ${owner.encode()} 16384 49152 $digest 101 16384"

    @Test fun onlyOrderedJournalPrefixesAndCanonicalOwnersAreAccepted() {
        fun read(vararg lines: String) = LocalStoppedMergeReceipt.parse(lines.toList())
        assertEquals(TorrentIdentity(owner.v1, null), requireNotNull(read(full)).target)
        val interrupted = requireNotNull(read(partial, "SWITCH"))
        assertEquals(owner, interrupted.target)
        assertEquals(source, interrupted.source)
        assertEquals(LocalStoppedMergeReceipt.Stage.SWITCH, interrupted.stage)
        assertEquals(16384, interrupted.remaining)
        assertEquals(LocalStoppedMergeReceipt.Stage.REFUSED, read(full, "SWITCH", "REFUSED")?.stage)
        assertEquals(LocalStoppedMergeReceipt.Stage.VERIFIED, read(partial, "SWITCH", "VERIFIED")?.stage)
        assertNull(read())
        assertNull(read(full, "VERIFIED"))
        assertNull(read(full, "REFUSED"))
        assertNull(read(full, "SWITCH", "SWITCH"))
        assertNull(read(full, "SWITCH", "REFUSED", "VERIFIED"))
        for (bad in listOf(partial.replace("101", "111"), partial.replace("101", "1?1"),
            partial.replace("49152", "32768"), partial.replace("16384", "-1"),
            partial.replace(owner.encode(), source.encode()), partial.replace(digest, "bad"),
            full.replace(source.encode(), "unknown"), full.replace("65536", "68719476737"))) {
            assertNull(read(bad, "SWITCH"))
        }
    }

    @Test fun completeGroupRequiresDistinctCanonicalOwnersAndAllPins() {
        val second = TorrentIdentity("e".repeat(40), null)
        val group = "G1 ${source.encode()}/${second.encode()} ${owner.encode()} 65536 65536 $digest:$digest:$digest"
        fun read(line: String) = LocalStoppedMergeReceipt.parse(listOf(line, "SWITCH"))
        assertEquals(listOf(source, second), requireNotNull(read(group)).sources)
        assertNull(read(group.replace(second.encode(), source.encode())))
        assertNull(read(group.replace(second.encode(), owner.encode())))
        assertNull(read(group.replace("/${second.encode()}", "")))
        assertNull(read(group.replace("G1", "V1")))
        assertNull(read(group.substringBeforeLast(":")))
    }

    @Test fun fullSizePartialGroupRetainsAllFourOwnersAndTheFinalGap() {
        val owners = listOf("1", "2", "3", "4").map { TorrentIdentity(it.repeat(40), it.repeat(64)) }
        val map = "1".repeat(511) + "0"
        val header = "G2 ${owners.joinToString("/") { it.encode() }} ${owner.encode()} 65536 8388608"
        val line = "$header $digest:$digest:$digest $map 16384"
        fun read(value: String) = LocalStoppedMergeReceipt.parse(listOf(value, "SWITCH"))
        val receipt = requireNotNull(read(line))
        assertEquals(owners, receipt.sources)
        assertEquals(map, receipt.bitmap?.joinToString("") { if (it) "1" else "0" })
        assertNull(read(line.replace("G2", "G1")))
        assertNull(read(line.replace(map, map + "0")))
        assertNull(read(line.replace("G2 ", "G2 ${source.encode()}/")))
    }

    @Test fun aPartialGroupPastTheFormerPieceLimitFitsOneJournalLine() {
        val owners = listOf("1", "2", "3", "4").map { TorrentIdentity(it.repeat(40), it.repeat(64)) }
        val pieces = List(StoppedPieceComparison.RECOVERY_PIECES - 1) { it % 3 != 0 }
        val map = StoppedPieceComparison.encodeMap(pieces)
        val line = "G2 ${owners.joinToString("/") { it.encode() }} ${owner.encode()} 65536 134217728 $digest:$digest:$digest $map 16384"
        assertTrue(line.length <= 4096)
        fun read(value: String) = LocalStoppedMergeReceipt.parse(listOf(value, "SWITCH"))
        assertEquals(pieces, requireNotNull(read(line)).bitmap)
        // Wrong count, a padding bit set, a missing digit, and a packed map that should have been plain.
        assertNull(read(line.replace("x8191:", "x8187:")))
        assertNull(read(line.replace(map, map.dropLast(1) + "f")))
        assertNull(read(line.replace(map, map.dropLast(1))))
        assertNull(read(line.replace(map, "x4:8")))
        for (size in listOf(1, 2048, 2049, 8192)) {
            val sample = List(size) { it % 5 == 0 }
            assertEquals(sample, StoppedPieceComparison.decodeMap(StoppedPieceComparison.encodeMap(sample)))
        }
    }

    @Test fun missingByteCountUsesExactShortTailLength() {
        DesktopLibtorrent.ensureLoaded()
        val file = Files.createTempFile("merge-tail", ".bin").toFile()
        try {
            file.writeBytes(ByteArray(65_539) { it.toByte() })
            val bytes = TorrentBuilder().path(file).pieceSize(32_768).generate().entry().bencode()
            val plan = requireNotNull(StoppedPieceComparison.review(bytes, LocalResumeIdentity.read(TorrentInfo.bdecode(bytes))))
            assertEquals(3L, plan.missingBytes(listOf(true, true, false)))
            assertEquals(32_768L, plan.missingBytes(listOf(true, false, true)))
            assertNull(plan.missingBytes(listOf(true, true)))
        } finally { check(file.delete()) }
    }
}
