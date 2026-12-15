package io.github.gamesbyian.chunks.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.swig.*

class LocalRecoveryRecordTest {
    @get:Rule val temp = TemporaryFolder()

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
        fun decode(piece: Int, bit: Int, overlap: Boolean = false): LocalSavedBlocks? {
            val raw = org.libtorrent4j.AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btih:" + "ab".repeat(20)).swig()
            raw.set_have_pieces(bitfield(2, false).apply { if (overlap) set_bit(1) })
            raw.set_unfinished_pieces(int_bitfield_map().apply {
                put(0, bitfield(16, false).apply { set_bit(3); set_bit(11) })
                put(piece, bitfield(16, false).apply { set_bit(bit) })
            })
            val error = error_code()
            val decoded = libtorrent.read_resume_data_ex(libtorrent.write_resume_data_buf_ex(raw), error)
            assertEquals(0, error.value())
            return LocalSavedBlocks.read(decoded, length + 16385L, length, 2)
        }
        assertEquals(LocalSavedBlocks(2, 3, 18L), decode(1, 1))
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

    @Test fun equalTotalsCanConcealDifferentPieces() {
        val change = LocalPieceDifference.observe(4, { it < 2 }, { it == 0 || it == 3 })
        assertEquals(LocalPieceDifference(1, 1, listOf(1..1), listOf(3..3)), change)
        assertEquals(LocalPieceDifference(0, 2, emptyList(), listOf(0..0, 2..2)), LocalPieceDifference.observe(3, { it == 1 }, { true }))
        assertEquals(LocalPieceDifference(0, 0, emptyList(), emptyList()), LocalPieceDifference.observe(2, { false }, { false }))
        assertNull(LocalPieceDifference.observe(65537, { error("large map") }, { true }))
        assertNull(LocalPieceDifference.observe(0, { true }, { true }))
    }
}
