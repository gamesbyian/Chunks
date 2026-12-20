package io.github.gamesbyian.chunks.engine

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.*
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.torrent_flags_t

/** Disposable native writer probe. No app handles, shared backing, or external peers. */
internal object ActivePiecePauseFixture {
    private const val WIDTH = 65536

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { label }
            Thread.sleep(25)
        }
    }

    fun run(temp: TemporaryFolder) {
        for (family in 1..3) exercise(temp.newFolder("family-$family"), family)
    }

    /** A separate desktop process can die at the dispatch boundary. Cold verification never retries. */
    fun exercise(root: File, family: Int, recovering: Boolean = false, afterDispatch: () -> Unit = {}) {
        val payload = ByteArray(WIDTH * 4).also { java.util.Random(379L + family).nextBytes(it) }
        val donor = File(root, "episode-$family.bin")
        if (!recovering) donor.writeBytes(payload)
        assertArrayEquals(payload, donor.readBytes())
        val definition = TorrentBuilder().path(donor).pieceSize(WIDTH).apply {
            if (family == 1) flags(TorrentBuilder.V1_ONLY)
            if (family == 2) flags(TorrentBuilder.V2_ONLY)
        }.generate().entry().bencode()
        val id = LocalResumeIdentity.read(TorrentInfo.bdecode(definition))
        assertEquals(family != 2, id.v1 != null)
        assertEquals(family != 1, id.v2 != null)
        val directory = File(root, "target")
        if (!recovering) check(directory.mkdir())
        val target = File(directory, donor.name)
        val spare = File(directory, "spare")
        if (!recovering) spare.writeText("unchanged")
        val initial = payload.copyOf().apply { fill(0, WIDTH) }
        if (!recovering) target.writeBytes(initial)
        val expected = if (!recovering) payload.copyOf().apply { fill(0, 3 * WIDTH) } else target.readBytes()
        assertEquals(payload.size, expected.size)
        // Neither a completed flush nor the untouched gap may be lost. The unacknowledged
        // piece can be missing, torn or complete. Count it only on exact byte equality.
        assertArrayEquals(payload.copyOf(2 * WIDTH), expected.copyOf(2 * WIDTH))
        assertArrayEquals(ByteArray(WIDTH), expected.copyOfRange(3 * WIDTH, expected.size))
        val third = payload.copyOfRange(2 * WIDTH, 3 * WIDTH).contentEquals(expected.copyOfRange(2 * WIDTH, 3 * WIDTH))

        fun sessionRun(cold: Boolean) {
            val session = SessionManager(false)
            val settings = SettingsPack().listenInterfaces("127.0.0.1:0")
            settings.setEnableDht(false)
            settings.setEnableLsd(false)
            session.start(SessionParams(settings))
            try {
                val params = AddTorrentParams().apply {
                    setTorrentInfo(TorrentInfo.bdecode(definition))
                    if (id.v2 != null) {
                        // setTorrentInfo alone drops the hashes needed for partial v2 checks.
                        checkNotNull(LocalResumeIdentity.verifyV2Definition(definition, torrentInfo!!))
                        check(LocalResumeIdentity.installPieceLayers(this, definition, id))
                    }
                    setSavePath(target.parent)
                    setFlags(torrent_flags_t().or_(TorrentFlags.PAUSED).or_(TorrentFlags.DUPLICATE_IS_ERROR))
                }
                val error = error_code()
                val handle = TorrentHandle(session.swig().add_torrent(params.swig(), error))
                assertEquals(0, error.value())
                fun status() = handle.status(TorrentHandle.QUERY_NAME)
                fun paused() = status().flags().and_(TorrentFlags.PAUSED).non_zero()
                fun pieces() = (0..3).map(handle::havePiece)
                handle.forceRecheck()
                handle.resume()
                await("family $family recheck cold=$cold") {
                    !paused() && status().progressPpm() == (if (!cold) 250000 else if (third) 750000 else 500000)
                }
                assertEquals(listOf(true, cold, cold && third, false), pieces())
                if (cold) return
                // Attempt a bad duplicate of a verified piece. Native default flags must
                // leave it intact. Never dispatch this negative control on a user job.
                handle.addPiece(0, ByteArray(WIDTH))
                handle.addPiece(1, payload.copyOfRange(WIDTH, 2 * WIDTH))
                await("active native import $family") { handle.havePiece(1) }
                assertFalse(paused())
                val flushed = CountDownLatch(1)
                session.addListener(object : AlertListener {
                    override fun types() = intArrayOf(AlertType.CACHE_FLUSHED.swig())
                    override fun alert(alert: Alert<*>) {
                        if (alert.type() == AlertType.CACHE_FLUSHED &&
                            (alert as? TorrentAlert<*>)?.handle() == handle) flushed.countDown()
                    }
                })
                handle.flushCache()
                assertTrue("active cache flush $family", flushed.await(15, TimeUnit.SECONDS))
                assertArrayEquals(payload.copyOf().apply { fill(0, WIDTH * 2) }, target.readBytes())
                // Pause immediately after dispatch, without observing its completion.
                // Do not submit anything for piece 3 and do not retry piece 2.
                handle.addPiece(2, payload.copyOfRange(2 * WIDTH, 3 * WIDTH))
                afterDispatch()
                handle.pause()
                await("pause after dispatch $family") { paused() && handle.havePiece(2) }
                assertEquals(listOf(true, true, true, false), pieces())
                assertEquals(0L, status().totalPayloadDownload())
            } finally { session.stop() }
        }
        if (!recovering) sessionRun(false)
        assertArrayEquals(expected, target.readBytes())
        sessionRun(true)
        assertArrayEquals(payload, donor.readBytes())
        assertArrayEquals(expected, target.readBytes())
        assertEquals("unchanged", spare.readText())
    }
}
