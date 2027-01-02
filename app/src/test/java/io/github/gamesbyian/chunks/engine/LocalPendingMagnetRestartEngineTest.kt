package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalCapacityStartReview
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * A magnet Add that is still fetching metadata survives an engine restart. libtorrent has nothing
 * restorable before metadata, so the engine keeps its own record ([LocalPendingMagnets]); without it
 * the job silently vanished. The restored magnet comes back stopped like every restored job, keeps its
 * save folder and BEP 53 selection, and a removed one never comes back.
 */
class LocalPendingMagnetRestartEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() = engines.close()

    private fun engine(state: File? = null) = engines.start(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1,
        stateDirectory = state
    ))

    private fun restart(engine: LocalTorrentEngine, state: File): LocalTorrentEngine {
        engines.retire(engine)
        return engine(state)
    }

    private fun waitFor(timeoutMs: Long = 60_000, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what\n" + safeDiagnostic(what))
            Thread.sleep(50)
        }
    }

    /**
     * One bounded CHUNKS_SAFE_DIAG line (tools/ci_failure_digest.py) with each engine's native state, so a
     * CI timeout says which wait failed and where the transfer stood. No paths, addresses or contents.
     */
    private fun safeDiagnostic(what: String): String {
        val engineStates = engines.snapshot().joinToString(" ") { engine ->
            "[" + engine.list().joinToString(" ") { s ->
                "${s.state} stopped=${s.stopped} meta=${s.metadataKnown} wanted=${s.wantedBytes} done=${s.doneBytes} " +
                    "peers=${s.peers} err=${s.error != null} files=" +
                    (engine.files(s.infoHash)?.joinToString(",") { "${it.index}:${it.wanted}:${it.doneBytes}" } ?: "none")
            } + "]"
        }
        return ("CHUNKS_SAFE_DIAG wait=$what $engineStates").replace(Regex("[^A-Za-z0-9 _=.,:/\\[\\]-]"), "_").take(300)
    }

    private fun flushSelected(engine: LocalTorrentEngine, hash: String) {
        waitFor(what = "the selected files to verify") {
            engine.files(hash)?.filter { it.wanted }?.let { it.size == 2 && it.all { f -> f.doneBytes == f.sizeBytes } } == true
        }
        val status = requireNotNull(engine.status(hash))
        assertTrue("the verified selected files flush before readback", engine.flushVerifiedFilesForRead(
            hash, status.nativeReviewToken, status.savePath, requireNotNull(engine.files(hash)).filter { it.wanted }, 30_000L))
    }

    /**
     * The delivered file's bytes at its declared path. If it is not there, fail with one CHUNKS_SAFE_DIAG
     * line naming the engine-reported layout and what the destination holds (relative names only).
     */
    private fun readDelivered(engine: LocalTorrentEngine, hash: String, destination: File, name: String): ByteArray {
        val file = File(destination, "Set/$name")
        if (file.isFile) return file.readBytes()
        val reported = engine.files(hash)?.joinToString(",") { "${it.index}:${it.path}:${it.wanted}:${it.doneBytes}" }
        val held = destination.walkTopDown().filter { it != destination }
            .joinToString(",") { it.relativeTo(destination).path + (if (it.isFile) ":${it.length()}" else "/") }
        val savedAt = if (engine.status(hash)?.savePath == destination.absolutePath) "destination" else "elsewhere"
        fail("Delivered Set/$name is missing\n" + ("CHUNKS_SAFE_DIAG missing=Set/$name save=$savedAt engine=[$reported] disk=[$held]")
            .replace(Regex("[^A-Za-z0-9 _=.,:/\\[\\]-]"), "_").take(300))
        throw IllegalStateException()
    }

    private val names = listOf("a.bin", "b.bin", "c.bin")
    private lateinit var source: File

    private fun seeded(): Pair<LocalTorrentEngine, String> {
        source = File(temp.newFolder("seed"), "Set").apply { mkdirs() }
        for ((index, name) in names.withIndex())
            File(source, name).writeBytes(ByteArray(40_000).also { Random(index.toLong()).nextBytes(it) })
        val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val seeder = engine()
        val hash = (seeder.addStopped(torrent, source.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(hash).outcome)
        waitFor(what = "the seed") { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        return seeder to hash
    }

    private fun records(state: File) = File(state, "pending-magnets").listFiles()?.map { it.name }.orEmpty()

    @Test fun coldResumeConflictHoldsOnlyItsOwnRegistrationUntilTheOriginalFolderReturns() {
        val state = temp.newFolder("state")
        val first = engine(state)
        fun add(name: String): LocalTransferStatus {
            val file = File(temp.newFolder(name), "$name.bin").apply { writeBytes(ByteArray(65536)) }
            val definition = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            val row = (first.addStopped(definition, temp.newFolder("$name-place")) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, first.recheckStopped(row.infoHash).outcome)
            return row
        }
        val owned = add("held")
        val other = add("other")
        engines.retire(first)
        val key = owned.infoHash
        val folder = File(owned.savePath)
        val store = LocalPendingMagnets(File(state, "pending-magnets"))
        assertTrue(store.record(key, "magnet:?xt=urn:btih:$key", folder))
        val original = File(temp.root, "original")
        assertTrue(folder.renameTo(original))
        assertTrue(folder.mkdir())
        val cold = engine(state)
        val row = requireNotNull(cold.status(key))
        assertTrue(cold.restoreProblems.isNotEmpty())
        assertEquals(LocalCommandOutcome.REFUSED, cold.resume(key).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, cold.recheckStopped(key).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, cold.enqueuePausedDownload(row) { true })
        assertFalse(cold.removeKeepingData(key))
        assertTrue(requireNotNull(cold.status(key)).stopped)
        assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(other.infoHash).outcome)
        engines.retire(cold)
        assertTrue(store.present(key))
        assertTrue(folder.delete())
        assertTrue(original.renameTo(folder))
        val recovered = engine(state)
        assertFalse(store.present(key))
        assertEquals(LocalCommandOutcome.VERIFIED, recovered.resume(key).outcome)
    }

    @Test fun interruptedPromotionCanRetireOnlyTheSameSelectionEvenAtTheSameFolder() {
        val (seed, hash) = seeded()
        val state = temp.newFolder("checkpoint")
        val place = temp.newFolder("selected")
        val magnet = "magnet:?xt=urn:btih:$hash&so=1"
        val receiver = engine(state)
        assertTrue(receiver.addMagnet(magnet, place,
            listOf(InetSocketAddress("127.0.0.1", seed.listenPort())), autoStartAfterMetadata = false)
            is LocalAddResult.FetchingMetadata)
        waitFor(what = "selected metadata") {
            receiver.status(hash)?.let { it.stopped && it.metadataKnown } == true
        }
        assertTrue(receiver.saveResumeDataFor(hash))
        engines.retire(receiver)
        val pending = LocalPendingMagnets(File(state, "pending-magnets"))
        val digest = requireNotNull(pending.witness(LocalPendingMagnets.Entry(magnet, place)))
        // Recreate the crash boundary after a successful write, before retirement.
        LocalResumeStore.open(state, LocalResumeDirectoryInventory.prepare(state)).use { store ->
            val snapshot = requireNotNull(store.current(hash))
            assertFalse(LocalRetainedFileMap.Fields(snapshot).matchesMagnetRequest(digest, false))
            store.save(hash, requireNotNull(LocalRetainedFileMap.amend(snapshot, magnetWitness = digest)))
        }
        val changed = magnet.dropLast(1) + "2"
        assertTrue(pending.record(hash, changed, place))
        val conflict = engine(state)
        assertTrue(conflict.restoreProblems.isNotEmpty())
        assertTrue(pending.present(hash))
        assertEquals(LocalCommandOutcome.REFUSED, conflict.resume(hash).outcome)
        assertFalse(conflict.removeKeepingData(hash))
        engines.retire(conflict)
        assertTrue(pending.clearRejected(hash, changed, place))
        assertTrue(pending.record(hash, magnet, place))
        val recovered = engine(state)
        assertFalse(pending.present(hash))
        assertTrue(requireNotNull(recovered.status(hash)).stopped)
        assertEquals(listOf(false, true, false), recovered.files(hash)?.map { it.wanted })
    }

    @Test fun heldSelectionUsesCanonicalMergedRangesAndReadsOldBooleanHolds() {
        val empty = "de".toByteArray()
        val legacy = requireNotNull(LocalRetainedFileMap.amend(empty, selectionNeedsReview = true))
        assertTrue(LocalRetainedFileMap.Fields(legacy).needsSelectionReview)
        assertNull(LocalRetainedFileMap.Fields(legacy).heldSelection())
        val bits = requireNotNull(LocalMagnetSelection.parse("magnet:?so=0-100000,100001-200000,999999"))
        val saved = requireNotNull(LocalRetainedFileMap.amend(empty, selectionNeedsReview = true, requestedSelection = bits))
        assertEquals(bits, LocalRetainedFileMap.Fields(saved).heldSelection())
        assertNull(LocalMagnetSelection.parse("magnet:?so=0-200000"))
        assertNull(LocalMagnetSelection.restoredRanges("0-2, 1-4"))
    }

    @Test fun queuedSelectionCannotBeBypassedByExplicitStartOrCheckpoint() {
        val (seed, hash) = seeded()
        val state = temp.newFolder("queued-selection")
        val place = temp.newFolder("destination")
        val receiver = engine(state)
        assertTrue(receiver.addMagnet("magnet:?xt=urn:btih:$hash&so=1,7", place)
            is LocalAddResult.FetchingMetadata)
        val handles = LocalTorrentEngine::class.java.getDeclaredField("handles")
            .apply { isAccessible = true }.get(receiver)
        synchronized(receiver) {
            synchronized(handles) {
                assertTrue(receiver.connectPeer(hash, InetSocketAddress("127.0.0.1", seed.listenPort())))
                waitFor(what = "native metadata before the selection callback") {
                    receiver.status(hash)?.metadataKnown == true
                }
                val start = receiver.resume(hash)
                assertEquals(LocalCommandOutcome.REFUSED, start.outcome)
                assertTrue(start.refusalReason.orEmpty().contains("file selection"))
                assertEquals(false, receiver.saveResumeDataFor(hash, 0))
                assertEquals(0, receiver.checkpointChangedTransfers())
                assertEquals(0, receiver.saveResumeData(0))
                assertEquals(1, records(state).size)
            }
        }
        waitFor(what = "held selection after callback") {
            receiver.status(hash)?.let { it.stopped && it.selectionHeld } == true
        }
        assertTrue(receiver.saveResumeDataFor(hash))
        val cold = restart(receiver, state)
        assertTrue(requireNotNull(cold.status(hash)).selectionHeld)
        assertEquals(0L, cold.status(hash)?.payloadDownloadedBytes)
        assertEquals(listOf(false, true, false), cold.files(hash)?.map { it.wanted })
    }

    @Test fun missingSelectionWarningSurvivesMetadataPromotionUntilExplicitStart() {
        val (seed, hash) = seeded()
        val state = temp.newFolder("held-state")
        val place = temp.newFolder("held-files")
        val receiver = engine(state)
        assertTrue(receiver.addMagnet("magnet:?xt=urn:btih:$hash&so=1,7", place,
            listOf(InetSocketAddress("127.0.0.1", seed.listenPort())), autoStartAfterMetadata = true)
            is LocalAddResult.FetchingMetadata)
        waitFor(what = "held selection") {
            receiver.status(hash)?.let { it.stopped && it.metadataKnown && it.deferredStartNotice != null } == true
        }
        assertTrue(receiver.saveResumeDataFor(hash))
        assertTrue(records(state).isEmpty())
        val restored = restart(receiver, state)
        val row = requireNotNull(restored.status(hash))
        assertTrue(row.stopped)
        assertEquals(0L, row.payloadDownloadedBytes)
        assertTrue(requireNotNull(row.deferredStartNotice).contains("Review files in Details"))
        assertEquals(listOf(false, true, false), restored.files(hash)?.map { it.wanted })
        assertTrue(restored.saveResumeDataFor(hash))
        val reopened = restart(restored, state)
        assertTrue(requireNotNull(reopened.status(hash)?.deferredStartNotice).contains("Missing indices · 7"))
        assertEquals(LocalCommandOutcome.VERIFIED, reopened.resume(hash).outcome)
        assertNull(reopened.status(hash)?.deferredStartNotice)
        assertEquals(LocalCommandOutcome.VERIFIED, reopened.pause(hash).outcome)
        assertTrue(reopened.saveResumeDataFor(hash))
        assertNull(requireNotNull(restart(reopened, state).status(hash)).deferredStartNotice)
    }

    @Test fun base32PendingTopicsKeepOriginalRequestAndRefuseDuplicateHexAliases() {
        val state = temp.newFolder("base32-state")
        val place = temp.newFolder("base32-place")
        val local = engine(state)
        val hash = "ab".repeat(20)
        val uri = "magnet:?xt=urn:btih:VOV2XK5LVOV2XK5LVOV2XK5LVOV2XK5L&xt=urn:btmh:1220${"cd".repeat(32)}&so=2-5"
        val store = LocalPendingMagnets(File(state, "pending-magnets"))
        for (extra in listOf("&xt=urn:btih:$hash", "&%78t=urn%3Abtih%3A$hash")) {
            assertTrue(local.addMagnet(uri + extra, place) is LocalAddResult.Refused)
            assertTrue(records(state).isEmpty())
        }
        assertTrue(local.addMagnet(uri, place) is LocalAddResult.FetchingMetadata)
        assertEquals(uri, store.saved(hash)?.magnet)
        assertTrue(local.addMagnet("magnet:?xt=urn:btih:$hash", place) is LocalAddResult.Refused)
        val cold = restart(local, state)
        val row = requireNotNull(cold.status(hash))
        assertTrue(row.stopped)
        assertEquals(uri, store.saved(hash)?.magnet)
        val request = requireNotNull(cold.pendingRequest(hash, row.nativeReviewToken, row.savePath))
        assertEquals("cd".repeat(32), request.proposedV2)
        assertEquals("2-5", request.indices)
        assertNull(cold.exportMagnetWithoutMetadata(hash))
    }

    @Test fun pendingCopyNeverDropsASecondTopicOrSelectionOrExportsAChangedRequest() {
        val state = temp.newFolder("export")
        val place = temp.newFolder("destination")
        val local = engine(state)
        val ordinary = "ab".repeat(20)
        val hybrid = "bc".repeat(20)
        val subset = "cd".repeat(20)
        val original = "magnet:?xt=urn:btih:$ordinary"
        for (uri in listOf(original, "magnet:?xt=urn:btih:$hybrid&xt=urn:btmh:1220${"ef".repeat(32)}",
            "magnet:?xt=urn:btih:$subset&so=1")) {
            assertTrue(local.addMagnet(uri, place) is LocalAddResult.FetchingMetadata)
        }
        val restored = restart(local, state)
        assertTrue(io.github.gamesbyian.chunks.pendingBatchDestination(restored, ordinary))
        assertFalse(io.github.gamesbyian.chunks.pendingBatchDestination(restored, hybrid))
        assertFalse(io.github.gamesbyian.chunks.pendingBatchDestination(restored, subset))
        assertTrue(restored.exportMagnetWithoutMetadata(ordinary) != null)
        assertNull(restored.exportMagnetWithoutMetadata(hybrid))
        assertNull(restored.exportMagnetWithoutMetadata(subset))
        val store = LocalPendingMagnets(File(state, "pending-magnets"))
        assertTrue(store.clearRejected(ordinary, original, place))
        assertTrue(store.record(ordinary, "$original&so=1", place))
        assertNull(restored.exportMagnetWithoutMetadata(ordinary))
        assertEquals(3, restored.list().count { it.stopped })
    }

    @Test fun hybridReviewNeedsEverySavedTopicAndTheLiveSelection() {
        val state = temp.newFolder("hybrid")
        val place = temp.newFolder("destination")
        val hash = "ab".repeat(20)
        val second = "cd".repeat(32)
        val magnet = "magnet:?xt=urn:btih:$hash&xt=urn:btmh:1220$second&so=4,2-3,7"
        val local = engine(state)
        val added = local.addMagnet(magnet, place) as LocalAddResult.FetchingMetadata
        fun review() = local.pendingRequest(hash, added.status.nativeReviewToken, place.path)
        val request = requireNotNull(review())
        assertEquals(hash, request.v1)
        assertEquals(second, request.proposedV2)
        assertEquals("2-4, 7", request.indices)
        val store = LocalPendingMagnets(File(state, "pending-magnets"))
        assertTrue(store.clearRejected(hash, magnet, place))
        assertNull(review())
        val changed = magnet.replace(second, "ef".repeat(32))
        assertTrue(store.record(hash, changed, place))
        assertNull(review())
        assertTrue(store.clearRejected(hash, changed, place))
        val differentSelection = magnet.replace("4,2-3,7", "0")
        assertTrue(store.record(hash, differentSelection, place))
        assertNull(review())
        assertFalse(local.removeKeepingData(hash))
        assertEquals(differentSelection, store.saved(hash)?.magnet)
        assertTrue(store.clearRejected(hash, differentSelection, place))
        val changedAddress = "$magnet&tr=https%3A%2F%2Fexample.org%2Fannounce"
        assertTrue(store.record(hash, changedAddress, place))
        assertNull(review())
        assertFalse(local.removeKeepingData(hash))
        assertEquals(changedAddress, store.saved(hash)?.magnet)
    }

    @Test fun invalidSelectionCannotDispatchOrBroadenOnRestore() {
        val state = temp.newFolder("selection-state")
        val place = temp.newFolder("selection-place")
        val hash = "b".repeat(40)
        val magnet = "magnet:?xt=urn:btih:$hash"
        val local = engine(state)
        for (value in listOf("so=%", "so", "so=", "so=3-1", "so=0&%73o=2", "so=0-200000")) {
            assertTrue(local.addMagnet("$magnet&$value", place, autoStartAfterMetadata = true) is LocalAddResult.Refused)
            assertNull(local.status(hash))
            assertTrue(records(state).isEmpty())
        }
        assertTrue(LocalPendingMagnets(File(state, "pending-magnets")).record(hash, "$magnet&so=%", place))
        val restored = restart(local, state)
        assertNull(restored.status(hash))
        assertEquals(listOf("$hash.magnet"), records(state))
        assertEquals(1, restored.restoreProblems.size)
        assertFalse(restored.restoreProblems.single().contains(magnet))
        assertTrue(place.listFiles()!!.isEmpty())
    }

    @Test fun coldSelectionHoldNeedsCurrentFileApprovalBeforeCombinedStart() = kotlinx.coroutines.runBlocking {
        val (seed, hash) = seeded()
        val state = temp.newFolder("review-state")
        val receiver = engine(state)
        assertTrue(receiver.addMagnet("magnet:?xt=urn:btih:$hash&so=1,7", temp.newFolder("review-files"),
            listOf(InetSocketAddress("127.0.0.1", seed.listenPort())), autoStartAfterMetadata = true)
            is LocalAddResult.FetchingMetadata)
        waitFor(what = "held selection") { receiver.status(hash)?.let { it.stopped && it.selectionHeld } == true }
        assertTrue(receiver.saveResumeDataFor(hash))
        val cold = restart(receiver, state)
        val row = requireNotNull(cold.status(hash))
        assertTrue(row.selectionHeld)
        assertEquals(LocalCommandOutcome.REFUSED, cold.enqueuePausedDownload(row) { true })
        val evidence = mutableListOf<String>()
        val start = LocalCapacityStartReview(cold, hash, setOf(hash), { true }, { true }, evidence,
            ProtocolOperationReceiptOwner(), generation = row.nativeReviewToken)
        val confirm = LocalCapacityStartReview.Approval(emptyMap(), emptySet(), false, confirmFiles = true)
        var prompts = 0
        assertEquals(LocalCommandOutcome.REFUSED, start.start {
            prompts++
            assertEquals(listOf(false, true, false), requireNotNull(it.heldFiles).map { file -> file.wanted })
            null
        })
        assertEquals(LocalCommandOutcome.REFUSED, start.start {
            prompts++
            assertEquals(LocalCommandOutcome.VERIFIED, cold.setFileWanted(hash, cold.reviewFile(hash, 0), true))
            confirm
        })
        assertTrue(requireNotNull(cold.status(hash)).stopped)
        val outcome = start.start {
            prompts++
            assertEquals(listOf(true, true, false), requireNotNull(it.heldFiles).map { file -> file.wanted })
            confirm
        }
        assertEquals(3, prompts)
        assertEquals(evidence.toString(), LocalCommandOutcome.VERIFIED, outcome)
        assertFalse(requireNotNull(cold.status(hash)).selectionHeld)
    }

    @Test fun cancelAutomaticStartKeepsFetchingSelectedMetadataButNeverPausesALaterStart() {
        val (seeder, hash) = seeded()
        val local = engine(temp.newFolder("state"))
        val folder = temp.newFolder("destination")
        val pending = local.addMagnet("magnet:?xt=urn:btih:$hash&so=0,2", folder,
            autoStartAfterMetadata = true) as LocalAddResult.FetchingMetadata
        val token = pending.status.nativeReviewToken
        assertFalse(local.cancelPendingStart(hash, "stale", folder.path))
        assertFalse(local.cancelPendingStart(hash, token, temp.root.path))
        assertTrue(requireNotNull(local.pendingRequest(hash, token, folder.path)).startRequested)
        assertTrue(local.cancelPendingStart(hash, token, folder.path))
        assertFalse(local.cancelPendingStart(hash, token, folder.path))
        assertFalse(requireNotNull(local.pendingRequest(hash, token, folder.path)).startRequested)
        assertFalse(requireNotNull(local.status(hash)).stopped)
        assertTrue(local.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor(what = "selected metadata held before payload") {
            local.status(hash)?.let { it.metadataKnown && it.stopped && it.wantedBytes > 0 } == true
        }
        assertEquals(0L, requireNotNull(local.status(hash)).doneBytes)
        assertEquals(listOf(true, false, true), local.files(hash)!!.sortedBy { it.index }.map { it.wanted })
        assertEquals(LocalCommandOutcome.VERIFIED, local.resume(hash).outcome)
        assertFalse(local.cancelPendingStart(hash, token, folder.path))
        assertFalse(requireNotNull(local.status(hash)).stopped)
    }

    @Test fun aMagnetStillFetchingMetadataComesBackStoppedAndThenDeliversItsSelection() {
        val (seeder, hash) = seeded()
        val state = temp.newFolder("state")
        val destination = temp.newFolder("dest")
        var leecher = engine(state)
        val orderId = "d".repeat(32)
        // No peers: metadata cannot arrive before the restart.
        assertTrue(leecher.addMagnet("magnet:?xt=urn:btih:$hash&dn=Set&so=0,2", destination,
            autoStartAfterMetadata = true, orderId = orderId) is LocalAddResult.FetchingMetadata)
        assertEquals(listOf("$hash.magnet"), records(state))
        val old = requireNotNull(leecher.status(hash)).nativeReviewToken
        val original = requireNotNull(leecher.pendingRequest(hash, old, destination.path))
        assertTrue(original.startRequested)
        assertEquals("0, 2", original.indices)
        assertNull(original.proposedV2)
        leecher = restart(leecher, state)

        val restored = requireNotNull(leecher.status(hash)) { "the fetching magnet was dropped by the restart" }
        assertTrue("restored jobs come back stopped", restored.stopped)
        assertFalse(restored.metadataKnown)
        assertNull(leecher.orderCheckpoint(restored)?.confirmedId)
        assertEquals(destination.absolutePath, restored.savePath)
        assertNull(leecher.pendingRequest(hash, old, destination.path))
        assertNull(leecher.pendingRequest(hash, restored.nativeReviewToken, state.path))
        val recovered = requireNotNull(leecher.pendingRequest(hash, restored.nativeReviewToken, destination.path))
        assertEquals(original.indices, recovered.indices)
        assertFalse(recovered.startRequested)
        assertTrue(leecher.restoreProblems.isEmpty())

        // Start on a stopped magnet means "start once metadata arrives", as for any stopped magnet.
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor(what = "the selected files") {
            leecher.status(hash)?.let { it.metadataKnown && it.wantedBytes > 0 && it.doneBytes == it.wantedBytes } == true
        }
        assertEquals("the so= selection survived the restart",
            listOf(true, false, true), leecher.files(hash)!!.sortedBy { it.index }.map { it.wanted })
        // so= names torrent file indices; the builder's file order follows the directory listing, which
        // differs between file systems, so the expected names come from the torrent's own index order.
        val selected = leecher.files(hash)!!.filter { it.wanted }.map { it.path.substringAfter("Set/") }
        // As the app's own reads do, flush libtorrent's file writes for exactly the verified selected
        // files before reading them back; native writes are not guaranteed visible on disk before that.
        flushSelected(leecher, hash)
        for (name in selected)
            assertArrayEquals(File(source, name).readBytes(), readDelivered(leecher, hash, destination, name))

        // Once a snapshot with metadata is durable, the resume store owns the job.
        assertNull(leecher.pendingRequest(hash, restored.nativeReviewToken, destination.path))
        waitFor(what = "the pending record to retire") { records(state).isEmpty() }
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.pause(hash).outcome)
        assertTrue(leecher.saveResumeDataFor(hash))
        leecher = restart(leecher, state)
        val again = requireNotNull(leecher.status(hash))
        assertTrue(again.metadataKnown)
        assertEquals(orderId, leecher.orderCheckpoint(again)?.confirmedId)
        assertNull(leecher.orderCheckpoint(restored)?.confirmedId)
        assertTrue(leecher.restoreProblems.isEmpty())
        assertTrue(records(state).isEmpty())
    }

    @Test fun substitutedDestinationBeforeMetadataArrivalCannotReleaseAutomaticStartOrSaveOverTheIntent() {
        val (seeder, hash) = seeded()
        val state = temp.newFolder("state")
        val place = temp.newFolder("place")
        val local = engine(state)
        val magnet = "magnet:?xt=urn:btih:$hash&so=0,2"
        assertTrue(local.addMagnet(magnet, place, autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        val original = File(temp.root, "original")
        assertTrue(place.renameTo(original))
        assertTrue(place.mkdir())
        assertTrue(local.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor(what = "metadata held after a folder change") {
            local.status(hash)?.let { it.metadataKnown && it.stopped && it.error?.contains("original folder") == true } == true
        }
        assertFalse(local.saveResumeDataFor(hash))
        assertFalse(local.removeKeepingData(hash))
        assertTrue(place.listFiles()!!.isEmpty())
        assertEquals(listOf("$hash.magnet"), records(state))
        engines.retire(local)
        assertTrue(place.delete())
        assertTrue(original.renameTo(place))
        val restored = requireNotNull(engine(state).status(hash))
        assertTrue(restored.stopped)
        assertFalse(restored.metadataKnown)
    }

    @Test fun aRemovedFetchingMagnetDoesNotComeBack() {
        val state = temp.newFolder("state")
        val hash = "cd".repeat(20)
        var engine = engine(state)
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$hash", temp.newFolder("dest")) is LocalAddResult.FetchingMetadata)
        assertTrue(engine.removeKeepingData(hash))
        assertTrue(records(state).isEmpty())
        engine = restart(engine, state)
        assertNull(engine.status(hash))
        assertTrue(engine.restoreProblems.isEmpty())
    }

    @Test fun removalRecordsOnlyAConfirmedV1PendingRequest() {
        val state = temp.newFolder("pending-removal")
        val place = temp.newFolder("remove-destination")
        val device = engine(state)
        val first = "cd".repeat(20)
        val hybrid = "ef".repeat(20)
        val v2 = "12".repeat(32)
        assertTrue(device.addMagnet("magnet:?xt=urn:btih:$first", place) is LocalAddResult.FetchingMetadata)
        assertTrue(device.addMagnet("magnet:?xt=urn:btih:$hybrid&xt=urn:btmh:1220$v2", place) is LocalAddResult.FetchingMetadata)
        val previous = TransferActionLog.sink
        val requested = mutableListOf<String>()
        val settled = mutableListOf<TransferActionResult>()
        TransferActionLog.sink = object : TransferActionLog.Sink {
            override fun requested(environment: String, identity: String, kind: TransferActionKind,
                                   origin: TransferActionOrigin): Long? {
                if (kind != TransferActionKind.REMOVE) return null
                requested += identity
                return 1
            }
            override fun settled(id: Long, result: TransferActionResult) { settled += result }
        }
        try {
            for (hash in listOf(first, hybrid)) {
                val row = requireNotNull(device.status(hash))
                assertFalse(row.metadataKnown)
                assertTrue(device.removeKeepingDataIfMatching(hash, row.name, row.savePath, row.nativeReviewToken))
            }
            assertEquals(listOf(first), requested)
            assertEquals(listOf(TransferActionResult.ACCEPTED), settled)
        } finally {
            TransferActionLog.sink = previous
        }
    }

    @Test fun aRestoredMagnetWhoseFolderIsGoneIsReportedAndItsRecordKept() {
        val state = temp.newFolder("state")
        val hash = "ef".repeat(20)
        val destination = temp.newFolder("gone")
        var engine = engine(state)
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$hash", destination) is LocalAddResult.FetchingMetadata)
        engines.retire(engine)
        assertTrue(destination.delete())
        engine = engine(state)
        assertNull(engine.status(hash))
        assertEquals(1, engine.restoreProblems.size)
        assertTrue(engine.restoreProblems.single(), engine.restoreProblems.single().contains(hash.take(12)))
        assertEquals("never deleted on a failed restore", listOf("$hash.magnet"), records(state))
    }

    @Test fun returningFolderAllowsOneReviewedStoppedRegistrationWithoutRestartOrReplay() {
        val state = temp.newFolder("returning")
        val folder = temp.newFolder("removable")
        val hash = "de".repeat(20)
        val v2 = "fe".repeat(32)
        val magnet = "magnet:?xt=urn:btih:$hash&xt=urn:btmh:1220$v2&so=1,3"
        val store = LocalPendingMagnets(File(state, "pending-magnets"))
        assertTrue(store.record(hash, magnet, folder))
        val record = File(state, "pending-magnets/$hash.magnet")
        val bytes = record.readBytes()
        val offline = File(temp.root, "offline")
        check(folder.renameTo(offline))
        val cold = engine(state)
        assertTrue(cold.returningMagnets().isEmpty())
        check(offline.renameTo(folder))
        val review = cold.returningMagnets().single()
        assertEquals(v2, review.request.proposedV2)
        assertEquals("1, 3", review.request.indices)
        assertTrue(cold.list().isEmpty())
        check(folder.renameTo(offline))
        check(folder.mkdir())
        assertEquals(LocalCommandOutcome.REFUSED, cold.registerReturnedMagnet(review))
        check(folder.delete())
        check(offline.renameTo(folder))
        assertTrue(store.clearRejected(hash, magnet, folder))
        assertTrue(store.record(hash, "$magnet&dn=other", folder))
        assertTrue(cold.returningMagnets().isEmpty())
        assertEquals(LocalCommandOutcome.REFUSED, cold.registerReturnedMagnet(review))
        assertTrue(cold.list().isEmpty())
        record.writeBytes(bytes)
        assertEquals(LocalCommandOutcome.VERIFIED, cold.registerReturnedMagnet(review))
        assertEquals(LocalCommandOutcome.REFUSED, cold.registerReturnedMagnet(review))
        assertTrue(cold.restoreProblems.isEmpty())
        assertTrue(cold.returningMagnets().isEmpty())
        val row = cold.list().single()
        assertTrue(row.stopped && !row.metadataKnown)
        assertEquals(folder.path, row.savePath)
        assertFalse(requireNotNull(cold.pendingRequest(hash, row.nativeReviewToken, folder.path)).startRequested)
        assertArrayEquals(bytes, record.readBytes())
        val reopened = restart(cold, state)
        assertEquals(LocalCommandOutcome.REFUSED, reopened.registerReturnedMagnet(review))
        assertTrue(reopened.list().single().stopped)
    }

    @Test fun replacedFolderAtSamePathCannotReceiveOrRetirePendingMagnet() {
        val state = temp.newFolder("state")
        val hash = "ba".repeat(20)
        val destination = temp.newFolder("place")
        val magnet = "magnet:?xt=urn:btih:$hash&so=1-2"
        val first = engine(state)
        assertTrue(first.addMagnet(magnet, destination) is LocalAddResult.FetchingMetadata)
        engines.retire(first)
        val saved = File(state, "pending-magnets/$hash.magnet")
        val bytes = saved.readBytes()
        val original = File(temp.root, "original")
        assertTrue(destination.renameTo(original))
        assertTrue(destination.mkdir())
        val held = engine(state)
        assertNull(held.status(hash))
        assertEquals(1, held.restoreProblems.size)
        assertFalse(LocalPendingMagnets(saved.parentFile).clearRejected(hash, magnet, destination))
        assertTrue(destination.listFiles()!!.isEmpty())
        assertArrayEquals(bytes, saved.readBytes())
        engines.retire(held)
        assertTrue(destination.delete())
        assertTrue(original.renameTo(destination))
        val recovered = engine(state)
        assertTrue(requireNotNull(recovered.status(hash)).stopped)
        assertArrayEquals(bytes, saved.readBytes())
    }

    @Test fun checksummedV2PendingRecordStillReopensStoppedWithoutRewrite() {
        val state = temp.newFolder("state")
        val pending = File(state, "pending-magnets").apply { check(mkdir()) }
        val place = temp.newFolder("place")
        val hash = "da".repeat(20)
        val magnet = "magnet:?xt=urn:btih:$hash&so=1"
        val base64 = java.util.Base64.getEncoder()
        fun field(value: String) = base64.encodeToString(value.toByteArray())
        val body = "chunks-pending-magnet-v2\n${field(magnet)}\n${field(place.path)}\n"
        val checksum = java.security.MessageDigest.getInstance("SHA-256").digest(body.toByteArray())
        val bytes = (body + base64.encodeToString(checksum) + "\n").toByteArray()
        val saved = File(pending, "$hash.magnet").apply { writeBytes(bytes) }
        assertTrue(requireNotNull(engine(state).status(hash)).stopped)
        assertArrayEquals(bytes, saved.readBytes())
    }

    @Test fun aMisfiledPendingRecordCannotRegisterAnotherJobOrBeOverwrittenByAnotherAdd() {
        val state = temp.newFolder("state")
        val pending = File(state, "pending-magnets")
        val place = temp.newFolder("place")
        val expected = "ab".repeat(20)
        val other = "cd".repeat(20)
        val store = LocalPendingMagnets(pending)
        assertTrue(store.record(other, "magnet:?xt=urn:btih:$other", place))
        val record = File(pending, "$expected.magnet")
        assertTrue(File(pending, "$other.magnet").renameTo(record))
        val original = record.readBytes()
        val engine = engine(state)
        assertEquals(1, engine.restoreProblems.size)
        assertTrue(engine.list().isEmpty())
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$expected", place) is LocalAddResult.Refused)
        assertTrue(engine.list().isEmpty())
        assertArrayEquals(original, record.readBytes())
    }

    @Test fun proposedPairCannotStandInForMetadataOrResumeDigestReadback() {
        val store = LocalPendingMagnets(temp.newFolder("pending"))
        val place = temp.newFolder("place")
        val key = "ab".repeat(20)
        val v2 = "cd".repeat(32)
        val owner = io.github.gamesbyian.chunks.model.TorrentIdentity(key, v2)
        val magnet = "magnet:?xt=urn:btih:$key&xt=urn:btmh:1220$v2"
        assertTrue(store.record(key, magnet, place))
        val witness = requireNotNull(store.witness(requireNotNull(store.saved(key))))
        val changed = owner.copy(v2 = v2.dropLast(1) + "e")
        assertFalse(store.current(key, witness, place, owner, changed, owner))
        assertFalse(store.current(key, witness, place, owner, owner, changed))
        assertFalse(store.current(key, witness, place, owner, owner, owner.copy(v1 = null)))
        assertTrue(store.current(key, witness, place, owner, owner, owner))
        assertEquals(magnet, store.saved(key)?.magnet)
    }

    @Test fun pendingHybridRetirementRequiresEveryTopicAndTheOriginalPlace() {
        val store = LocalPendingMagnets(temp.newFolder("pending"))
        val place = temp.newFolder("place")
        val identity = io.github.gamesbyian.chunks.model.TorrentIdentity("ab".repeat(20), "cd".repeat(32))
        val key = requireNotNull(identity.v1)
        val magnet = "magnet:?xt=urn:btih:$key&xt=urn:btmh:1220${identity.v2}"
        assertTrue(store.record(key, magnet, place))
        assertFalse(store.clearMatching(key, identity.copy(v2 = null), place))
        assertFalse(store.clearMatching(key, identity.copy(v2 = "cd".repeat(31) + "ef"), place))
        assertFalse(store.clearMatching(key, identity, temp.newFolder("elsewhere")))
        assertEquals(magnet, store.all().single().second?.magnet)
        assertTrue(store.clearMatching(key, identity, place))
        assertTrue(store.all().isEmpty())
    }

    @Test fun anUnreadableRecordIsReportedNotDeleted() {
        val state = temp.newFolder("state")
        val hash = "12".repeat(20)
        File(state, "pending-magnets").mkdirs()
        File(state, "pending-magnets/$hash.magnet").writeText("not a record")
        val engine = engine(state)
        assertNull(engine.status(hash))
        assertEquals(1, engine.restoreProblems.size)
        assertEquals(listOf("$hash.magnet"), records(state))
    }

    @Test fun withoutEngineStateNothingIsRecorded() {
        val engine = engine()
        val hash = "34".repeat(20)
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$hash", temp.newFolder("dest")) is LocalAddResult.FetchingMetadata)
        assertNull(LocalPendingMagnets(null).all().firstOrNull())
    }

    @Test fun lossOfDirectorySyncAfterCommitIsUncertainAndDoesNotGrantAnotherWrite() {
        val dir = temp.newFolder("pending")
        val store = LocalPendingMagnets(dir) { throw java.io.IOException("lost sync") }
        val place = temp.newFolder("place")
        val key = "cd".repeat(20)
        val magnet = "magnet:?xt=urn:btih:$key&so=0"
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { store.record(key, magnet, place) }
        val reopened = LocalPendingMagnets(dir)
        assertEquals(magnet, reopened.all().single().second?.magnet)
        assertFalse(reopened.record(key, magnet, place))
        assertFalse(reopened.clearRejected(key, magnet.dropLast(1) + "1", place))
        assertFalse(reopened.clearRejected(key, magnet, temp.newFolder("other")))
        assertTrue(reopened.clearRejected(key, magnet, place))
    }

    @Test fun aLinkedPendingDirectoryCannotSupplySaveOrRetireAMagnet() {
        val state = temp.newFolder("state")
        val actual = temp.newFolder("other-state")
        val place = temp.newFolder("place")
        val key = "ce".repeat(20)
        val magnet = "magnet:?xt=urn:btih:$key"
        assertTrue(LocalPendingMagnets(actual).record(key, magnet, place))
        val pending = File(state, "pending-magnets")
        java.nio.file.Files.createSymbolicLink(pending.toPath(), actual.toPath())
        val store = LocalPendingMagnets(pending)
        assertNull(store.inventory())
        assertFalse(store.clearRejected(key, magnet, place))
        val next = "aa".repeat(20)
        assertFalse(store.record(next, "magnet:?xt=urn:btih:$next", place))
        val engine = engine(state)
        assertTrue(engine.list().isEmpty())
        assertEquals(1, engine.restoreProblems.size)
        assertEquals(magnet, LocalPendingMagnets(actual).all().single().second?.magnet)
    }

    @Test fun aDecodableChangedPlaceOrHybridSuffixCannotRestoreOrRetire() {
        val state = temp.newFolder("state")
        val pending = File(state, "pending-magnets")
        val place = temp.newFolder("place")
        val other = temp.newFolder("other")
        val store = LocalPendingMagnets(pending)
        for (changePlace in listOf(false, true)) {
            val key = (if (changePlace) "aa" else "bb").repeat(20)
            val v2 = "cd".repeat(32)
            val magnet = "magnet:?xt=urn:btih:$key&xt=urn:btmh:1220$v2&so=0-2"
            assertTrue(store.record(key, magnet, place))
            val record = File(pending, "$key.magnet")
            val changed = record.readLines().toMutableList()
            val otherV2 = if (changePlace) v2 else v2.dropLast(1) + "e"
            val otherPlace = if (changePlace) other else place
            val field = if (changePlace) 2 else 1
            val text = if (changePlace) other.path else magnet.replace(v2, otherV2)
            val encoded = java.util.Base64.getEncoder().encodeToString(text.toByteArray())
            assertEquals(changed[field].length, encoded.length)
            changed[field] = encoded
            record.writeText(changed.joinToString("\n", postfix = "\n"))
            assertNull(store.all().single { it.first == key }.second)
            assertFalse(store.clearMatching(key, io.github.gamesbyian.chunks.model.TorrentIdentity(key, otherV2), otherPlace))
        }
        val engine = engine(state)
        assertEquals(2, engine.restoreProblems.size)
        assertTrue(engine.list().isEmpty())
        assertEquals(2, records(state).size)
    }

    @Test fun legacyTopicSelectionAndPlaceStayStoppedAndByteExactUntilExplicitRetirement() {
        val state = temp.newFolder("state")
        val pending = File(state, "pending-magnets").apply { check(mkdir()) }
        val place = temp.newFolder("place")
        val key = "ab".repeat(20)
        val magnet = "magnet:?xt=urn:btih:$key&dn=original&so=1-2"
        fun field(value: String) = java.util.Base64.getEncoder().encodeToString(value.toByteArray())
        val bytes = "chunks-pending-magnet-v1\n${field(magnet)}\n${field(place.path)}\n".toByteArray()
        val record = File(pending, "$key.magnet").apply { writeBytes(bytes) }
        val engine = engine(state)
        assertTrue(engine.restoreProblems.isEmpty())
        val row = requireNotNull(engine.status(key))
        assertTrue(row.stopped)
        assertEquals(place.path, row.savePath)
        assertEquals(magnet, LocalPendingMagnets(pending).all().single().second?.magnet)
        assertArrayEquals(bytes, record.readBytes())
        assertTrue(engine.removeKeepingDataIfMatching(key, row.name, row.savePath, row.nativeReviewToken))
        assertFalse(record.exists())
    }

    @Test fun aMagnetWithoutANameCanBeRemovedOnlyByItsOwnReview() {
        val engine = engine(temp.newFolder("state"))
        val key = "bc".repeat(20)
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$key", temp.newFolder("nameless")) is LocalAddResult.FetchingMetadata)
        val row = requireNotNull(engine.status(key))
        assertEquals("", row.name)
        assertFalse(engine.removeKeepingDataIfMatching(key, "Another", row.savePath, row.nativeReviewToken))
        assertFalse(engine.removeKeepingDataIfMatching(key, "", row.savePath, "another review"))
        assertFalse(engine.removeKeepingDataIfMatching(key, "", row.savePath, ""))
        assertEquals(row.nativeReviewToken, engine.status(key)?.nativeReviewToken)
        assertTrue(engine.removeKeepingDataIfMatching(key, row.name, row.savePath, row.nativeReviewToken))
        assertEquals(null, engine.status(key))
    }
}
