package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.int_string_map
import org.libtorrent4j.swig.libtorrent

/**
 * Pinned-dependency contract for a Chunks-reviewed per-file layout.
 *
 * libtorrent4j 2.1.0-39 accepts an exact index-to-relative-path map in
 * add_torrent_params and verifies the mapped bytes, but its own resume export
 * does not round-trip every such path. This test records that behaviour for
 * each layout class LocalRetainedFileMap supports, and proves that re-applying
 * the retained exact map, not the native export, restores a complete check.
 * A dependency upgrade that changes the export form or the declared-path report
 * fails here; re-review LocalRetainedFileMap.nativeExportForm deliberately then.
 */
class LocalNativeFileMapExportContractTest {
    @get:Rule val temp = TemporaryFolder()
    private val sessions = mutableListOf<SessionManager>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    @After fun stop() { sessions.forEach { runCatching { it.stop() } } }

    private fun session(): SessionManager = SessionManager().also { manager ->
        val settings = SettingsPack().listenInterfaces("127.0.0.1:0")
        settings.setEnableDht(false)
        settings.setEnableLsd(false)
        manager.start(SessionParams(settings))
        sessions += manager
    }

    private data class Case(val label: String, val mapped: String)

    private fun add(manager: SessionManager, info: TorrentInfo, place: File, map: Map<Int, String>): TorrentHandle {
        val params = AddTorrentParams().apply {
            setTorrentInfo(info)
            setSavePath(place.absolutePath)
            setFlags(flags.or_(TorrentFlags.PAUSED).and_(TorrentFlags.AUTO_MANAGED.inv()))
        }
        if (map.isNotEmpty()) params.swig().set_renamed_files(int_string_map().apply {
            map.forEach { (index, path) -> put(index, path) }
        })
        val error = error_code()
        val raw = manager.swig().add_torrent(params.swig(), error)
        assertEquals(0, error.value())
        return TorrentHandle(raw)
    }

    /** The engine's StoppedCheck order: recheck, stop when ready, resume; ends paused. */
    private fun checkedPpm(handle: TorrentHandle): Int {
        handle.forceRecheck()
        handle.setFlags(TorrentFlags.STOP_WHEN_READY)
        handle.resume()
        val deadline = System.nanoTime() + 30_000_000_000L
        Thread.sleep(200)
        while (System.nanoTime() < deadline) {
            val status = handle.status()
            val checking = status.state() == TorrentStatus.State.CHECKING_FILES ||
                status.state() == TorrentStatus.State.CHECKING_RESUME_DATA
            if (!checking && status.flags().and_(TorrentFlags.PAUSED).non_zero()) return status.progressPpm()
            Thread.sleep(50)
        }
        error("native check did not finish")
    }

    private fun exportedMap(handle: TorrentHandle): Map<Int, String> {
        val bytes = Vectors.byte_vector2bytes(libtorrent.write_resume_data_buf_ex(handle.swig().get_resume_data()))
        val error = error_code()
        val decoded = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(bytes), error)
        assertEquals(0, error.value())
        return decoded.get_renamed_files().entries.associate { (k, v) -> k as Int to v as String }
    }

    @Test fun exactRetainedMapRestoresEveryLayoutClassWhileNativeExportMayNot() {
        val cases = listOf(
            Case("inside torrent folder", "Series/renamed.bin"),
            Case("nested inside torrent folder", "Series/Nested/renamed.bin"),
            Case("beside torrent folder", "renamed-outside.bin"),
            Case("other folder in Place", "Elsewhere/renamed.bin")
        )
        val report = StringBuilder()
        for ((n, case) in cases.withIndex()) {
            val place = temp.newFolder("place-$n")
            val root = File(place, "Series").apply { check(mkdirs()) }
            val first = ByteArray(40_000) { (it * 7 + n).toByte() }
            val second = ByteArray(30_000) { (it * 13 + n).toByte() }
            File(root, "a-original.bin").writeBytes(first)
            File(root, "b-sibling.bin").writeBytes(second)
            val definition = TorrentBuilder().path(root).pieceSize(16 * 1024)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val info = TorrentInfo.bdecode(definition)
            // TorrentBuilder orders files by the filesystem's directory listing; find ours by name.
            val declared = "Series/a-original.bin"
            val index = (0 until info.files().numFiles()).single { info.files().filePath(it) == declared }
            val target = File(place, case.mapped).apply { parentFile.mkdirs() }
            Files.move(File(root, "a-original.bin").toPath(), target.toPath())
            // An unrelated same-size file at the declared name must not be read.
            File(root, "a-original.bin").writeBytes(ByteArray(first.size) { 0x55 })

            val reviewed = mapOf(index to case.mapped)
            val live = add(session(), info, place, reviewed)
            val livePpm = checkedPpm(live)
            val exported = exportedMap(live)
            val reported = live.torrentFile().files().filePath(index)

            val replay = add(session(), info, place, exported)
            val replayPpm = checkedPpm(replay)
            val retained = add(session(), info, place, reviewed)
            val retainedPpm = checkedPpm(retained)
            report.append("${case.label}: live=$livePpm exported=$exported reported=$reported " +
                "replay=$replayPpm retained=$retainedPpm\n")

            assertEquals(case.label, 1_000_000, livePpm)
            assertEquals(case.label, LocalRetainedFileMap.nativeExportForm(reviewed, "Series"), exported)
            assertEquals(case.label, declared, reported)
            assertEquals(case.label, 1_000_000, retainedPpm)
            assertTrue(case.label, File(root, "a-original.bin").readBytes().all { it == 0x55.toByte() })
            assertTrue(case.label, target.readBytes().contentEquals(first))
        }
        println("CHUNKS_NATIVE_FILE_MAP\n$report")
    }
}
