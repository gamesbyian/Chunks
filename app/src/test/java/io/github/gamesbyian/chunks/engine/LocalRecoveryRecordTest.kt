package io.github.gamesbyian.chunks.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.swig.*

class LocalRecoveryRecordTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun savedMapAcceptsOnlyItsDeclaredOrZeroPaddedByteWidth() {
        for (size in 1..25) {
            val padded = (size + 7) / 8 * 8
            for (width in 0..40) {
                assertEquals(width == size || width == padded, savedPieceWidth(size, width) { it < size })
            }
            for (stray in size until padded)
                assertEquals(false, savedPieceWidth(size, padded) { it == stray })
        }
    }

    @Test fun exactSavedRegistrationOnlyAcrossColdRestore() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFile("private-title.bin").apply { writeBytes(ByteArray(32769) { it.toByte() }) }
        val torrent = TorrentBuilder().path(source).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val state = temp.newFolder("state")
        val destination = temp.newFolder("payload")
        fun open() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = state)).also { it.start() }
        val prior = open().use { engine ->
            val row = (engine.addStopped(torrent, destination) as LocalAddResult.AddedStopped).status
            assertTrue(engine.saveResumeDataFor(row.infoHash))
            val owner = requireNotNull(engine.readVerifiedInfohashes(row.infoHash))
            assertNull(engine.recoveryRecord(owner.copy(nativeRegistration = "different")))
            val report = requireNotNull(engine.recoveryRecord(owner))
            assertEquals(3, report.totalPieces)
            assertEquals(LocalSavedBlocks(0, 0, 0L), report.partial)
            assertFalse(report.report().contains(source.name))
            assertFalse(report.report().contains(destination.path))
            assertTrue(requireNotNull(engine.status(row.infoHash)).stopped)
            owner
        }
        open().use { engine ->
            val owner = requireNotNull(engine.readVerifiedInfohashes(prior.identity.legacyLocator()))
            assertNotEquals(prior.nativeRegistration, owner.nativeRegistration)
            assertNull(engine.recoveryRecord(prior))
            assertEquals(3, requireNotNull(engine.recoveryRecord(owner)).totalPieces)
        }
    }

    @Test fun nativeResumeMasksUseNominalPieceWidthAndExcludeTailPadding() {
        DesktopLibtorrent.ensureLoaded()
        val length = 262144
        fun decode(piece: Int, bit: Int, overlap: Boolean = false, layout: LocalSharedPieces.Layout? = null): LocalSavedBlocks? {
            val raw = org.libtorrent4j.AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btih:" + "ab".repeat(20)).swig()
            raw.set_have_pieces(bitfield(2, false).apply { if (overlap) set_bit(1) })
            raw.set_unfinished_pieces(int_bitfield_map().apply {
                put(0, bitfield(16, false).apply { set_bit(3); set_bit(11) })
                put(piece, bitfield(16, false).apply { set_bit(bit) })
            })
            val error = error_code()
            val decoded = libtorrent.read_resume_data_ex(libtorrent.write_resume_data_buf_ex(raw), error)
            assertEquals(0, error.value())
            val have = decoded.get_have_pieces()
            try {
                return LocalSavedBlocks.read(decoded, have, length + 16385L, length, 2) { layout }
            } finally {
                have.delete()
                decoded.delete()
            }
        }
        assertEquals(LocalSavedBlocks(2, 3, 18L), decode(1, 1))
        // Block 3 spans a file boundary and padding. Block 11 is entirely padding.
        val layout = LocalSharedPieces.Layout(length.toLong(), 2,
            longArrayOf(0, 50000, 51000, 65536, 262144),
            longArrayOf(50000, 1000, 14536, 196608, 16385),
            booleanArrayOf(false, true, false, true, false))
        val report = requireNotNull(decode(1, 1, layout = layout)?.payload)
        assertTrue(report.contains("15385 bytes across 3 files"))
        assertTrue(report.contains("Index 0 · 848 bytes"))
        assertTrue(report.contains("Index 2 · 14536 bytes"))
        assertTrue(report.contains("Index 4 · 1 bytes"))
        assertFalse(report.contains("Index 3"))
        layout.fileOffsets[2]++
        assertNull(requireNotNull(decode(1, 1, layout = layout)).payload)
        assertNull(decode(1, 2))
        assertNull(decode(2, 0))
        assertNull(decode(1, 0, overlap = true))
    }

    @Test fun rangesRemainBoundedWithoutLosingCountsOrSplittingTheLastRun() {
        val change = requireNotNull(LocalPieceDifference.observe(65536,
            { it % 2 == 0 || it == 15 }, { it % 2 != 0 && it != 15 }))
        assertEquals(32769, change.savedOnly)
        assertEquals(32767, change.liveOnly)
        assertEquals(8, change.savedRanges.size)
        assertEquals(14..16, change.savedRanges.last())
        assertEquals(8, change.liveRanges.size)
        assertEquals(17..17, change.liveRanges.last())
        assertTrue(change.describe().contains("14–16 · 32759 more pieces"))
    }

    @Test fun aFullChangedRangeRetainsItsLastPieceAndMatchingMapsNeedNoFileLayout() {
        val count = LocalVerifiedPieceMap.MAX_PIECES
        val changed = requireNotNull(LocalPieceDifference.observe(count, { true }, { false }))
        assertEquals(count, changed.savedOnly)
        assertEquals(listOf(0 until count), changed.savedRanges)
        val matching = LocalPieceDifference.observe(count, { true }, { true }) {
            throw AssertionError("Matching piece maps need no file layout")
        }
        assertEquals(LocalPieceDifference(0, 0, emptyList(), emptyList()), matching)
    }

    @Test fun equalTotalsCanConcealDifferentPieces() {
        val change = LocalPieceDifference.observe(4, { it < 2 }, { it == 0 || it == 3 })
        assertEquals(LocalPieceDifference(1, 1, listOf(1..1), listOf(3..3)), change)
        assertEquals(LocalPieceDifference(0, 2, emptyList(), listOf(0..0, 2..2)), LocalPieceDifference.observe(3, { it == 1 }, { true }))
        assertEquals(LocalPieceDifference(0, 0, emptyList(), emptyList()), LocalPieceDifference.observe(2, { false }, { false }))
        assertNull(LocalPieceDifference.observe(LocalVerifiedPieceMap.MAX_PIECES + 1, { error("large map") }, { true }))
        assertNull(LocalPieceDifference.observe(0, { true }, { true }))
    }

    @Test fun differingPiecesSplitAcrossFilesAndExcludePaddingAndShortTailSlack() {
        val layout = LocalSharedPieces.Layout(16, 3, longArrayOf(0, 7, 17, 32),
            longArrayOf(7, 10, 15, 2), booleanArrayOf(false, false, true, false))
        val diff = requireNotNull(LocalPieceDifference.observe(3, { it == 0 }, { it > 0 }) { layout })
        val summary = requireNotNull(diff.affectedFiles)
        assertTrue(summary.contains("16 saved only · 3 current only"))
        assertTrue(summary.contains("Index 0 · 7 saved only · 0 current only"))
        assertTrue(summary.contains("Index 1 · 9 saved only · 1 current only"))
        assertFalse(summary.contains("Index 2"))
        assertTrue(summary.contains("Index 3 · 0 saved only · 2 current only"))
        val many = LocalSharedPieces.Layout(16, 1, LongArray(12) { it.toLong() }, LongArray(12) { 1 }, BooleanArray(12))
        val partial = requireNotNull(LocalPieceDifference.observe(1, { true }, { false }) { many })
        assertTrue(partial.describe().contains("4 more affected files"))
        many.fileOffsets[1] = 0
        assertNull(requireNotNull(LocalPieceDifference.observe(1, { true }, { false }) { many }).affectedFiles)
    }

    @Test fun nativeLayoutCountsTheFinalByteWithoutExposingFileNames() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFile("sensitive.bin").apply { writeBytes(ByteArray(32769)) }
        val meta = TorrentBuilder().path(source).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val info = org.libtorrent4j.TorrentInfo.bdecode(meta)
        val diff = requireNotNull(LocalPieceDifference.observe(3, { it == 2 }, { false }) {
            LocalNativePieceEvidence.fileLayout(info, 3)
        })
        assertTrue(diff.describe().contains("Index 0 · 1 saved only · 0 current only"))
        assertFalse(diff.describe().contains(source.name))
    }
}
