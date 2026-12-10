package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalResumeDatabase
import io.github.gamesbyian.chunks.engine.LocalResumeDirectoryInventory
import io.github.gamesbyian.chunks.engine.LocalResumeIdentity
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.SelectiveMagnet
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent

/**
 * The Android libtorrent4j native library inside the app process on an emulator:
 * two real sessions exchange a locally generated payload over loopback only.
 * Not background/foreground-service, network-change or physical-device proof.
 */
@RunWith(AndroidJUnit4::class)
class LocalTorrentEngineInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var work: File
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun setUp() {
        work = File(context.filesDir, "engine-test").apply { deleteRecursively(); mkdirs() }
    }

    @After fun tearDown() {
        engines.forEach { it.close() }
        work.deleteRecursively()
    }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)).also { it.start(); engines += it }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 90_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for local engine")
            Thread.sleep(100)
        }
    }

    /**
     * libtorrent may report SEEDING before its asynchronous disk write queue
     * becomes visible through an independent Java file read. Demand exact
     * bytes within a bounded interval and report any temporary mismatch;
     * never silently accept a persistent corrupt or missing payload.
     */
    private fun waitForVerifiedReadback(path: File, expected: ByteArray, phase: String) {
        val started = System.nanoTime()
        val deadline = started + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
        var attempts = 0
        var firstMismatch: String? = null
        while (true) {
            attempts++
            val actual = try { path.takeIf { it.isFile }?.readBytes() } catch (_: Exception) { null }
            if (actual != null && actual.contentEquals(expected)) {
                if (attempts > 1) {
                    val durationMs = java.util.concurrent.TimeUnit.NANOSECONDS
                        .toMillis(System.nanoTime() - started)
                    println("CHUNKS_NATIVE_READBACK delayed phase=$phase durationMs=$durationMs " +
                        "attempts=$attempts firstMismatch=$firstMismatch")
                }
                return
            }
            if (firstMismatch == null) {
                val mismatch = actual?.indices?.firstOrNull { index ->
                    index >= expected.size || actual[index] != expected[index]
                } ?: if (actual?.size == expected.size) null else
                    minOf(actual?.size ?: 0, expected.size)
                firstMismatch = "size=${actual?.size ?: -1} offset=${mismatch ?: -1}"
            }
            if (System.nanoTime() >= deadline) {
                fail("Native $phase reached complete status but exact filesystem " +
                    "readback did not converge within 30s: $firstMismatch")
            }
            Thread.sleep(150)
        }
    }

    @Test fun androidNativeEngineDownloadsAndSeedsRealBytesOverLoopback() {
        val seedRoot = File(work, "seed/Chunks device fixture").apply { mkdirs() }
        val payload = ByteArray(900_000).also { Random(11).nextBytes(it) }
        File(seedRoot, "payload.bin").writeBytes(payload)
        File(seedRoot, "readme.txt").writeText("Generated on device for Chunks engine tests")
        val torrent = TorrentBuilder().path(seedRoot).pieceSize(32 * 1024).generate().entry().bencode()

        val seeder = engine()
        val seed = (seeder.addStopped(torrent, requireNotNull(seedRoot.parentFile)) as LocalAddResult.AddedStopped).status
        assertTrue(seed.stopped)
        // Exact real metadata, including a refusal before obtaining an oversized
        // native vector. Ordinary file observation is unchanged.
        val search = requireNotNull(seeder.readSearchFiles(seed.infoHash, 2))
        assertEquals(setOf("payload.bin", "readme.txt"), search.map { it.path.substringAfterLast('/') }.toSet())
        assertEquals(2, search.size)
        try {
            seeder.readSearchFiles(seed.infoHash, 1)
            fail("A real two-file roster must exceed a one-file search budget")
        } catch (_: io.github.gamesbyian.chunks.rpc.FileSearchLimitReached) {
            assertEquals(search.map { it.index to it.path }, requireNotNull(seeder.readSearchFiles(seed.infoHash, 2))
                .map { it.index to it.path })
        }
        assertEquals(null, seeder.readSearchFiles("a".repeat(40), 2))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = File(work, "chosen").apply { mkdirs() }
        val leecher = engine()
        val leech = (leecher.addStopped(torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.AddedStopped).status
        assertEquals(seed.infoHash, leech.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(leech.infoHash).outcome)
        waitFor {
            val state = leecher.status(leech.infoHash)?.state
            state == LocalTransferState.SEEDING || state == LocalTransferState.FINISHED
        }
        val completedPayload = File(destination, "Chunks device fixture/payload.bin")
        // The earlier intermittent zero-byte mismatches appeared after libtorrent
        // reported SEEDING/FINISHED. Capture whether disk bytes were briefly
        // behind completion *before* explicitly asking libtorrent to flush.
        // This pre-flush observation is diagnostic, not a corruption verdict.
        val beforeFlush = try { completedPayload.takeIf { it.isFile }?.readBytes() }
            catch (_: Exception) { null }
        if (beforeFlush == null || !beforeFlush.contentEquals(payload)) {
            val mismatch = beforeFlush?.indices?.firstOrNull { index ->
                index >= payload.size || beforeFlush[index] != payload[index]
            } ?: minOf(beforeFlush?.size ?: 0, payload.size)
            println("CHUNKS_NATIVE_PRE_FLUSH pending size=${beforeFlush?.size ?: -1} firstMismatch=$mismatch")
        } else {
            println("CHUNKS_NATIVE_PRE_FLUSH already-exact")
        }
        val flushStarted = System.nanoTime()
        assertTrue("Native cache-flushed alert must confirm the leeching session's completed bytes",
            leecher.flushCompletedForLibraryRead(leech.infoHash, 20_000L))
        println("CHUNKS_NATIVE_FLUSH_CONFIRMED waitMs=" +
            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - flushStarted))
        // A mismatch AFTER the native flush is more consequential than an
        // asynchronous pre-flush read. Exact bytes remain a hard requirement.
        waitForVerifiedReadback(completedPayload, payload, "after-native-cache-flush")
        waitFor { (seeder.status(seed.infoHash)?.payloadUploadedBytes ?: 0) >= payload.size }

        // Session-only removal keeps the downloaded bytes.
        assertTrue(leecher.removeKeepingData(leech.infoHash))
        waitForVerifiedReadback(File(destination, "Chunks device fixture/payload.bin"),
            payload, "after-session-only-removal")
    }

    @Test fun reviewedSelectiveMagnetDownloadsOnlyTheVerifiedSparseSelectionAfterExplicitStart() {
        val seedFolder = File(work, "seed/Selective fixture").apply { check(mkdirs()) }
        val pieceSize = 16 * 1024
        val first = ByteArray(4 * pieceSize).also { Random(41).nextBytes(it) }
        val skipped = ByteArray(4 * pieceSize).also { Random(42).nextBytes(it) }
        val last = ByteArray(4 * pieceSize).also { Random(43).nextBytes(it) }
        val fixtures = linkedMapOf("first.bin" to first, "middle.bin" to skipped, "third.bin" to last)
        fixtures.forEach { (name, bytes) -> File(seedFolder, name).writeBytes(bytes) }
        val torrent = TorrentBuilder().path(seedFolder).pieceSize(pieceSize).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val preview = TorrentMetainfoReader.preview(torrent)
        val originalFiles = SelectiveMagnet.files(preview).sortedBy { it.index }
        assertEquals(3, originalFiles.size)
        val selectedFiles = listOf(originalFiles.first(), originalFiles.last())
        val selected = selectedFiles.map { it.path.substringAfterLast('/') }.toSet()
        val selectedIndexes = selectedFiles.map(SelectiveMagnet.File::index).toSet()
        val skippedName = originalFiles[1].path.substringAfterLast('/')
        val outgoing = requireNotNull(SelectiveMagnet.prepare(preview, selectedIndexes))
        val incoming = MagnetDraftCheck.inspect(outgoing) as MagnetDraftCheck.Valid
        assertTrue(incoming.includesFileSelectionHint)
        assertEquals(outgoing, incoming.normalized)

        val seed = engine().also { it.setDhtEnabled(false) }
        val seeded = (seed.addStopped(torrent, requireNotNull(seedFolder.parentFile)) as LocalAddResult.AddedStopped).status
        assertEquals(incoming.infoHash, seeded.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(seeded.infoHash).outcome)
        waitFor { seed.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }
        val place = File(work, "selected").apply { check(mkdirs()) }
        val receiver = engine().also { it.setDhtEnabled(false) }
        val receiving = (receiver.addMagnet(incoming.normalized, place,
            listOf(InetSocketAddress("127.0.0.1", seed.listenPort())), autoStartAfterMetadata = false)
            as LocalAddResult.FetchingMetadata).status
        val hash = receiving.infoHash
        waitFor { receiver.status(hash)?.let { it.metadataKnown && it.stopped } == true }
        val receivedFiles = requireNotNull(receiver.files(hash))
        assertEquals(selected, receivedFiles.filter { it.wanted }.map { it.path.substringAfterLast('/') }.toSet())
        assertTrue("Metadata review has no downloaded payload", receivedFiles.all { it.doneBytes == 0L })
        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(hash).outcome)
        waitFor { receiver.status(hash)?.progressPpm == 1_000_000 }
        assertTrue(receiver.flushCompletedForLibraryRead(hash, 20_000L))
        for (name in selected) {
            waitForVerifiedReadback(File(place, "Selective fixture/$name"), fixtures.getValue(name), "selective-magnet")
        }
        val omitted = requireNotNull(receiver.files(hash)).single { it.path.substringAfterLast('/') == skippedName }
        assertEquals(0L, omitted.doneBytes)
        assertTrue("The skipped file did not receive any bytes", File(place, "Selective fixture/$skippedName").length() == 0L)
        fixtures.forEach { (name, bytes) -> assertArrayEquals(bytes, File(seedFolder, name).readBytes()) }
    }

    @Test fun completionRuleFinishesOnceAfterTheExactNativeDownload() {
        val source = File(work, "rule-source").apply { check(mkdirs()) }
        val payload = ByteArray(128 * 1024).also { Random(17).nextBytes(it) }
        val file = File(source, "completion-rule.bin").apply { writeBytes(payload) }
        val torrent = TorrentBuilder().path(file).pieceSize(16 * 1024).setPrivate(true).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val seeder = engine()
        val seed = (seeder.addStopped(torrent, source) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = File(work, "rule-destination").apply { check(mkdirs()) }
        val leecher = engine()
        val hash = (leecher.addStopped(torrent, destination) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(seed.infoHash, hash)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        waitFor { leecher.status(hash)?.let { LocalCompletionWatches.canWatch(it) } == true }
        val downloading = requireNotNull(leecher.status(hash))
        val key = LocalCompletionWatches.key(downloading)
        val selection = requireNotNull(leecher.observeCompletion(hash, key.generation))
        assertNull(leecher.observeCompletion(hash, "wrong registration"))

        val watches = LocalCompletionWatches()
        val rule = LocalCompletionWatches.Rule("Loopback completion", requireCharging = true)
        assertTrue(watches.watch(downloading, selection.selectedFiles, rule))
        val active = watches.centre.value.single()
        assertEquals(rule.name, active.activeName)
        assertEquals(LocalCompletionWatches.ActiveReview(active.id, rule, 1, payload.size.toLong()),
            watches.reviewRule(active.id))

        var delivered = 0
        fun observe() = watches.observe(leecher.list(),
            readCompletion = { leecher.observeCompletion(it.hash, it.generation) },
            readConditions = { DeviceTransferConditions(charging = true, unmetered = null, wifi = null, batteryPercent = null) },
            deliver = { count ->
                delivered += count
                true
            })
        observe()
        assertEquals(0, delivered)
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor {
            observe()
            delivered > 0
        }
        assertTrue(leecher.flushCompletedForLibraryRead(hash, 20_000L))
        waitForVerifiedReadback(File(destination, file.name), payload, "completion-rule")
        assertNull(watches.reviewRule(active.id))
        val receipt = watches.centre.value.single()
        assertEquals(LocalCompletionWatches.Outcome.DELIVERED, receipt.outcome)
        assertNull(receipt.activeName)
        assertTrue(receipt.recordedAt > 0)
        observe()
        assertEquals(1, delivered)
    }

    @Test fun androidNativeV2PeerTransfersExactFilesAndRestoresStopped() = verifyBep52Peer(hybrid = false)

    @Test fun androidNativeHybridPeerTransfersExactFilesAndRestoresStopped() = verifyBep52Peer(hybrid = true)

    private fun verifyBep52Peer(hybrid: Boolean) {
        val seed = File(work, "seed/fixture").apply { check(mkdirs()) }
        val first = "abc".toByteArray()
        val second = ByteArray(65_537) { (it % 251).toByte() }
        File(seed, "a.bin").writeBytes(first)
        File(seed, "b.bin").writeBytes(second)
        val builder = TorrentBuilder().path(seed).pieceSize(32_768)
        if (!hybrid) builder.flags(TorrentBuilder.V2_ONLY)
        val metainfo = builder.generate().entry().bencode()
        val definition = TorrentMetainfoReader.inspectV2(metainfo)
        assertEquals(hybrid, definition.identity.v1 != null)
        val key = definition.identity.legacyLocator()
        val seeder = engine()
        val added = seeder.addStopped(metainfo, requireNotNull(seed.parentFile)) as LocalAddResult.AddedStopped
        assertEquals(key, added.status.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(key).outcome)
        waitFor { seeder.status(key)?.state == LocalTransferState.SEEDING }

        val place = File(work, "destination").apply { check(mkdir()) }
        val state = File(work, "state").apply { check(mkdir()) }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
            stateDirectory = state, diskIoMode = io.github.gamesbyian.chunks.engine.LocalDiskIoMode.POSIX)
        LocalTorrentEngine(config).use { leecher ->
            leecher.start()
            val peer = InetSocketAddress("127.0.0.1", seeder.listenPort())
            val received = leecher.addStopped(metainfo, place, listOf(peer)) as LocalAddResult.AddedStopped
            assertEquals(key, received.status.infoHash)
            assertTrue(received.status.stopped)
            assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(key).outcome)
            waitFor { leecher.status(key)?.progressPpm == 1_000_000 }
            assertTrue(leecher.flushCompletedForLibraryRead(key, 20_000L))
            assertArrayEquals(first, File(place, "fixture/a.bin").readBytes())
            assertArrayEquals(second, File(place, "fixture/b.bin").readBytes())
            waitFor { (seeder.status(key)?.payloadUploadedBytes ?: 0) >= first.size + second.size }
            assertEquals(LocalCommandOutcome.VERIFIED, leecher.pause(key).outcome)
            assertTrue(leecher.saveResumeDataFor(key, 10_000L))
        }
        val snapshot = LocalResumeDatabase.open(state, LocalResumeDirectoryInventory.prepare(state)).use {
            requireNotNull(it.current(key))
        }
        val error = error_code()
        val params = AddTorrentParams(libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(snapshot), error))
        assertEquals(0, error.value())
        val restoredDefinition = LocalResumeIdentity.verifyV2Definition(metainfo, requireNotNull(params.torrentInfo))
        assertEquals(definition.identity, restoredDefinition?.identity)
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            assertTrue(cold.status(key)?.stopped == true)
            val checked = cold.recheckStopped(key)
            assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
            assertEquals(1_000_000, checked.status?.progressPpm)
            cold.exportTorrentFile(key)?.let { exported ->
                assertEquals(definition.identity, TorrentMetainfoReader.inspectV2(exported).identity)
            }
            if (!hybrid) {
                val review = requireNotNull(cold.status(key))
                val removal = cold.removeWithDataIfMatching(key, review.name, review.savePath,
                    requireNotNull(review.nativeReviewToken))
                assertEquals(LocalDeleteDataDispatch.REFUSED, removal.dispatch)
                assertTrue(cold.status(key)?.stopped == true)
            }
            assertArrayEquals(first, File(place, "fixture/a.bin").readBytes())
            assertArrayEquals(second, File(place, "fixture/b.bin").readBytes())
        }
    }

    @Test fun nativePieceMapShowsVerifiedPositionsAndRefusesWrongRegistration() {
        val size = 16 * 1024
        val source = File(work, "piece-map/Map fixture").apply { mkdirs() }
        val bytes = ByteArray(4 * size).also { Random(55).nextBytes(it) }
        File(source, "payload.bin").writeBytes(bytes)
        val torrent = TorrentBuilder().path(source).pieceSize(size).generate().entry().bencode()
        val destination = File(work, "piece-map-target").apply { mkdirs() }
        val folder = File(destination, source.name).apply { mkdir() }
        val corrupt = bytes.copyOf().also {
            for (i in size until 2 * size) it[i] = (it[i].toInt() xor 0x55).toByte()
        }
        val physical = File(folder, "payload.bin").apply { writeBytes(corrupt) }
        val instance = engine()
        val added = (instance.addStoppedChecked(torrent, destination) as LocalAddResult.AddedStopped).status
        assertTrue(instance.beginStoppedVerification(added.infoHash))
        waitFor {
            val state = instance.status(added.infoHash)
            state != null && state.stopped && !state.stopsAfterCheck &&
                state.state != LocalTransferState.CHECKING && state.progressPpm in 1 until 1_000_000
        }
        val current = requireNotNull(instance.status(added.infoHash))
        val map = requireNotNull(instance.readVerifiedPieceMap(current.infoHash,
            current.nativeReviewToken, current.savePath))
        assertEquals(4, map.totalPieces)
        assertEquals(3, map.verifiedPieces)
        assertEquals(listOf(1, 0, 1, 1), map.ranges.map { it.verified })
        assertTrue(map.ranges.all { it.requested == null && it.received == null && it.available == null })
        assertTrue(map.ranges.all { it.skippedOnly == 0 && it.shared == 0 })
        assertEquals(null, instance.readVerifiedPieceMap(current.infoHash, "wrong", current.savePath))
        assertEquals(null, instance.readVerifiedPieceMap(current.infoHash, current.nativeReviewToken, "/wrong"))
        assertEquals(null, instance.readVerifiedPieceMap("0".repeat(40), current.nativeReviewToken, current.savePath))
        assertArrayEquals(corrupt, physical.readBytes())
        val after = requireNotNull(instance.status(current.infoHash))
        assertTrue(after.stopped)
        assertEquals(0L, after.payloadDownloadedBytes)
        assertEquals(current.nativeReviewToken, after.nativeReviewToken)
    }

    @Test fun nativePieceMapObservesRequestsAndReceiptsFromARealLoopbackPeer() {
        val pieceSize = 256 * 1024
        val source = File(work, "piece-peer/Peer map fixture").apply { mkdirs() }
        val bytes = ByteArray(4 * pieceSize).also { Random(77).nextBytes(it) }
        val original = File(source, "payload.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(source).pieceSize(pieceSize).generate().entry().bencode()
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start(); engines += it }
        assertEquals(32 * 1024, seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 32 * 1024)).uploadBytesPerSecond)
        val seed = (seeder.addStopped(torrent, requireNotNull(source.parentFile)) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = File(work, "piece-peer-download").apply { mkdirs() }
        val leecher = engine()
        val job = (leecher.addStopped(torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(job.infoHash).outcome)
        var sawAvailable = false
        var sawRequested = false
        var sawReceived = false
        val observationDeadline = System.nanoTime() + 70_000_000_000L
        while (!sawAvailable || !sawRequested || !sawReceived) {
            val state = leecher.status(job.infoHash)
            val map = state?.let { leecher.readVerifiedPieceMap(it.infoHash, it.nativeReviewToken, it.savePath) }
            if (map != null) {
                sawAvailable = sawAvailable || map.ranges.all { it.available == it.count }
                sawRequested = sawRequested || map.ranges.any { (it.requested ?: 0) > 0 && it.verified == 0 }
                sawReceived = sawReceived || map.ranges.any { (it.received ?: 0) > 0 && it.verified == 0 }
            }
            if (System.nanoTime() > observationDeadline)
                fail("Native review omitted a real observation: availability=$sawAvailable requests=$sawRequested received=$sawReceived")
            Thread.sleep(50)
        }

        seeder.setRateLimits(LocalRateLimits())
        waitFor { leecher.status(job.infoHash)?.progressPpm == 1_000_000 }
        assertTrue(leecher.flushCompletedForLibraryRead(job.infoHash))
        val downloaded = File(destination, "${source.name}/payload.bin")
        assertArrayEquals(bytes, downloaded.readBytes())
        assertArrayEquals(bytes, original.readBytes())
    }

    @Test fun nativeCompletedTorrentFlushesDiskCacheBeforeIndependentLibraryRead() {
        val seedRoot = File(work, "flush/Flush fixture").apply { mkdirs() }
        val payload = ByteArray(95_000).also { Random(19).nextBytes(it) }
        File(seedRoot, "payload.bin").writeBytes(payload)
        val torrent = TorrentBuilder().path(seedRoot).pieceSize(16 * 1024).generate().entry().bencode()
        val instance = engine()
        val status = (instance.addStopped(torrent, requireNotNull(seedRoot.parentFile))
            as LocalAddResult.AddedStopped).status
        assertTrue(!instance.flushCompletedForLibraryRead("A".repeat(40), 100L))
        assertEquals(LocalCommandOutcome.VERIFIED, instance.resume(status.infoHash).outcome)
        waitFor { instance.status(status.infoHash)?.state == LocalTransferState.SEEDING }
        assertTrue("Cache-flushed native alert must arrive before external reads",
            instance.flushCompletedForLibraryRead(status.infoHash, 15_000L))
        assertArrayEquals(payload, File(seedRoot, "payload.bin").readBytes())
        assertTrue(instance.removeKeepingData(status.infoHash))
        assertTrue(!instance.flushCompletedForLibraryRead(status.infoHash, 100L))
        assertArrayEquals(payload, File(seedRoot, "payload.bin").readBytes())
    }

    @Test fun freshNativeSessionFinishesInterruptedRemoveWithoutTouchingOtherTransfer() {
        val retiredRoot = File(work, "retire-after-crash/Retired fixture").apply { mkdirs() }
        val original = ByteArray(50_000).also { Random(83).nextBytes(it) }
        File(retiredRoot, "retired.bin").writeBytes(original)
        val keptRoot = File(work, "keep-after-crash/Kept fixture").apply { mkdirs() }
        val keptBytes = ByteArray(44_000).also { Random(87).nextBytes(it) }
        File(keptRoot, "kept.bin").writeBytes(keptBytes)
        val retiredTorrent = TorrentBuilder().path(retiredRoot)
            .pieceSize(16 * 1024).generate().entry().bencode()
        val keptTorrent = TorrentBuilder().path(keptRoot)
            .pieceSize(16 * 1024).generate().entry().bencode()
        val state = File(work, "interrupted-intent-state").apply { mkdirs() }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        val first = LocalTorrentEngine(config).also { it.start(); engines += it }
        val retired = (first.addStopped(retiredTorrent, requireNotNull(retiredRoot.parentFile))
            as LocalAddResult.AddedStopped).status
        val kept = (first.addStopped(keptTorrent, requireNotNull(keptRoot.parentFile))
            as LocalAddResult.AddedStopped).status
        assertEquals("Both native jobs must persist for the test", 2,
            first.saveResumeData(timeoutMs = 20_000))
        first.close() // Real native session.stop joins queued disk I/O.
        // Simulate a durable REMOVE_INTENT committed just before native
        // removal/restart interruption. No file is deleted by this injection.
        LocalResumeDatabase.open(state, LocalResumeDirectoryInventory.prepare(state)).use {
            assertTrue(!it.canRegister(retired.infoHash))
            it.removeIntent(retired.infoHash)
            assertEquals(listOf(retired.infoHash), it.pendingRemovals())
        }
        val second = LocalTorrentEngine(config).also { it.start(); engines += it }
        assertTrue("Retired hash must not resurrect", second.status(retired.infoHash) == null)
        assertTrue("Unrelated stopped job must restore", second.status(kept.infoHash)?.stopped == true)
        assertTrue("Cold intent completion must be durable", second.restoreProblems.isEmpty())
        LocalResumeDatabase.open(state, LocalResumeDirectoryInventory.prepare(state)).use {
            assertTrue(it.canRegister(retired.infoHash))
            assertTrue(it.pendingRemovals().isEmpty())
            assertTrue(!it.canRegister(kept.infoHash))
        }
        assertArrayEquals(original, File(retiredRoot, "retired.bin").readBytes())
        assertArrayEquals(keptBytes, File(keptRoot, "kept.bin").readBytes())
        // A genuinely new native session may safely register this hash again;
        // old native tombstones cannot exist after the first session.stop.
        val readded = second.addStoppedChecked(retiredTorrent, requireNotNull(retiredRoot.parentFile))
        assertTrue("Exact-hash re-Add should recover using original bytes",
            readded is LocalAddResult.AddedStopped)
        assertEquals(retired.infoHash, (readded as LocalAddResult.AddedStopped).status.infoHash)
        assertArrayEquals(original, File(retiredRoot, "retired.bin").readBytes())
        assertArrayEquals(keptBytes, File(keptRoot, "kept.bin").readBytes())
    }

    @Test fun staleReviewedNameOrFolderCannotRemoveLiveSameHashJob() {
        val root = File(work, "reviewed-identity/Exact reviewed fixture").apply { mkdirs() }
        val original = File(root, "payload.bin").apply {
            writeBytes(ByteArray(73_000).also { Random(77).nextBytes(it) })
        }
        val before = original.readBytes()
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val instance = engine()
        val added = (instance.addStopped(torrent, requireNotNull(root.parentFile))
            as LocalAddResult.AddedStopped).status

        // These checks exercise the actual synchronized native Remove boundary,
        // not only a Compose confirmation or string comparison helper.
        assertTrue(!instance.removeKeepingDataIfMatching(
            added.infoHash, added.name + " (stale)", added.savePath,
            added.nativeReviewToken))
        assertTrue(instance.status(added.infoHash) != null)
        assertTrue(!instance.removeKeepingDataIfMatching(
            added.infoHash, added.name, added.savePath + "/stale",
            added.nativeReviewToken))
        assertTrue(instance.status(added.infoHash) != null)
        assertArrayEquals(before, original.readBytes())
        assertTrue(!instance.removeKeepingDataIfMatching(
            added.infoHash, added.name, added.savePath, "stale-native-generation"))
        assertTrue(instance.status(added.infoHash) != null)
        assertArrayEquals(before, original.readBytes())

        assertTrue(instance.removeKeepingDataIfMatching(
            added.infoHash, added.name, added.savePath, added.nativeReviewToken))
        assertTrue(instance.status(added.infoHash) == null)
        assertArrayEquals(before, original.readBytes())

        // A newly loaded copy with the SAME hash, name and folder must
        // never inherit consent from a previous native handle.
        val nextEngine = engine()
        val replacement = (nextEngine.addStopped(torrent, requireNotNull(root.parentFile))
            as LocalAddResult.AddedStopped).status
        assertEquals(added.infoHash, replacement.infoHash)
        assertEquals(added.name, replacement.name)
        assertEquals(added.savePath, replacement.savePath)
        assertTrue(replacement.nativeReviewToken != added.nativeReviewToken)
        assertTrue(!nextEngine.removeKeepingDataIfMatching(
            added.infoHash, added.name, added.savePath, added.nativeReviewToken))
        assertTrue(nextEngine.status(added.infoHash) != null)
        assertTrue(nextEngine.removeKeepingDataIfMatching(
            replacement.infoHash, replacement.name, replacement.savePath,
            replacement.nativeReviewToken))
        assertArrayEquals(before, original.readBytes())
    }

    @Test fun sessionOnlyRemovalCannotLeaveResumeFileForRestart() {
        val root = File(work, "remove-resume/Remove fixture").apply { mkdirs() }
        val original = File(root, "source.bin").apply {
            writeBytes(ByteArray(65_000).also { Random(61).nextBytes(it) })
        }
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val state = File(work, "remove-state").apply { mkdirs() }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        val first = LocalTorrentEngine(config).also { it.start(); engines += it }
        val added = (first.addStopped(torrent, requireNotNull(root.parentFile))
            as LocalAddResult.AddedStopped).status

        // Initiate an asynchronous native save then immediately Remove.
        // A callback arriving after Remove must not recreate .resume.
        first.saveResumeData(timeoutMs = 0)
        assertTrue(first.removeKeepingData(added.infoHash))
        Thread.sleep(250)
        assertTrue(first.status(added.infoHash) == null)
        assertTrue(!File(state, added.infoHash.lowercase() + ".resume").exists())
        first.close()

        val second = LocalTorrentEngine(config).also { it.start(); engines += it }
        assertTrue(second.status(added.infoHash) == null)
        assertTrue(second.restoreProblems.isEmpty())
        assertTrue(original.isFile)
    }

    @Test fun androidEngineRestoresSavedTransfersStoppedAfterRestart() {
        val seedRoot = File(work, "persist/Restart fixture").apply { mkdirs() }
        File(seedRoot, "a.bin").writeBytes(ByteArray(70_000).also { Random(5).nextBytes(it) })
        val torrent = TorrentBuilder().path(seedRoot).pieceSize(16 * 1024).generate().entry().bencode()
        val state = File(work, "state").apply { mkdirs() }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)

        val first = LocalTorrentEngine(config).also { it.start(); engines += it }
        val added = (first.addStopped(torrent, requireNotNull(seedRoot.parentFile)) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, first.resume(added.infoHash).outcome)
        waitFor { first.status(added.infoHash)?.state == LocalTransferState.SEEDING }
        first.close()

        val second = LocalTorrentEngine(config).also { it.start(); engines += it }
        assertTrue(second.restoreProblems.isEmpty())
        val restored = requireNotNull(second.status(added.infoHash))
        assertTrue(restored.stopped)
        waitFor { second.status(added.infoHash)?.progressPpm == 1_000_000 }
    }
}
