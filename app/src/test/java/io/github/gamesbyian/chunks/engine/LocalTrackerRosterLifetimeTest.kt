package io.github.gamesbyian.chunks.engine

import java.io.File
import org.junit.Assert.assertEquals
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

/** A garbage collection must never free the native tracker list while its entries are still being read. */
class LocalTrackerRosterLifetimeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun trackerEntriesOutliveACollectionWhileTheyAreRead() {
        DesktopLibtorrent.ensureLoaded()
        val session = SessionManager(false)
        try {
            session.start(SessionParams(SettingsPack().listenInterfaces("127.0.0.1:0").apply {
                setEnableDht(false)
                setEnableLsd(false)
            }))
            val payload = File(temp.newFolder(), "one.bin").apply { writeBytes(ByteArray(16384)) }
            val addresses = (0 until 40).map { "http://127.0.0.1:9/a-tracker-address-too-long-for-inline-storage/$it" }
            val params = AddTorrentParams().apply {
                setTorrentInfo(TorrentInfo.bdecode(TorrentBuilder().path(payload).pieceSize(16384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()))
                setSavePath(temp.newFolder().absolutePath)
                setFlags(torrent_flags_t().or_(TorrentFlags.PAUSED))
                setTrackers(addresses)
                setTrackerTiers(addresses.indices.toList())
            }
            val handle = TorrentHandle(session.swig().add_torrent(params.swig(), error_code()))
            val expected = addresses.zip(addresses.indices)
            repeat(3) {
                handle.withTrackers { entries ->
                    repeat(3) { System.gc(); System.runFinalization(); Thread.sleep(20) }
                    // Reuse whatever memory a collection released.
                    val churn = (0 until 20).map { handle.trackerRoster() }
                    assertEquals(expected, entries.map { it.url() to it.tier() })
                    churn.forEach { assertEquals(expected, it) }
                }
            }
        } finally { session.stop() }
    }
}
