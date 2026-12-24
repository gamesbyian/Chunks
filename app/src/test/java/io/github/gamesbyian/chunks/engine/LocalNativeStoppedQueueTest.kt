package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalClientPlaces
import io.github.gamesbyian.chunks.LocalTorrentClient
import io.github.gamesbyian.chunks.LocalWriteFence
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.QueuePositionTarget
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

    @Test fun localQueueEditorReadsBackOneFieldAtATimeAndRejectsStaleNativeSettings() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val client = LocalTorrentClient({ engine }, places = object : LocalClientPlaces {
                override fun defaultDirectory(): String? = error("No file operation")
                override fun resolve(directory: String?): File? = error("No file operation")
            }, fence = LocalWriteFence.singleWriter, saveQueue = { live, reviewed, field, value ->
                live.setQueueLimit(reviewed, field, value)
            })
            val editor = ClientQueueEditor(client)
            val initial = requireNotNull(client.nativeQueue())
            val desired = if (initial.downloads.slots == 5L) 6L else 5L
            assertTrue(editor.apply(initial, QueueField.DOWNLOADS, QueueTarget.Slots(desired))
                is SettingEditOutcome.Verified)
            assertTrue(editor.apply(initial, QueueField.SEEDS, QueueTarget.Slots(20))
                is SettingEditOutcome.ChangedSinceReview)
            val fresh = requireNotNull(client.nativeQueue())
            assertEquals(desired, fresh.downloads.slots)
            assertEquals(initial.seeds, fresh.seeds)
            assertEquals(initial.total, fresh.total)
            assertEquals(initial.checking, fresh.checking)
            assertTrue(editor.apply(fresh, QueueField.CHECKING, QueueTarget.Slots(0))
                is SettingEditOutcome.Refused)
            engine.restoreQueueLimits(mapOf(LocalSlot.SEEDS to 20, LocalSlot.OVERALL to -1,
                LocalSlot.DOWNLOADS to 5, LocalSlot.CHECKING to 2))
            val restored = requireNotNull(client.nativeQueue())
            assertEquals(5L, restored.downloads.slots)
            assertEquals(20L, restored.seeds.slots)
            assertEquals(-1L, restored.total?.slots)
            assertEquals(2L, restored.checking?.slots)
        }
    }

    @Test fun sharedPortChecksTheFullLocalRosterAndJournalsOnlyOneNativeMove() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("reviewed-source")
        val payload = temp.newFolder("reviewed-downloads")
        val keep = File(payload, "keep.bin").apply { writeBytes(byteArrayOf(4, 3, 2, 1)) }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val rows = (1..5).map { index ->
                val file = File(source, "review-$index.bin").apply { writeBytes(ByteArray(17_111) { index.toByte() }) }
                val torrent = TorrentBuilder().path(file).pieceSize(16_384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                (engine.addStoppedChecked(torrent, payload) as LocalAddResult.AddedStopped).status.infoHash
            }
            val noPlaces = object : LocalClientPlaces {
                override fun defaultDirectory(): String? = error("Queue review does not read Places")
                override fun resolve(directory: String?): File? = error("Queue review does not select a Place")
            }
            val client = LocalTorrentClient({ engine }, places = noPlaces, fence = LocalWriteFence.singleWriter)
            val from = withTimeout(10_000) {
                var result = try { client.queueRoster() } catch (_: java.io.IOException) { null }
                while (result == null) {
                    delay(30)
                    result = try { client.queueRoster() } catch (_: java.io.IOException) { null }
                }
                result
            }
            val activity = requireNotNull(engine.queueActivity())
            assertEquals(5, activity.jobs.size)
            assertTrue(activity.jobs.all { it.paused && !it.managed })
            assertTrue("Automatic management · 0 of 5 transfers" in activity.report())
            assertTrue("Paused outside automatic management · 5" in activity.report())
            assertTrue(activity.report().none { it.contains("review-") || it.contains(payload.absolutePath) })
            val target = rows.last()
            assertEquals(5, from.position(target))
            assertTrue(client.moveInStoppedQueue(target, from, QueueOrderMove.FRONT) is ClientOperationOutcome.Refused)
            var writes = 0
            withContext(ClientOperationWriteBoundary { writes++ }) {
                assertTrue(client.moveInStoppedQueue(target, from, QueueOrderMove.FRONT) is ClientOperationOutcome.Verified)
                assertEquals(1, writes)
                assertTrue(client.moveInStoppedQueue(rows.first(), from, QueueOrderMove.LATER) is ClientOperationOutcome.Refused)
                assertEquals(1, writes)
            }
            val first = client.queueRoster()
            assertEquals(listOf(2, 3, 4, 5, 1), rows.map { first.position(it) })
            assertTrue(client.moveToStoppedPosition(target, first, QueuePositionTarget(3)) is ClientOperationOutcome.Refused)
            withContext(ClientOperationWriteBoundary { writes++ }) {
                for (position in listOf(0, 1, 6))
                    assertTrue(client.moveToStoppedPosition(target, first, QueuePositionTarget(position)) is ClientOperationOutcome.Refused)
                assertTrue(client.moveToStoppedPosition(target, from, QueuePositionTarget(3)) is ClientOperationOutcome.Refused)
                assertEquals(1, writes)
                assertTrue(client.moveToStoppedPosition(target, first, QueuePositionTarget(3)) is ClientOperationOutcome.Verified)
                assertEquals(2, writes)
            }
            val middle = client.queueRoster()
            assertEquals(listOf(1, 2, 4, 5, 3), rows.map { middle.position(it) })
            assertTrue(engine.list().all { it.stopped && it.doneBytes == 0L })
            assertEquals(listOf(keep.name), payload.list()?.toList())
            assertArrayEquals(byteArrayOf(4, 3, 2, 1), keep.readBytes())
        }
    }

    @Test fun unrankedSeedIsProtectedAndARunningDownloadStaysRunningThroughAMove() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("source")
        val payload = temp.newFolder("target")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val client = LocalTorrentClient({ engine }, places = object : LocalClientPlaces {
                override fun defaultDirectory(): String? = error("No Place change")
                override fun resolve(directory: String?): File? = error("No Place change")
            }, fence = LocalWriteFence.singleWriter)
            fun add(index: Int, seed: Boolean): String {
                val file = File(source, "file-$index").apply { writeBytes(ByteArray(32768) { index.toByte() }) }
                val torrent = TorrentBuilder().path(file).pieceSize(16384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                val row = (engine.addStoppedChecked(torrent, if (seed) source else payload) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                return row.infoHash
            }
            val first = add(1, false)
            val last = add(2, false)
            val old = client.queueRoster()
            val seed = add(3, true)
            val reviewed = client.queueRoster()
            assertTrue(reviewed.outsideDownloadOrder(seed))
            assertEquals(1, reviewed.excludedSeeds)
            assertEquals(2, reviewed.size)
            var writes = 0
            withContext(ClientOperationWriteBoundary { writes++ }) {
                assertTrue(client.moveInStoppedQueue(last, old, QueueOrderMove.FRONT) is ClientOperationOutcome.Refused)
                assertEquals(0, writes)
                assertTrue(client.moveInStoppedQueue(last, reviewed, QueueOrderMove.FRONT) is ClientOperationOutcome.Verified)
                assertEquals(1, writes)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(first).outcome)
                val blocked = client.queueRoster()
                assertEquals(1, blocked.notStopped)
                assertTrue(client.moveInStoppedQueue(last, reviewed, QueueOrderMove.BACK) is ClientOperationOutcome.Refused)
                assertEquals(1, writes)
                assertTrue(client.moveInStoppedQueue(last, blocked, QueueOrderMove.BACK) is ClientOperationOutcome.Verified)
                assertEquals(2, writes)
                val back = client.queueRoster()
                assertEquals(1, back.position(first))
                assertEquals(1, back.notStopped)
                assertTrue(requireNotNull(engine.status(last)).stopped)
            }
            assertTrue(requireNotNull(engine.status(seed)).stopped)
            assertArrayEquals(ByteArray(32768) { 3 }, File(source, "file-3").readBytes())
        }
    }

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
