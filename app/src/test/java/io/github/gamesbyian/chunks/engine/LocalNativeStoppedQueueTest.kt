package io.github.gamesbyian.chunks.engine

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.torrent_flags_t

/** Probe the pinned Local JNI queue before admitting any UI command to it. */
class LocalNativeStoppedQueueTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pausedUnmanagedJobsHavePositionAndAllFourMovesPreserveBystanders() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("metainfo-source")
        val payload = temp.newFolder("downloads")
        val sentinel = File(payload, "unrelated.bin").apply { writeText("unchanged synthetic bytes") }
        val canary = sentinel.readBytes()
        val session = SessionManager(false)
        val settings = SettingsPack().listenInterfaces("127.0.0.1:0")
        settings.setEnableDht(false)
        settings.setEnableLsd(false)
        session.start(SessionParams(settings))
        try {
            val handles = (1..3).map { index ->
                val fixture = File(source, "disposable-$index.bin").apply {
                    writeBytes(ByteArray(16_801 + index) { index.toByte() })
                }
                val torrent = TorrentBuilder().path(fixture).pieceSize(16_384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                val params = AddTorrentParams().apply {
                    setTorrentInfo(TorrentInfo.bdecode(torrent))
                    setSavePath(payload.absolutePath)
                    setFlags(torrent_flags_t().or_(TorrentFlags.PAUSED).or_(TorrentFlags.DUPLICATE_IS_ERROR))
                }
                val error = error_code()
                val raw = session.swig().add_torrent(params.swig(), error)
                assertEquals(0, error.value())
                assertTrue(raw.is_valid)
                TorrentHandle(raw)
            }
            val identities = handles.map { it.torrentFile().infoHash().toHex() }
            assertEquals(3, identities.toSet().size)

            fun observe(expected: List<Int>) {
                val deadline = System.nanoTime() + 5_000_000_000L
                do {
                    val observed = handles.map { handle ->
                        val flags = handle.status(TorrentHandle.QUERY_NAME).flags()
                        assertTrue(flags.and_(TorrentFlags.PAUSED).non_zero())
                        assertTrue(!flags.and_(TorrentFlags.AUTO_MANAGED).non_zero())
                        assertEquals(payload.absolutePath, handle.savePath())
                        handle.queuePosition()
                    }
                    assertEquals(identities, handles.map { it.torrentFile().infoHash().toHex() })
                    if (observed == expected) return
                    Thread.sleep(30)
                } while (System.nanoTime() < deadline)
                assertEquals(expected, handles.map(TorrentHandle::queuePosition))
            }

            val initial = listOf(0, 1, 2)
            observe(initial)
            with(handles.last()) {
                queuePositionTop()
                observe(listOf(1, 2, 0))
                queuePositionDown()
                observe(listOf(0, 2, 1))
                queuePositionUp()
                observe(listOf(1, 2, 0))
                queuePositionBottom()
                observe(initial)
            }
            assertEquals(listOf(sentinel.name), payload.list()?.toList())
            assertArrayEquals(canary, sentinel.readBytes())
        } finally {
            session.stop()
        }
        println("CHUNKS_LOCAL_NATIVE_QUEUE: all four stopped moves and unchanged unrelated bytes")
    }
}
