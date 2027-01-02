package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalDataBudget
import io.github.gamesbyian.chunks.LocalDataBudgetPolicy
import io.github.gamesbyian.chunks.LocalDataBudgetStore
import io.github.gamesbyian.chunks.LocalSpaceGuard
import io.github.gamesbyian.chunks.LocalSpaceGuardPolicy
import io.github.gamesbyian.chunks.LocalSpaceGuardStore
import io.github.gamesbyian.chunks.pauseJournalKey
import io.github.gamesbyian.chunks.recheckDetail
import io.github.gamesbyian.chunks.AnnotationType
import io.github.gamesbyian.chunks.TransferAnnotation
import io.github.gamesbyian.chunks.snapshotPriorities
import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.boundLocalDetailTarget
import io.github.gamesbyian.chunks.restoreCombinedDetailTarget
import io.github.gamesbyian.chunks.definitionRecoveryTarget
import io.github.gamesbyian.chunks.belongsToStoppedTransfer
import io.github.gamesbyian.chunks.LocalEngineService
import io.github.gamesbyian.chunks.LocalServicePauseBudget
import io.github.gamesbyian.chunks.FinishInOrderController
import io.github.gamesbyian.chunks.FinishInOrderStore
import io.github.gamesbyian.chunks.localRecordIdentity
import io.github.gamesbyian.chunks.reviewShareMode
import io.github.gamesbyian.chunks.verifiedDiscovery
import io.github.gamesbyian.chunks.verifiedWebSeeds
import io.github.gamesbyian.chunks.LocalStoppedSwarmReview
import io.github.gamesbyian.chunks.watchdogRegistration
import io.github.gamesbyian.chunks.LocalRenamedFileCheck
import io.github.gamesbyian.chunks.checkV2Disk
import io.github.gamesbyian.chunks.reviewV2Files
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Use the actual verified resume database required for pure v2 registration. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalV2DiskCheckTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() {
        DesktopLibtorrent.ensureLoaded()
        io.github.gamesbyian.chunks.clearLocalMutationFence()
    }
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }

    @Test fun aHeldHybridDefinitionKeepsEveryAddressAndNothingElse() {
        val key = "0123456789abcdef"
        val payload = ByteArray(40_000) { 7 }
        val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.buildForShare(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request("film.bin", listOf(
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("film.bin"), payload.size.toLong()) { payload.inputStream() }),
                trackerTiers = listOf(listOf("https://one.example/$key/announce"), listOf("udp://two.example:6969/announce")),
                webSeeds = listOf("https://seed.example/$key/film.bin"), comment = "written by me", pieceLength = 16384, hybrid = true), false).torrent
        val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(built).identity
        val engine = engine(temp.newFolder())
        val added = engine.addStoppedChecked(built, temp.newFolder(), identity) as LocalAddResult.AddedStopped
        val port = io.github.gamesbyian.chunks.EngineLocalDetailsPort(engine)
        val reviewed = requireNotNull(port.verifiedInfohashes(added.status.infoHash))
        assertEquals(identity, reviewed.identity)
        val share = requireNotNull(io.github.gamesbyian.chunks.V2AddressedShare.read(port, reviewed))
        val copy = share.document
        val kept = requireNotNull(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.shareAddresses(copy))
        assertEquals(listOf("https://one.example/$key/announce", "udp://two.example:6969/announce"), kept.trackers)
        assertEquals(listOf("https://seed.example/$key/film.bin"), kept.seeds)
        assertEquals(identity, io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(copy).identity)
        assertFalse(copy.toString(Charsets.ISO_8859_1).contains("written by me"))
        assertFalse(share.disclosure.orEmpty(), share.disclosure.orEmpty().contains(key))
        assertTrue(share.sensitiveMagnet(copy).orEmpty().contains("&tr=https%3A%2F%2Fone.example%2F$key%2Fannounce"))
        assertTrue(io.github.gamesbyian.chunks.V2AddressedShare.read(port, reviewed.copy(nativeRegistration = "expired")) == null)
    }

    @Test fun storageAndDataHoldsRequireTheCompleteBoundOwner() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val storage = LocalSpaceGuardStore(app)
        val budget = LocalDataBudgetStore(app)
        assertTrue(storage.setSettings(LocalSpaceGuardPolicy.Settings(enabled = true)))
        assertTrue(budget.updateSettings { it.copy(enabled = true, meteredOnly = false) })
        val now = System.currentTimeMillis()
        val start = LocalDataBudgetPolicy.periodStart(now, 1, java.time.ZoneOffset.UTC)
        for (pure in listOf(true, false)) {
            val device = engine(temp.newFolder())
            val file = temp.newFile("source-$pure.bin").apply { writeBytes(ByteArray(65536).also { Random(23).nextBytes(it) }) }
            val definition = TorrentBuilder().path(file).pieceSize(16384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(definition).identity
            val added = device.addStoppedChecked(definition, temp.newFolder(), id) as LocalAddResult.AddedStopped
            val locator = added.status.infoHash
            val key = if (pure) requireNotNull(id.v2) else id.encode()
            fun startDownload(): LocalTransferStatus {
                assertEquals(LocalCommandOutcome.VERIFIED, device.resume(locator).outcome)
                val end = System.nanoTime() + 30_000_000_000L
                while (device.status(locator)?.state != LocalTransferState.DOWNLOADING) {
                    check(System.nanoTime() < end)
                    Thread.sleep(40)
                }
                return requireNotNull(device.exactStatus(id))
            }
            val running = startDownload()
            assertEquals(key, running.pauseJournalKey())
            val full = requireNotNull(id.v2)
            val other = running.copy(verifiedV2Identity = id.copy(v2 = full.dropLast(1) + if (full.last() == 'a') "b" else "a"))
            val pending = running.copy(metadataKnown = false, identityUnresolved = true, verifiedV2Identity = null)
            assertTrue(pending.pauseJournalKey() != key && pending.pauseJournalKey() != locator)
            assertTrue(storage.writeMarks(mapOf(locator to LocalSpaceGuardPolicy.Mark.OVERRIDE), 0))
            val low = LocalSpaceGuard.Port { reviewed ->
                assertFalse(LocalSpaceGuard.mayPause(storage, other) { 0L })
                device.pauseIfMatching(reviewed) { LocalSpaceGuard.mayPause(storage, it) { 0L } }.outcome
            }
            assertEquals(0, LocalSpaceGuard.tick(storage, low, listOf(running, other)) { 0L }.newlyHeld)
            assertTrue(storage.writeMarks(mapOf(locator to LocalSpaceGuardPolicy.Mark.OVERRIDE), 0))
            assertEquals(1, LocalSpaceGuard.tick(storage, low, device.list()) { 0L }.newlyHeld)
            assertEquals(mapOf(key to LocalSpaceGuardPolicy.Mark.HELD), LocalSpaceGuardStore(app).read().marks)
            assertTrue(requireNotNull(device.exactStatus(id)).stopped)
            startDownload()
            val state = budget.read()
            val usage = LocalDataBudgetPolicy.Usage(start, state.settings.limitBytes, mapOf(locator to 77L), now, start)
            assertTrue(budget.writeIfCurrent(state, usage, mapOf(locator to LocalDataBudgetPolicy.Mark.OVERRIDE)))
            val over = LocalDataBudget.Port { reviewed ->
                assertFalse(LocalDataBudget.mayPause(budget, other, now, true, java.time.ZoneOffset.UTC))
                assertFalse(LocalDataBudget.mayPause(budget, pending, now, true, java.time.ZoneOffset.UTC))
                device.pauseIfMatching(reviewed) { LocalDataBudget.mayPause(budget, it, now, true, java.time.ZoneOffset.UTC) }.outcome
            }
            assertEquals(1, LocalDataBudget.tick(budget, over, device.list(), now, { true }, java.time.ZoneOffset.UTC).newlyHeld)
            val saved = LocalDataBudgetStore(app).read()
            assertEquals(mapOf(key to LocalDataBudgetPolicy.Mark.HELD), saved.marks)
            assertEquals(setOf(key), saved.usage?.counters?.keys)
            assertTrue(requireNotNull(device.exactStatus(id)).stopped)
            startDownload()
            assertEquals(0, LocalSpaceGuard.tick(storage, low, device.list()) { 0L }.newlyHeld)
            assertEquals(0, LocalDataBudget.tick(budget, over, device.list(), now, { true }, java.time.ZoneOffset.UTC).newlyHeld)
            assertFalse(requireNotNull(device.exactStatus(id)).stopped)
        }
    }

    @Test fun missingTierRepairRequiresFullV2IdentityAndSurvivesColdWithoutStarting() {
        for (pure in listOf(true, false)) {
            val state = temp.newFolder("missing-$pure")
            val root = temp.newFolder("files-$pure")
            val file = File(root, "sample.bin").apply { writeBytes(ByteArray(32769) { it.toByte() }) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val reader = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
            val id = reader.inspectV2(bytes).identity
            val stripped = reader.trackerlessV2Copy(bytes, id)
            val key = id.legacyLocator()
            val a = "http://127.0.0.1:1/announce/private-passkey"
            val b = "https://127.0.0.1:2/announce?token=another-passkey"
            val original = "d13:announce-listll${a.length}:${a}el${b.length}:${b}ee".toByteArray() +
                stripped.copyOfRange(1, stripped.size)
            assertEquals(id, reader.reviewLocalFile(original).identity)
            val local = engine(state)
            val row = (local.addStoppedChecked(stripped, root, id) as LocalAddResult.AddedStopped).status
            val other = id.copy(v2 = requireNotNull(id.v2).dropLast(1) + if (id.v2!!.last() == '1') "2" else "1")
            for (changed in listOf(row.copy(nativeReviewToken = "expired"), row.copy(savePath = state.path),
                row.copy(verifiedV2Identity = other), row.copy(verifiedV2Identity = null))) {
                assertEquals(LocalTrackerRepairOutcome.REFUSED, local.repairMissingTrackers(changed, original))
            }
            assertEquals(LocalTrackerRepairOutcome.REFUSED, local.repairMissingTrackers(row, original) { false })
            assertTrue(requireNotNull(local.trackerEntries(key)).isEmpty())
            assertEquals(LocalTrackerRepairOutcome.VERIFIED, local.repairMissingTrackers(row, original))
            assertEquals(LocalTrackerRepairOutcome.REFUSED, local.repairMissingTrackers(row, original))
            fun verify(device: LocalTorrentEngine) {
                val restored = requireNotNull(device.exactStatus(id))
                assertTrue(restored.stopped)
                assertEquals(0L, restored.payloadDownloadedBytes)
                val trackers = requireNotNull(device.trackerEntries(key))
                assertEquals(listOf(0, 1), trackers.map { it.tier })
                assertEquals(listOf("http", "https"), trackers.map { it.scheme })
                assertFalse(trackers.toString().contains("passkey"))
                assertArrayEquals(ByteArray(32769) { it.toByte() }, file.readBytes())
            }
            verify(local)
            local.close()
            engines.remove(local)
            val cold = engine(state)
            verify(cold)
            cold.close()
            engines.remove(cold)
        }
    }

    @Test fun offlineSavedMagnetBindsV1AndHybridWithOriginalSelectionAndOrder() {
        for (mode in 0..3) {
            val state = temp.newFolder("pending-$mode")
            val place = temp.newFolder("target-$mode")
            val set = temp.newFolder("set-$mode")
            val canary = File(place, "keep").apply { writeText("unchanged") }
            for (n in 0..1) File(set, "$n.bin").writeBytes(ByteArray(32769) { (it+n).toByte() })
            val bytes = TorrentBuilder().path(set).pieceSize(16384).apply {
                if (mode == 0) flags(TorrentBuilder.V1_ONLY)
            }.addTracker("http://127.0.0.1:9/never-import").generate().entry().bencode()
            val reader = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
            val id = reader.reviewLocalFile(bytes).identity
            val index = org.libtorrent4j.TorrentInfo.bdecode(bytes).files().let { files ->
                (0 until files.numFiles()).last { !files.padFileAt(it) }
            }
            val key = requireNotNull(id.v1)
            val originalSources = if (mode == 1) "" else
                "&ws=http%3A%2F%2F127.0.0.1%3A9%2Fmirror%2F&tr=http%3A%2F%2F127.0.0.1%3A8%2Foriginal"
            val magnet = "magnet:?xt=urn:btih:$key&so=$index" + originalSources + if (mode >= 2) "&xt=urn:btmh:1220${id.v2}" else ""
            val order = "f".repeat(32)
            val first = engine(state)
            val initial = (first.addMagnet(magnet, place, orderId = order) as LocalAddResult.FetchingMetadata).status
            assertNull(LocalPendingDefinition.review(first, key, initial.nativeReviewToken, place.path, bytes))
            first.close()
            engines.remove(first)
            val local = engine(state)
            val row = requireNotNull(local.status(key))
            assertTrue(row.stopped && !row.metadataKnown)
            fun review(input: ByteArray) = LocalPendingDefinition.review(local, key, row.nativeReviewToken, place.path, input)
            assertNull(LocalPendingDefinition.review(local, key, initial.nativeReviewToken, place.path, bytes))
            assertNull(review(TorrentBuilder().path(canary).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()))
            val proposal = if (mode < 3) requireNotNull(review(bytes)) { "mode $mode" } else {
                val partial = "d4:info".toByteArray() + reader.layerInput(bytes).raw + "e".toByteArray()
                val files = (0..1).map { File(set, "$it.bin").readBytes() }
                fun supply(selected: List<ByteArray>) = LocalPendingDefinition.review(local, key,
                    row.nativeReviewToken, place.path, partial, selected.map { PieceBytes.Memory(it) })
                assertNull(review(partial))
                assertNull(supply(files.drop(1)))
                assertNull(supply(files + files.first()))
                assertNull(supply(listOf(files.first(), ByteArray(32769))))
                requireNotNull(supply(files.reversed())).also { files.forEach { it.fill(0) } }
            }
            bytes.fill(0)
            assertEquals(id, proposal.identity)
            assertEquals(0, reader.reviewLocalFile(proposal.bytes()).trackerCount)
            assertEquals(LocalCommandOutcome.REFUSED, local.supplyPendingDocument(proposal) { false })
            val moved = File(place.parentFile, "held-$mode")
            assertTrue(place.renameTo(moved))
            assertTrue(place.mkdir())
            assertEquals(LocalCommandOutcome.REFUSED, local.supplyPendingDocument(proposal) { true })
            assertTrue(place.delete())
            assertTrue(moved.renameTo(place))
            assertEquals(LocalCommandOutcome.VERIFIED, local.supplyPendingDocument(proposal) { true })
            assertEquals(LocalCommandOutcome.REFUSED, local.supplyPendingDocument(proposal) { true })
            fun verify(device: LocalTorrentEngine) {
                val current = requireNotNull(device.status(key))
                assertTrue(current.stopped && current.metadataKnown && current.nativeReviewToken != row.nativeReviewToken)
                assertEquals(0L, current.payloadDownloadedBytes)
                val count = if (mode == 1) 0 else 1
                assertEquals(count, requireNotNull(device.trackerEntries(key)).size)
                assertEquals(count, requireNotNull(device.webSeedView(key)).seeds.size)
                if (mode == 0) {
                    val emitted = String(requireNotNull(device.exportTorrentFile(key)), Charsets.ISO_8859_1)
                    assertTrue(emitted.contains("/mirror/") && emitted.contains("/original") && !emitted.contains("never-import"))
                }
                assertEquals(order, device.orderCheckpoint(current)?.confirmedId)
                assertEquals(id, device.readVerifiedInfohashes(key)?.identity)
                assertEquals(listOf(index), requireNotNull(device.files(key)).filter { it.wanted }.map { it.index })
                assertEquals("unchanged", canary.readText())
                assertEquals(listOf("keep"), place.list()?.toList())
            }
            verify(local)
            local.close()
            engines.remove(local)
            val cold = engine(state)
            verify(cold)
            cold.close()
            engines.remove(cold)
        }
    }

    @Test fun confirmedBep52MappingUsesDeclaredPieceRootsAndCurrentPathsForAnotherReview() {
        for (pure in listOf(true, false)) {
            val device = engine(temp.newFolder())
            val place = temp.newFolder()
            val folder = File(place, "set").apply { mkdir() }
            val first = File(folder, "a.bin").apply { writeBytes(ByteArray(35001) { 3 }) }
            File(folder, "b.bin").writeBytes(ByteArray(42000) { 4 })
            val bytes = TorrentBuilder().path(folder).pieceSize(16384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val row = (device.addStoppedChecked(bytes, place, id) as LocalAddResult.AddedStopped).status
            val hash = row.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, device.toggleReviewed(row).outcome)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                check(System.nanoTime() < deadline) { "Waiting for seed" }
                Thread.sleep(50)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
            val port = EngineLocalDetailsPort(device)
            fun reviews() = requireNotNull(LocalRenamedFileCheck.capture(port, hash))
            val old = reviews().single { it.window.path == "set/a.bin" }
            val name = "set/moved.bin"
            val moved = java.nio.file.Files.move(first.toPath(), File(place, name).toPath())
            val index = old.window.index
            val result = device.relinkFiles(hash, row.nativeReviewToken, row.savePath,
                mapOf(index to name), mapOf(index to requireNotNull(LocalBackingIdentity.of(moved))))
            assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
            assertTrue(!old.current(port))
            val fresh = reviews()
            assertEquals(setOf(name, "set/b.bin"), fresh.map { it.window.path }.toSet())
            assertEquals(setOf(LocalFileGeometry(name, 35001), LocalFileGeometry("set/b.bin", 42000)),
                device.readFileGeometry(id, 2)?.toSet())
            assertNull(device.readFileGeometry(io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null), 2))
            val mapped = fresh.single { it.window.index == index }
            assertEquals(first, requireNotNull(mapped.bep52).second)
            assertTrue(mapped.current(port))
            val donor = requireNotNull(LocalStoppedSwarmReview.source(device, id.encode()))
            fun choices() = LocalStoppedSwarmReview.choices(device, donor)
            assertEquals(setOf(name, "set/b.bin"), choices().map { it.member?.path }.toSet())
            java.nio.file.Files.move(moved, first.toPath())
            java.nio.file.Files.copy(first.toPath(), moved)
            assertTrue(choices().isEmpty())
        }
    }

    @Test fun interactiveFileEditsReadBackTheWholeCheckpointBeforeRestart() {
        for (kind in 1..3) {
            val state = temp.newFolder("priority-$kind")
            val local = engine(state)
            val port = EngineLocalDetailsPort(local)
            val source = temp.newFolder("pack-$kind")
            for (n in 1..3) File(source, "$n.bin").writeBytes(ByteArray(32769) { (n + it).toByte() })
            val bytes = TorrentBuilder().path(source).pieceSize(16384).apply {
                if (kind == 1) flags(TorrentBuilder.V1_ONLY)
                if (kind == 2) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val destination = temp.newFolder("dest-$kind")
            val result = if (kind == 1) local.addStoppedChecked(bytes, destination)
                else local.addStoppedChecked(bytes, destination,
                    io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity)
            val row = (result as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, local.recheckRegistration(row).outcome)
            val hash = row.infoHash
            val owner = requireNotNull(local.readVerifiedInfohashes(hash))
            if (kind != 1) {
                val original = requireNotNull(local.files(hash))
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
                    local.applyClientPriorities(hash, original, mapOf(original.first().index to 0)))
                assertEquals(original, local.files(hash))
            }
            fun files() = requireNotNull(local.files(hash))
            fun checkSaved(count: Int) {
                val report = requireNotNull(local.recoveryRecord(owner)).selection
                assertTrue(report, report.contains("$count of 3 skipped. All match current priorities."))
            }
            val outcome = port.setFilePriority(hash, files().first(), 7)
            assertEquals("kind=$kind ${local.recoveryRecord(owner)?.selection}", LocalFileBatchOutcome.VERIFIED, outcome)
            checkSaved(0)
            assertEquals(LocalFileBatchOutcome.VERIFIED, port.setFilesWantedBatch(hash, files().drop(1), false))
            checkSaved(2)
            assertEquals(LocalCommandOutcome.VERIFIED, port.setFileWanted(hash, files()[1], true))
            checkSaved(1)
            assertEquals(listOf(7, 4, 0), files().map { it.priority })
            local.close()
            engines.remove(local)
            val cold = engine(state)
            assertTrue(requireNotNull(cold.status(hash)).stopped)
            assertEquals(owner.identity, cold.readVerifiedInfohashes(hash)?.identity)
            assertEquals(listOf(7, 4, 0), requireNotNull(cold.files(hash)).map { it.priority })
        }
    }

    @Test fun oneTimeFocusRequiresIdleSchedulerAndAnExactStoppedOwner() = kotlinx.coroutines.runBlocking {
        val store = FinishInOrderStore(org.robolectric.RuntimeEnvironment.getApplication())
        val local = engine(temp.newFolder("focus"))
        for (pure in listOf(true, false)) {
            val source = temp.newFolder("show-$pure")
            for (episode in 1..4) File(source, "Public S01E0$episode.mkv")
                .writeBytes(ByteArray(32768) { (episode * 7 + it).toByte() })
            val bytes = TorrentBuilder().path(source).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val added = local.addStoppedChecked(bytes, temp.newFolder("dest-$pure"), id) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, local.recheckRegistration(added.status).outcome)
            val row = requireNotNull(local.exactStatus(id))
            val files = requireNotNull(local.readVerifiedFileInventory(row.infoHash)).files
            val plan = requireNotNull(LocalEpisodeFocusPlanner.plan(files))
            fun apply(target: LocalTransferStatus) = FinishInOrderController.focusOnce(store, plan) {
                local.focusEpisodesOnce(row.infoHash, plan, registration = target, checkpoint = true)
            }
            val record = FinishInOrderRecord(FinishInOrderPlanner.policyFor(FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK,
                files, requireNotNull(FinishInOrderPlanner.suggest(files)).order))
            assertTrue(store.saveNew(row.localRecordIdentity(), record))
            assertNull(apply(row))
            assertTrue(store.remove(row.localRecordIdentity()))
            FinishInOrderController.exclusive { assertNull(apply(row)) }
            assertEquals(LocalFileBatchOutcome.STALE_REVIEW, apply(row.copy(nativeReviewToken = "stale")))
            assertEquals(LocalFileBatchOutcome.STALE_REVIEW, apply(row.copy(savePath = "/different")))
            assertEquals(LocalFileBatchOutcome.VERIFIED, apply(row))
            assertEquals(LocalFileBatchOutcome.STALE_REVIEW, apply(row))
            val fresh = requireNotNull(local.readVerifiedFileInventory(row.infoHash))
            assertTrue(fresh.status.stopped)
            assertEquals(7, fresh.files.single { it.index == plan.firstEpisode.index }.priority)
            assertEquals(0L, fresh.status.payloadDownloadedBytes)
        }
    }

    @Test fun orderKeepsThePendingJournalWhenNativeSnapshotIsTooLarge() = kotlinx.coroutines.runBlocking {
        val store = FinishInOrderStore(org.robolectric.RuntimeEnvironment.getApplication())
        val state = temp.newFolder("state-limit")
        val setup = engine(state)
        val source = temp.newFolder("episodes-limit")
        for (episode in 1..3) File(source, "Public S01E0$episode.mkv")
            .writeBytes(ByteArray(32768) { (episode * 7 + it).toByte() })
        val bytes = TorrentBuilder().path(source).pieceSize(16384).generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
        val added = setup.addStoppedChecked(bytes, temp.newFolder("target-limit"), id) as LocalAddResult.AddedStopped
        assertEquals(LocalCommandOutcome.VERIFIED, setup.recheckRegistration(added.status).outcome)
        assertTrue(setup.saveResumeDataFor(added.status.infoHash))
        setup.close()
        engines.remove(setup)
        val first = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = state, resumeSnapshotLimitBytes = 1)).also { it.start(); engines += it }
        val row = requireNotNull(first.exactStatus(id))
        val files = requireNotNull(first.readVerifiedFileInventory(row.infoHash)).files
        val record = FinishInOrderRecord(FinishInOrderPlanner.policyFor(FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK,
            files, requireNotNull(FinishInOrderPlanner.suggest(files)).order))
        assertTrue(FinishInOrderController.saveReviewed(first, store, row, files, null, record))
        val runner = FinishInOrderController.runner(first, store, row)
        assertTrue(runner.step(row.infoHash, record) is FinishInOrderRunner.Step.Suspended)
        val held = requireNotNull(store.get(row.localRecordIdentity()))
        assertTrue(held.pending.isNotEmpty() && held.suspendedReason != null)
        val live = requireNotNull(first.files(row.infoHash))
        assertTrue(held.pending.all { edit -> live.single { it.index == edit.index }.priority == edit.requestedPriority })
        val retry = held.copy(suspendedReason = null)
        assertEquals(false, FinishInOrderController.saveReviewed(first, store, row, live, null, record))
        assertEquals(false, FinishInOrderController.saveReviewed(first, store, row, live, record, retry))
        assertEquals(false, FinishInOrderController.saveReviewed(first, store, row, files, held, retry))
        assertEquals(false, FinishInOrderController.saveReviewed(first, store,
            row.copy(nativeReviewToken = "earlier"), live, held, retry))
        assertEquals(held, store.get(row.localRecordIdentity()))
        assertTrue(FinishInOrderController.saveReviewed(first, store, row, live, held, retry))
        assertTrue(runner.step(row.infoHash, retry) is FinishInOrderRunner.Step.Suspended)
        val unresolved = requireNotNull(store.get(row.localRecordIdentity()))
        assertEquals(held.pending, unresolved.pending)
        assertTrue(unresolved.suspendedReason.orEmpty().contains("saving"))
        assertEquals(live, first.files(row.infoHash))
        assertEquals(false, first.sequentialDownload(row.infoHash))
    }

    @Test fun verifiedOrderPolicySurvivesRestartAndClearsOnlyTheOwnedFlag() = kotlinx.coroutines.runBlocking {
        val store = FinishInOrderStore(org.robolectric.RuntimeEnvironment.getApplication())
        for (pure in listOf(true, false)) {
            val state = temp.newFolder("state-$pure")
            val first = engine(state)
            val source = temp.newFolder("episodes-$pure")
            for (episode in 1..3) File(source, "Public S01E0$episode.mkv")
                .writeBytes(ByteArray(32768) { (episode * 7 + it).toByte() })
            val bytes = TorrentBuilder().path(source).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val added = first.addStoppedChecked(bytes, temp.newFolder("target-$pure"), id) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, first.recheckRegistration(added.status).outcome)
            val row = requireNotNull(first.exactStatus(id))
            val files = requireNotNull(first.readVerifiedFileInventory(row.infoHash)).files
            val record = FinishInOrderRecord(FinishInOrderPlanner.policyFor(FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK,
                files, requireNotNull(FinishInOrderPlanner.suggest(files)).order))
            assertTrue(store.saveNew(row.localRecordIdentity(), record))
            val runner = FinishInOrderController.runner(first, store, row)
            assertTrue(runner.step(row.infoHash, record) is FinishInOrderRunner.Step.Applied)
            val observed = requireNotNull(first.files(row.infoHash))
            assertTrue(first.confirmRecoveredOrder(row, observed))
            assertEquals(false, first.confirmRecoveredOrder(row, files))
            assertTrue(first.saveOrderState(row, true))
            assertEquals(false, first.saveOrderState(row.copy(savePath = "/other"), true))
            first.close()
            engines.remove(first)
            val second = engine(state)
            val restored = requireNotNull(second.exactStatus(id))
            assertTrue(restored.stopped)
            assertEquals(true, second.sequentialDownload(row.infoHash))
            assertEquals(false, second.saveOrderState(row, true))
            assertNull(FinishInOrderController.turnOff(store, second, row))
            assertTrue(requireNotNull(store.get(row.localRecordIdentity())).suspendedReason == null)
            assertTrue(FinishInOrderController.turnOff(store, second, restored) != null)
            assertNull(store.get(row.localRecordIdentity()))
            assertEquals(false, second.saveOrderState(restored, true))
            assertTrue(second.saveOrderState(restored, false))
            second.close()
            engines.remove(second)
            val third = engine(state)
            assertEquals(false, third.sequentialDownload(row.infoHash))
            val after = requireNotNull(third.readVerifiedFileInventory(row.infoHash)).files
            assertEquals(listOf(1, 1, 7), after.map { it.priority }.sorted())
        }
    }

    @Test fun serviceStopSkipsStaleRegistrationsAndPreservesIncompleteInventory() {
        val state = temp.newFolder("service-state")
        val live = engine(state)
        val ids = listOf(true, false).map { pure ->
            val file = temp.newFile("active-$pure.bin").apply { writeBytes(ByteArray(65536) { 42 }) }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            val added = live.addStoppedChecked(torrent, temp.newFolder("download-$pure"), id) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, live.toggleReviewed(added.status).outcome)
            id
        }
        val (a, b) = ids.map { requireNotNull(live.exactStatus(it)) }
        val partial = LocalEngineService.stopObserved(live, listOf(a.copy(nativeReviewToken = "stale"), null, b),
            LocalServicePauseBudget())
        assertNull(partial.listed)
        assertEquals(1, partial.confirmed)
        assertEquals(false, live.exactStatus(ids.first())?.stopped)
        assertEquals(true, live.exactStatus(ids.last())?.stopped)
        val result = LocalEngineService.stopObserved(live, live.serviceStopInventory(), null)
        assertEquals(1, result.listed)
        assertEquals(1, result.confirmed)
        assertTrue(live.list().all { it.stopped })
        live.close()
        engines.remove(live)
        assertTrue(live.serviceStopInventory().contains(null))
        val next = engine(state)
        for (id in ids) assertTrue(requireNotNull(next.exactStatus(id)).stopped)
    }

    @Test fun partialScanRequiresBothTopicsPlaceAndRegistrationAndKeepsSharedRootsReadOnly() {
        val local = engine(temp.newFolder("recovery-state"))
        for (pure in listOf(true, false)) {
            val file = temp.newFile("file-$pure.bin").apply { writeBytes(ByteArray(65536) { 33 }) }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            val root = temp.newFolder("download-$pure")
            val added = local.addStoppedChecked(torrent, root, id) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, local.recheckRegistration(added.status).outcome)
            val partial = File(root, file.name + ".part").apply { writeBytes(ByteArray(16384) { 33 }) }
            val row = requireNotNull(local.exactStatus(id))
            val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
            val offer = requireNotNull(local.foreignPartialOffer(row.infoHash))
            assertTrue(offer.belongsToStoppedTransfer(expected))
            assertEquals(false, offer.belongsToStoppedTransfer(expected.copy(localRegistration = "expired")))
            assertEquals(false, offer.belongsToStoppedTransfer(expected.copy(reportedSaveFolder = "/other")))
            assertEquals(false, offer.belongsToStoppedTransfer(expected.copy(started = true)))
            val owner = requireNotNull(offer.registration)
            val other = id.copy(v2 = requireNotNull(id.v2).take(40) + "a".repeat(24))
            assertEquals(false, offer.copy(registration = owner.copy(identity = other)).belongsToStoppedTransfer(expected))
            assertTrue(offer.restriction != null)
            assertTrue(local.adoptForeignPartialsForStart(row.infoHash, offer) is ForeignPartialAddPlan.Adoption.Refused)
            assertTrue(partial.isFile)
            assertEquals(false, File(root, file.name).exists())
        }
    }

    @Test fun snapshotRequiresBothDigestsAndTheReviewedInventory() {
        val engine = engine(temp.newFolder("state"))
        for (pure in listOf(true, false)) {
            val dir = temp.newFolder("source-$pure")
            val file = File(dir, "seed-$pure.bin").apply { writeBytes(ByteArray(65536).also { Random(55).nextBytes(it) }) }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val digest = requireNotNull(id.v2)
            assertTrue(engine.saveResumeDataFor(added.infoHash))
            val row = requireNotNull(engine.exactStatus(id))
            val key = if (pure) digest else id.encode()
            assertEquals(1, engine.snapshotPriorities(key, listOf(row))?.size)
            assertNull(engine.snapshotPriorities(row.infoHash, listOf(row)))
            assertNull(engine.snapshotPriorities(key, listOf(row.copy(nativeReviewToken = "old"))))
            assertNull(engine.snapshotPriorities(key, listOf(row.copy(savePath = "/elsewhere"))))
        }
    }

    @Test fun localSourceLookupRequiresAllSuppliedTopicsAndRejectsV2Locator() {
        val engine = engine(temp.newFolder("state"))
        for (pure in listOf(true, false)) {
            val dir = temp.newFolder("source-$pure")
            val file = File(dir, "seed-$pure.bin").apply { writeBytes(ByteArray(65536).also { Random(55).nextBytes(it) }) }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val digest = requireNotNull(id.v2)
            val magnet = "magnet:?xt=urn:btmh:1220$digest" + id.v1?.let { "&xt=urn:btih:$it" }.orEmpty()
            val input = requireNotNull(LocalStoppedSwarmReview.sourceInput(magnet))
            val found = requireNotNull(LocalStoppedSwarmReview.source(engine, input))
            assertEquals(id, found.key.identity)
            val owner = LocalFolderOwner(id, found.token, found.place)
            assertEquals(emptyList<LocalConnectedPeer>(), engine.reviewedPeers(owner))
            assertNull(engine.reviewedPeers(owner.copy(identity = io.github.gamesbyian.chunks.model.TorrentIdentity(id.legacyLocator(), null))))
            assertEquals(null, engine.reviewedPeers(owner.copy(token = "old")))
            assertEquals(null, engine.reviewedPeers(owner.copy(place = "/different")))
            assertEquals(listOf(found), LocalStoppedSwarmReview.choices(engine, found))
            assertEquals(null, LocalStoppedSwarmReview.source(engine, digest.take(40)))
            assertEquals(null, LocalStoppedSwarmReview.source(engine, "1:" + "f".repeat(40) + ":" + digest))
        }
    }

    @Test fun stoppedHybridCanFetchLayersFromItsOnlyTrackerWithoutStartingOrRetainingTheAddress() =
        checkTrackerRecovery(null)

    @Test fun stoppedHybridContactsOnlyTheChosenTrackerAndRejectsAChangedOrdinal() {
        LoopbackTracker().use { checkTrackerRecovery(it) }
    }

    @Test fun preAddHybridLooksUpOnlyTheSecondTrackerAndRetainsBothDraftTiers() {
        LoopbackTracker().use { checkTrackerRecovery(it, beforeAdd = true) }
    }

    @Test fun preAddHybridRebuildsFromStoppedLocalBytesWithoutAddingOrDisclosingOtherTrackers() {
        LoopbackTracker().use { checkTrackerRecovery(it, beforeAdd = true, useLocal = true) }
    }

    @Test fun preAddHybridCombinesSelectedDocumentAndStoppedLocalMember() {
        LoopbackTracker().use { checkTrackerRecovery(it, beforeAdd = true, useLocal = true, multiple = true) }
    }

    @Test fun stoppedHybridCanRecoverLayersFromAnIndependentStoppedV1Member() =
        checkTrackerRecovery(null, useLocal = true)

    @Test fun stoppedHybridRecoversLayersFromSeparateV1AndPureV2Transfers() =
        checkTrackerRecovery(null, useLocal = true, multiple = true)

    @Test fun equalLengthPartialMembersRebuildSeparateHybridLayersByRoot() = equalLengthRecovery()

    @Test fun equalLengthPartialMembersRebuildWithShortV1Prefixes() {
        equalLengthRecovery(v1Prefix = true)
    }

    @Test fun equalLengthPartialMembersRebuildFromV1Only() {
        equalLengthRecovery(v1Prefix = true, v1Suffix = true)
    }

    private fun equalLengthRecovery(v1Prefix: Boolean = false, v1Suffix: Boolean = false) {
        val receiver = engine(temp.newFolder())
        val reader = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
        val payloads = (0..1).map { ByteArray(65536).also { bytes -> Random(81L + it).nextBytes(bytes) } }
        fun directory(name: String) = temp.newFolder("root-$name", name).also { root ->
            payloads.forEachIndexed { i, bytes -> File(root, "$i.bin").writeBytes(bytes) }
        }
        val bytes = TorrentBuilder().path(directory("destination")).pieceSize(16384).generate().entry().bencode()
        val id = reader.inspectV2(bytes).identity
        val request = requireNotNull(LocalPeerDefinition.forLocalDraft(
            io.github.gamesbyian.chunks.model.TorrentIdentityHandoff.topics(id)))
        val incomplete = "d4:info".toByteArray() + reader.layerInput(bytes).raw + "e".toByteArray()
        fun donor(name: String, first: Boolean): List<LocalStoppedSwarmReview.Sample> {
            val root = directory(name)
            val v1 = if (first) v1Prefix else v1Suffix
            val torrent = TorrentBuilder().path(root).pieceSize(if (first || v1Prefix) 16384 else 32768)
                .apply { if (v1) flags(TorrentBuilder.V1_ONLY) else if (first) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val identity = if (v1) reader.reviewForAdd(torrent).identity else reader.inspectV2(torrent).identity
            payloads.forEachIndexed { i, payload ->
                File(root, "$i.bin").writeBytes(if (first && v1) payload.copyOf(32769) else payload.copyOf().apply {
                    if (first) fill(0, 32768, size) else fill(0, 0, 32768)
                })
            }
            val added = if (v1) receiver.addStoppedChecked(torrent, root.parentFile)
                else receiver.addStoppedChecked(torrent, root.parentFile, identity)
            val row = (added as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, receiver.recheckRegistration(row).outcome)
            return LocalStoppedSwarmReview.layerSources(receiver, null, identity.v2 ?: requireNotNull(identity.v1)) { true }
                .also { assertEquals(2, it.size) }
        }
        val left = donor("prefix", true).sortedBy { it.file.path }
        val right = donor("suffix", false).sortedBy { it.file.path }
        val all = left + right.reversed()
        val saved = all.map { it.backing.readBytes() }
        fun repair(files: List<LocalStoppedSwarmReview.Sample>) =
            LocalStoppedSwarmReview.documentLayers(receiver, request, incomplete, files, emptyList()) { true }
        assertNull(repair(all.dropLast(1)))
        assertNull(repair(left + left))
        assertNull(LocalStoppedSwarmReview.partialGroups(listOf(left.first(), right.last())))
        val result = requireNotNull(repair(all))
        assertEquals(id, reader.inspectV2(result).identity)
        assertEquals(2, receiver.list().size)
        all.forEachIndexed { i, sample -> assertArrayEquals(saved[i], sample.backing.readBytes()) }
        val place = temp.newFolder("pending-target")
        val key = requireNotNull(id.v1)
        val magnet = io.github.gamesbyian.chunks.model.TorrentIdentityHandoff.topics(id) + "&so=0"
        assertTrue(receiver.addMagnet(magnet, place) is LocalAddResult.FetchingMetadata)
        assertEquals(LocalCommandOutcome.VERIFIED, receiver.pause(key).outcome)
        val token = requireNotNull(receiver.status(key)).nativeReviewToken
        val donor = left.first().job.key.storedIdentity()
        fun candidates(request: LocalPendingDefinition.Target?) =
            LocalStoppedSwarmReview.layerSources(receiver, null, donor, request) { true }
        assertTrue(candidates(null).isEmpty())
        assertTrue(candidates(LocalPendingDefinition.Target(key, "stale", place.path)).isEmpty())
        assertTrue(candidates(LocalPendingDefinition.Target(key, token, left.first().job.place)).isEmpty())
        assertEquals(2, candidates(LocalPendingDefinition.Target(key, token, place.path)).size)
        fun pending(selected: List<LocalStoppedSwarmReview.Sample>, current: Boolean = true) =
            LocalStoppedSwarmReview.pendingLayers(receiver, key, token, place.path, incomplete, selected, emptyList()) { current }
        assertNull(pending(all, false))
        assertNull(pending(all.dropLast(1)))
        val savedRequest = requireNotNull(pending(all))
        assertEquals(id, savedRequest.identity)
        assertTrue(!requireNotNull(receiver.status(key)).metadataKnown)
        assertTrue(place.list().orEmpty().isEmpty())
        assertEquals(LocalCommandOutcome.VERIFIED, receiver.supplyPendingDocument(savedRequest) { true })
        assertNull(pending(all))
        assertEquals(listOf(0), requireNotNull(receiver.files(key)).filter { it.wanted }.map { it.index })
        assertTrue(requireNotNull(receiver.exactStatus(id)).stopped)
        all.forEachIndexed { i, sample -> assertArrayEquals(saved[i], sample.backing.readBytes()) }
        right.first().backing.writeBytes(ByteArray(65536))
        assertNull(repair(all))
    }

    @Test fun partialSourcesRecoverStoppedHybridWithoutACompleteCopy() =
        checkTrackerRecovery(null, useLocal = true, partial = true)

    @Test fun partialSourcesProvePeerLayersBeforeAddWithoutPublishingOrRegistering() {
        LoopbackTracker().use { checkTrackerRecovery(it, beforeAdd = true, useLocal = true, partial = true) }
    }

    private fun checkTrackerRecovery(other: LoopbackTracker?, beforeAdd: Boolean = false,
                                     useLocal: Boolean = false, multiple: Boolean = false, partial: Boolean = false) {
        fun awaitState(label: String, check: () -> Boolean) {
            val end = System.nanoTime() + 30_000_000_000L
            while (!check()) {
                assertTrue(label, System.nanoTime() < end)
                Thread.sleep(50)
            }
        }
        LoopbackTracker().use { tracker ->
            val place = temp.newFolder("original")
            val folder = if (multiple) File(place, "pair").apply { check(mkdir()) } else place
            val file = File(folder, "public.bin").apply { writeBytes(ByteArray(if (useLocal) 65536 else 64000).also { Random(53).nextBytes(it) }) }
            val otherFile = if (multiple) File(folder, "second.bin").apply {
                writeBytes(ByteArray(65536).also { Random(54).nextBytes(it) })
            } else null
            val bytes = TorrentBuilder().path(if (multiple) folder else file).pieceSize(16384).addTracker(tracker.announceUrl)
                .generate().entry().bencode()
            val reader = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
            val identity = reader.inspectV2(bytes).identity
            val key = requireNotNull(identity.v1)
            val seed = engine()
            assertTrue(seed.addStopped(bytes, place) is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(key).outcome)
            awaitState("seed") { seed.status(key)?.state == LocalTransferState.SEEDING && tracker.starts.get() > 0 }
            val state = temp.newFolder("state")
            val receiver = engine(state)
            val destination = temp.newFolder("destination")
            val cache = temp.newFolder("cache")
            val uri = "magnet:?xt=urn:btih:$key&tr=" + java.net.URLEncoder.encode(tracker.announceUrl, "UTF-8")
            val extra = other?.let { "&tr=" + java.net.URLEncoder.encode(
                it.announceUrl.replace("127.0.0.1", "localhost"), "UTF-8") }.orEmpty()
            fun partialSources(target: LocalTransferStatus?,
                               verify: (List<LocalStoppedSwarmReview.Sample>) -> Any?): List<LocalStoppedSwarmReview.Sample> {
                val before = tracker.starts.get()
                val original = file.readBytes()
                fun donor(name: String, pure: Boolean, first: Boolean): Pair<File, LocalStoppedSwarmReview.Sample> {
                    val root = temp.newFolder(name)
                    val physical = File(root, "$name.bin").apply { writeBytes(original) }
                    val meta = TorrentBuilder().path(physical).pieceSize(if (pure) 32768 else 16384)
                        .flags(if (pure) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY).generate().entry().bencode()
                    val id = if (pure) reader.inspectV2(meta).identity else null
                    physical.writeBytes(original.copyOf().apply {
                        if (first) fill(0, 32768, size) else fill(0, 0, 32768)
                    })
                    val result = if (id == null) receiver.addStoppedChecked(meta, root)
                        else receiver.addStoppedChecked(meta, root, id)
                    val row = (result as LocalAddResult.AddedStopped).status
                    assertEquals(LocalCommandOutcome.VERIFIED, receiver.recheckRegistration(row).outcome)
                    val selected = LocalStoppedSwarmReview.layerSources(receiver, target, id?.v2 ?: row.infoHash) { true }.single()
                    assertTrue(selected.have.any { it } && selected.have.any { !it })
                    return physical to selected
                }
                val (a, left) = donor("prefix", false, true)
                val (_, same) = donor("same", true, true)
                val (b, right) = donor("suffix", true, false)
                assertNull(verify(listOf(left)))
                assertNull(verify(listOf(left, left)))
                assertNull(verify(listOf(left, same)))
                val saved = b.readBytes()
                b.writeBytes(ByteArray(saved.size))
                assertNull(verify(listOf(left, right)))
                b.writeBytes(saved)
                val refreshed = LocalStoppedSwarmReview.layerSources(receiver, target,
                    requireNotNull(right.job.key.identity.v2)) { true }.single()
                assertArrayEquals(original.copyOf().apply { fill(0, 32768, size) }, a.readBytes())
                assertEquals(before, tracker.starts.get())
                return listOf(refreshed, left)
            }
            if (beforeAdd) {
                val topic = "magnet:?xt=urn:btih:$key&xt=urn:btmh:1220${identity.v2}"
                val proposal = requireNotNull(LocalPeerDefinition.forLocalDraft(
                    topic + extra + "&tr=" + java.net.URLEncoder.encode(tracker.announceUrl, "UTF-8") + "&so=0"))
                assertNull(proposal.lookupVia(-1))
                assertNull(proposal.lookupVia(2))
                val selected = requireNotNull(proposal.lookupVia(1))
                assertEquals(setOf(0), selected.selected)
                assertEquals(listOf(tracker.announceUrl), selected.reviewedParameters(receiver)?.trackers)
                val before = tracker.starts.get()
                val definition = if (!useLocal) requireNotNull(receiver.reviewPeerDefinition(selected, cache) { true })
                else if (partial) {
                    val donors = partialSources(null) { LocalStoppedSwarmReview.draftLayers(receiver, selected, cache, it) { true } }
                    val original = donors.map { it.backing.readBytes() }
                    val incomplete = "d4:info".toByteArray() + reader.layerInput(bytes).raw + "e".toByteArray()
                    val offline = requireNotNull(LocalPeerDefinition.forLocalDraft("$topic&so=0"))
                    fun repair(current: Boolean, sources: List<LocalStoppedSwarmReview.Sample>) =
                        LocalStoppedSwarmReview.documentLayers(receiver, offline, incomplete, sources, emptyList()) { current }
                    assertNull(repair(false, donors))
                    assertNull(repair(true, donors.take(1)))
                    val filled = requireNotNull(repair(true, donors))
                    assertEquals(identity, reader.inspectV2(filled).identity)
                    assertEquals(before, tracker.starts.get())
                    assertEquals(3, receiver.list().size)
                    val result = requireNotNull(LocalStoppedSwarmReview.draftLayers(receiver, selected, cache, donors) { true })
                    assertEquals(3, receiver.list().size)
                    assertTrue(receiver.list().all { it.stopped && it.payloadDownloadedBytes == 0L })
                    donors.forEachIndexed { index, sample -> assertArrayEquals(original[index], sample.backing.readBytes()) }
                    result
                } else {
                    val root = temp.newFolder("draft-copy")
                    val copy = file.copyTo(File(root, "different.bin"))
                    val torrent = TorrentBuilder().path(copy).pieceSize(32768).flags(TorrentBuilder.V1_ONLY)
                        .generate().entry().bencode()
                    val donor = (receiver.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped).status
                    assertEquals(LocalCommandOutcome.VERIFIED, receiver.recheckRegistration(donor).outcome)
                    fun options() = LocalStoppedSwarmReview.layerSources(receiver, null, donor.infoHash) { true }
                    val choice = options().single()
                    assertNull(LocalStoppedSwarmReview.draftLayers(receiver, selected, cache, listOf(choice)) { false })
                    assertNull(LocalStoppedSwarmReview.draftLayers(receiver, selected, cache, listOf(choice, choice)) { true })
                    copy.writeBytes(ByteArray(65536))
                    assertNull(LocalStoppedSwarmReview.draftLayers(receiver, selected, cache, options()) { true })
                    assertEquals(before, tracker.starts.get())
                    copy.writeBytes(file.readBytes())
                    val documents = listOfNotNull(otherFile?.readBytes())
                    val rebuilt = requireNotNull(LocalStoppedSwarmReview.draftLayers(receiver, selected, cache, options(), documents) { true })
                    val only = receiver.list().single()
                    assertEquals(donor.infoHash, only.infoHash)
                    assertTrue(only.stopped)
                    assertEquals(0L, only.payloadDownloadedBytes)
                    assertArrayEquals(file.readBytes(), copy.readBytes())
                    rebuilt
                }
                assertTrue(tracker.starts.get() > before)
                assertEquals(0, requireNotNull(other).starts.get())
                assertEquals(identity, reader.inspectV2(definition).identity)
                assertEquals(2, reader.reviewLocalFile(definition).trackerCount)
                if (!useLocal) assertTrue(receiver.list().isEmpty())
                assertTrue(cache.listFiles()?.isEmpty() == true)
                return
            }
            assertTrue(receiver.addMagnet(uri + extra, destination,
                listOf(java.net.InetSocketAddress("127.0.0.1", seed.listenPort()))) is LocalAddResult.FetchingMetadata)
            awaitState("stopped metadata") { receiver.status(key)?.let { it.metadataKnown && it.stopped } == true }
            assertTrue(receiver.saveResumeDataFor(key))
            val row = requireNotNull(receiver.status(key))
            assertTrue(LocalDefinitionBinding.eligible(row))
            val detail = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
            assertNull(receiver.definitionRecoveryTarget(detail.copy(localRegistration = "stale")))
            assertNull(receiver.definitionRecoveryTarget(detail.copy(reportedSaveFolder = place.path)))
            assertNull(receiver.definitionRecoveryTarget(detail.copy(started = true)))
            assertNull(receiver.definitionRecoveryTarget(detail.copy(metadataPending = true)))
            assertNull(receiver.definitionRecoveryTarget(detail.copy(localIdentityUnresolved = false)))
            assertEquals(row.nativeReviewToken, receiver.definitionRecoveryTarget(detail)?.nativeReviewToken)
            val choices = receiver.stoppedBindingTrackers(row)
            val count = if (other == null) 1 else 2
            assertEquals(count, choices.size)
            val selected = choices.single { it.host == "127.0.0.1" }
            if (other != null) assertNull(receiver.reviewStoppedTrackerBinding(row, cache,
                selected.copy(index = 1 - selected.index)) { true })
            assertEquals("127.0.0.1", selected.host)
            assertNull(receiver.reviewStoppedTrackerBinding(row, cache, selected.copy(token = "expired")) { true })
            assertNull(receiver.reviewStoppedTrackerBinding(row, cache, selected) { false })
            val otherStarts = other?.starts?.get()
            val starts = tracker.starts.get()
            val review = if (partial) {
                val donors = partialSources(row) { LocalStoppedSwarmReview.rebuildLayers(receiver, row, it) { true } }
                val original = donors.map { it.backing.readBytes() }
                val result = requireNotNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, donors) { true })
                assertEquals(starts, tracker.starts.get())
                donors.forEachIndexed { index, sample -> assertArrayEquals(original[index], sample.backing.readBytes()) }
                result
            } else if (useLocal) {
                val root = temp.newFolder("local-copy")
                val pack = File(root, "source").apply { mkdir() }
                val copy = file.copyTo(File(pack, "other.bin"))
                val sibling = File(pack, "sibling.bin").apply { writeBytes(ByteArray(32768) { 2 }) }
                val torrent = TorrentBuilder().path(pack).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
                    .generate().entry().bencode()
                val added = (receiver.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.recheckRegistration(added).outcome)
                fun options() = LocalStoppedSwarmReview.layerSources(receiver, row, added.infoHash) { true }
                val chosen = options().single()
                assertTrue(chosen.file.path.endsWith(copy.name))
                assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, listOf(chosen)) { false })
                assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, listOf(chosen, chosen)) { true })
                copy.writeBytes(ByteArray(65536))
                assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, options()) { true })
                copy.writeBytes(file.readBytes())
                val sources = if (otherFile == null) options() else {
                    val secondRoot = temp.newFolder("second-copy")
                    val secondCopy = otherFile.copyTo(File(secondRoot, "different.bin"))
                    val pure = TorrentBuilder().path(secondCopy).pieceSize(32768).flags(TorrentBuilder.V2_ONLY)
                        .generate().entry().bencode()
                    val owner = reader.inspectV2(pure).identity
                    val second = (receiver.addStoppedChecked(pure, secondRoot, owner) as LocalAddResult.AddedStopped).status
                    assertEquals(LocalCommandOutcome.VERIFIED, receiver.recheckRegistration(second).outcome)
                    val next = LocalStoppedSwarmReview.layerSources(receiver, row, requireNotNull(owner.v2)) { true }.single()
                    assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, options()) { true })
                    assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, listOf(next)) { true })
                    val documents = listOf(otherFile.readBytes())
                    val mixed = requireNotNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, options(), documents) { true })
                    assertEquals(identity, mixed.identity)
                    assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, options(), listOf(file.readBytes())) { true })
                    assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, options(), List(32) { ByteArray(1) }) { true })
                    val both = listOf(next) + options()
                    assertNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, both) { false })
                    assertTrue(requireNotNull(receiver.exactStatus(owner)).stopped)
                    both
                }
                val result = requireNotNull(LocalStoppedSwarmReview.rebuildLayers(receiver, row, sources) { true })
                if (otherFile != null) assertArrayEquals(otherFile.readBytes(), sources.first().backing.readBytes())
                assertEquals(starts, tracker.starts.get())
                assertTrue(copy.readBytes().contentEquals(file.readBytes()))
                assertTrue(sibling.readBytes().contentEquals(ByteArray(32768) { 2 }))
                assertTrue(requireNotNull(receiver.status(added.infoHash)).stopped)
                result
            } else {
                val result = requireNotNull(receiver.reviewStoppedTrackerBinding(row, cache, selected) { true })
                assertTrue(tracker.starts.get() > starts)
                result
            }
            assertEquals(otherStarts, other?.starts?.get())
            assertEquals(identity, review.identity)
            assertEquals(0, reader.reviewLocalFile(review.bytes()).trackerCount)
            assertTrue(cache.list().orEmpty().isEmpty())
            assertEquals(LocalDefinitionBinding.Outcome.VERIFIED, receiver.bindStoppedDefinition(review))
            assertNull(receiver.definitionRecoveryTarget(detail))
            val bound = requireNotNull(receiver.exactStatus(identity))
            assertEquals(row.nativeReviewToken, bound.nativeReviewToken)
            val boundKey = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, bound).key
            assertEquals(identity, boundKey.identity)
            val saved = listOf(detail.key.environment.value, detail.key.storedIdentity())
            fun follow(next: LocalTransferStatus) =
                restoreCombinedDetailTarget(boundLocalDetailTarget(saved, listOf(row), listOf(next)))
            assertEquals(boundKey, follow(bound))
            assertNull(follow(bound.copy(nativeReviewToken = "replacement")))
            assertNull(follow(bound.copy(savePath = place.path)))
            assertNull(follow(bound.copy(identityUnresolved = true)))
            assertNull(follow(bound.copy(verifiedV2Identity = identity.copy(v1 = null))))
            assertNull(boundLocalDetailTarget(saved, listOf(row), listOf(bound, bound)))
            assertNull(boundLocalDetailTarget(saved, listOf(row.copy(identityUnresolved = false)), listOf(bound)))
            assertNull(boundLocalDetailTarget(saved, emptyList(), listOf(bound)))
            assertTrue(receiver.stoppedBindingTrackers(row).isEmpty())
            receiver.close()
            val restored = requireNotNull(engine(state).exactStatus(identity))
            assertTrue(restored.stopped)
            assertEquals(0L, restored.payloadDownloadedBytes)
            assertEquals(count, restored.trackers?.total)
        }
    }

    @Test fun reviewedDiscoveryPinsBothTopicsRegistrationAndPlaceWithoutWideningTheSession() {
        val engine = engine(temp.newFolder("discovery"))
        val port = EngineLocalDetailsPort(engine)
        for (pure in listOf(true, false)) {
            val file = temp.newFile("discovery-$pure.bin").apply { writeBytes(ByteArray(65536)) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val row = (engine.addStoppedChecked(bytes, temp.newFolder(), id) as LocalAddResult.AddedStopped).status
            val owner = LocalFolderOwner(id, row.nativeReviewToken, row.savePath)
            assertEquals(null, port.verifiedDiscovery(owner.copy(token = "old")))
            assertEquals(null, port.verifiedDiscovery(owner.copy(place = "/changed")))
            val before = requireNotNull(port.verifiedDiscovery(owner))
            assertTrue(!before.engineDht && before.pexAllowed)
            assertEquals(LocalDiscoveryOutcome.APPLIED,
                port.setDiscovery(row.infoHash, before.dhtAllowed, false, before.lsdAllowed, before))
            val blocked = requireNotNull(port.verifiedDiscovery(owner))
            assertEquals(before.copy(pexAllowed = false), blocked)
            assertEquals(LocalDiscoveryOutcome.UNCONFIRMED,
                port.setDiscovery(row.infoHash, before.dhtAllowed, true, before.lsdAllowed, before))
            assertEquals(blocked, port.verifiedDiscovery(owner))
            assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
        }
    }

    @Test fun earlierCollectionsRequireBothSetsAndTheSameHybridRegistration() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = io.github.gamesbyian.chunks.TransferCollectionStore(app)
        val scope = io.github.gamesbyian.chunks.TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val local = engine(temp.newFolder("state"))
        val place = temp.newFolder("destination")
        val file = temp.newFile("notes.bin").apply { writeBytes(ByteArray(65537)) }
        val definition = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(definition).identity
        val key = requireNotNull(id.v1)
        local.addStoppedChecked(definition, place, id) as LocalAddResult.AddedStopped
        val owner = requireNotNull(local.readVerifiedInfohashes(key))
        val pair = id.encode()
        assertTrue(store.add("remote", key, "Remote"))
        assertNull(store.earlierMemberships(owner))
        assertTrue(store.add(scope, key, "History"))
        assertTrue(store.add(scope, key, "Watch"))
        assertTrue(store.add(scope, pair, "WATCH"))
        val original = requireNotNull(store.earlierMemberships(owner))
        assertEquals(listOf("History"), original.available)
        assertTrue(!store.copyMembership(original, owner, "History") { false })
        assertTrue(!store.copyMembership(original, owner.copy(nativeRegistration = "other"), "History") { true })
        assertTrue(!store.copyMembership(original, owner, "Remote") { true })
        assertTrue(store.add(scope, pair, "Keep"))
        assertTrue(!store.copyMembership(original, owner, "History") { true })
        val changed = requireNotNull(store.earlierMemberships(owner))
        assertTrue(store.add(scope, key, "Later"))
        assertTrue(!store.copyMembership(changed, owner, "History") { true })
        val current = requireNotNull(store.earlierMemberships(owner))
        assertNull(local.withEarlierLocalOwner(owner.copy(nativeRegistration = "other"), { true }) {
            error("A stale registration must not copy")
        })
        var authorizationChecks = 0
        assertNull(local.withEarlierLocalOwner(owner, { ++authorizationChecks == 1 }) {
            error("A withdrawn review must not copy")
        })
        assertEquals(true, local.withEarlierLocalOwner(owner, { true }) {
            store.copyMembership(current, owner, "History") { true }
        })
        assertTrue(!store.copyMembership(current, owner, "History") { true })
        val fresh = io.github.gamesbyian.chunks.TransferCollectionStore(app)
        assertEquals(listOf("History", "Keep", "WATCH"), fresh.readForEdit(scope, pair))
        assertEquals(listOf("History", "Later", "Watch"), fresh.readForEdit(scope, key))
        assertEquals(listOf("Remote"), fresh.readForEdit("remote", key))
    }

    @Test fun earlierLocalNoteRequiresAnUnchangedHybridRegistrationAndTwoUnchangedNoteKeys() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val notes = io.github.gamesbyian.chunks.TransferNotesStore(app)
        val scope = io.github.gamesbyian.chunks.TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val local = engine(temp.newFolder("state"))
        val place = temp.newFolder("destination")
        val file = temp.newFile("notes.bin").apply { writeBytes(ByteArray(65537)) }
        val definition = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(definition).identity
        val key = requireNotNull(id.v1)
        local.addStoppedChecked(definition, place, id) as LocalAddResult.AddedStopped
        val owner = requireNotNull(local.readVerifiedInfohashes(key))
        notes.save("remote", key, "", "Other client")
        assertNull(notes.earlierNote(owner))
        notes.save(scope, key, "", "Original")
        assertEquals("", notes.read(scope, id.encode()).text)
        val earlier = requireNotNull(notes.earlierNote(owner))
        assertTrue(!notes.copyEarlierNote(earlier, owner.copy(nativeRegistration = "stale")) { true })
        assertTrue(!notes.copyEarlierNote(earlier, owner) { false })
        notes.save(scope, key, "Original", "Updated")
        assertTrue(!notes.copyEarlierNote(earlier, owner) { true })
        val fresh = requireNotNull(notes.earlierNote(owner))
        assertTrue(notes.copyEarlierNote(fresh, local.readVerifiedInfohashes(key)) { true })
        val reopened = io.github.gamesbyian.chunks.TransferNotesStore(app)
        assertEquals("Updated", reopened.read(scope, id.encode()).text)
        assertEquals("Updated", reopened.read(scope, key).text)
        assertEquals("Other client", reopened.read("remote", key).text)
        assertNull(reopened.earlierNote(owner))
        assertTrue(!notes.copyEarlierNote(fresh, owner) { true })
        assertNull(notes.reviewedShareBytes(scope, id.encode(), "Updated"))

        val old = listOf(TransferAnnotation("Episode", AnnotationType.INTEGER, "12"))
        val updated = old + TransferAnnotation("Viewed", AnnotationType.FLAG, "false")
        notes.saveAnnotations("remote", key, emptyList(), old)
        assertNull(notes.earlierAnnotations(owner))
        notes.saveAnnotations(scope, key, emptyList(), old)
        val choice = requireNotNull(notes.earlierAnnotations(owner))
        assertTrue(!notes.copyEarlierAnnotations(choice, owner.copy(nativeRegistration = "stale")) { true })
        assertTrue(!notes.copyEarlierAnnotations(choice, owner) { false })
        notes.saveAnnotations(scope, key, old, updated)
        assertTrue(!notes.copyEarlierAnnotations(choice, owner) { true })
        val latest = requireNotNull(notes.earlierAnnotations(owner))
        assertTrue(notes.copyEarlierAnnotations(latest, local.readVerifiedInfohashes(key)) { true })
        assertTrue(!notes.copyEarlierAnnotations(latest, owner) { true })
        val cold = io.github.gamesbyian.chunks.TransferNotesStore(app)
        assertEquals(updated, cold.readAnnotations(scope, id.encode()).values)
        assertEquals(updated, cold.readAnnotations(scope, key).values)
        assertEquals(old, cold.readAnnotations("remote", key).values)
        assertNull(cold.reviewedAnnotations(scope, id.encode(), updated))
        assertEquals("Updated", cold.read(scope, id.encode()).text)
    }

    @Test fun pureV2MediaReviewReadsVerifiedTracksAndRefusesStaleOrIncompleteFiles() {
        val engine = engine(temp.newFolder("state"))
        val dir = temp.newFolder("source")
        val file = File(dir, "tracks.mkv")
        file.writeBytes(requireNotNull(javaClass.classLoader!!.getResource("media-fixtures/embedded/tracks.mkv")).readBytes())
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
        val row = requireNotNull(engine.exactStatus(id))
        val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val files = requireNotNull(engine.reviewV2Files(expected)).files
        fun media(rows: List<LocalTransferFile>) = io.github.gamesbyian.chunks.LocalCompletedMediaFiles(
            row.savePath, rows, io.github.gamesbyian.chunks.media.HostMediaReadPort)
        val source = media(files)
        val hint = source.inspectableFiles.single()
        val tracks = requireNotNull(io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector.inspect(
            requireNotNull(source.open(hint))))
        assertEquals(listOf("eng", "jpn"), tracks.audio.map { it.language })
        assertTrue(media(files.map { it.copy(doneBytes = 0) }).inspectableFiles.isEmpty())
        assertNull(engine.reviewV2Files(expected.copy(localRegistration = "stale")))
        assertNull(engine.reviewV2Files(expected.copy(reportedSaveFolder = temp.root.path)))
        assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
    }

    @Test fun diskReviewRejectsAChangedRegistrationAndLayout() {
        val engine = engine(temp.newFolder("state"))
        val dir = temp.newFolder("source")
        val bytes = ByteArray(65536).also { Random(55).nextBytes(it) }
        val file = File(dir, "seed.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
        val row = requireNotNull(engine.exactStatus(id))
        val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        assertEquals(LocalCommandOutcome.REFUSED, engine.recheckDetail(expected.copy(localRegistration = "old")).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckDetail(expected).outcome)
        assertTrue(engine.saveResumeDataFor(row.infoHash))
        assertEquals(true, engine.savedFolderMatches(LocalFolderOwner(id, row.nativeReviewToken, row.savePath)))
        val files = requireNotNull(engine.reviewV2Files(expected)).files
        assertEquals(List(4) { true }, engine.swarmSearchPieces(id, row.nativeReviewToken, row.savePath))
        val digest = requireNotNull(id.v2)
        val alias = id.copy(v2 = digest.dropLast(1) + if (digest.endsWith("0")) "1" else "0")
        assertEquals(null, engine.swarmSearchPieces(alias, row.nativeReviewToken, row.savePath))
        val map = requireNotNull(engine.readVerifiedPieceMap(row.infoHash, row.nativeReviewToken, row.savePath, id))
        assertEquals(4, map.verifiedPieces)
        assertEquals(LocalVerifiedPieceMap.RecoveryBytes(65536, 65536, 0), map.recovery)
        assertEquals(null, engine.readVerifiedPieceMap(row.infoHash, row.nativeReviewToken, row.savePath, alias))
        assertEquals(null, engine.readVerifiedPieceMap(row.infoHash, row.nativeReviewToken, row.savePath))
        val present = requireNotNull(engine.checkV2Disk(expected, files) { true })
        assertEquals(1, present.count(LocalFileDiskCheck.Status.PRESENT))
        assertEquals(null, engine.checkV2Disk(expected.copy(localRegistration = "stale"), files) { true })
        assertEquals(null, engine.checkV2Disk(expected, listOf(files.single().copy(path = "other"))) { true })
        var samples = 0
        assertEquals(null, engine.checkV2Disk(expected, files) { ++samples == 1 })
        assertArrayEquals(bytes, file.readBytes())
        assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
    }

    @Test fun stoppedV2WebSeedsRequireFullRegistrationAndPersistAcrossRestart() = verifyWebSeeds(true)

    @Test fun stoppedHybridWebSeedsRequireBothTopicsAndPersistAcrossRestart() = verifyWebSeeds(false)

    private fun verifyWebSeeds(pure: Boolean) {
        val state = temp.newFolder("seed-state")
        val first = engine(state)
        val file = temp.newFile("mirror.bin").apply { writeBytes(ByteArray(65536) { 5 }) }
        val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
            if (pure) flags(TorrentBuilder.V2_ONLY)
        }.generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
        assertEquals(pure, id.v1 == null)
        val added = (first.addStoppedChecked(bytes, temp.newFolder("down"), id) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, first.recheckRegistration(added).outcome)
        val row = requireNotNull(first.exactStatus(id))
        val shown = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val port = EngineLocalDetailsPort(first)
        assertEquals(null, port.verifiedWebSeeds(shown.copy(localRegistration = "stale")))
        assertEquals(null, port.verifiedWebSeeds(shown.copy(reportedSaveFolder = "/changed")))
        assertEquals(null, port.verifiedWebSeeds(shown.copy(localIdentityUnresolved = true)))
        if (!pure) {
            val v1Only = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, row.infoHash)
            assertEquals(null, port.verifiedWebSeeds(shown.copy(key = v1Only)))
        }
        val review = requireNotNull(port.verifiedWebSeeds(shown)?.editWitness)
        val url = "https://mirror.example/mirror.bin"
        assertEquals(LocalWebSeedEditOutcome.CREDENTIALS, port.addWebSeed(row.infoHash, review, "https://name:secret@mirror.example/a"))
        assertEquals(LocalWebSeedEditOutcome.APPLIED, port.addWebSeed(row.infoHash, review, url))
        assertEquals(LocalWebSeedEditOutcome.CHANGED, port.addWebSeed(row.infoHash, review, "https://other.example/b"))
        val original = requireNotNull(port.verifiedWebSeeds(shown))
        val replacement = "https://second.example/mirror.bin"
        val witness = requireNotNull(original.replacementWitness)
        val token = original.tokens.single()
        assertEquals(LocalWebSeedEditOutcome.CHANGED, port.replaceWebSeed(row.infoHash,
            requireNotNull(original.editWitness), token, replacement))
        assertEquals(LocalWebSeedEditOutcome.APPLIED, port.replaceWebSeed(row.infoHash, witness, token, replacement))
        assertEquals(LocalWebSeedEditOutcome.CHANGED, port.replaceWebSeed(row.infoHash, witness, token, url))
        val previous = requireNotNull(port.verifiedWebSeeds(shown))
        assertEquals(1, previous.seeds.size)
        assertEquals("second.example", previous.seeds.single().second)
        assertTrue(requireNotNull(first.exactStatus(id)).stopped)
        fun verifyExport(device: LocalTorrentEngine, includeSeed: Boolean) {
            val exported = requireNotNull(device.exportTorrentFile(row.infoHash))
            val reader = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
            assertEquals(id, reader.inspectV2(exported).identity)
            assertArrayEquals(reader.trackerlessV2Copy(bytes, id), reader.trackerlessV2Copy(exported, id))
            val text = String(exported, Charsets.ISO_8859_1)
            assertEquals(includeSeed, text.contains(replacement))
            assertTrue(!text.contains(url) && !text.contains("other.example"))
        }
        verifyExport(first, true)
        first.close()
        engines.remove(first)
        val second = engine(state)
        val fresh = requireNotNull(second.exactStatus(id))
        val next = EngineLocalDetailsPort(second)
        assertEquals(null, next.verifiedWebSeeds(shown))
        val current = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, fresh)
        val restored = requireNotNull(next.verifiedWebSeeds(current))
        verifyExport(second, true)
        assertEquals(previous.seeds, restored.seeds)
        assertEquals(LocalWebSeedEditOutcome.CHANGED, next.removeWebSeed(row.infoHash,
            requireNotNull(previous.editWitness), previous.tokens.single()))
        assertEquals(LocalWebSeedEditOutcome.APPLIED, next.removeWebSeed(row.infoHash,
            requireNotNull(restored.editWitness), restored.tokens.single()))
        assertTrue(requireNotNull(next.verifiedWebSeeds(current)).seeds.isEmpty())
        assertTrue(requireNotNull(second.exactStatus(id)).stopped)
        verifyExport(second, false)
        second.close()
        engines.remove(second)
        assertTrue(requireNotNull(engine(state).webSeedView(row.infoHash)).seeds.isEmpty())
    }

    @Test fun watchdogSettingsNeverFollowAReplacementOrAnEarlierDigest() {
        for (kind in 1..3) {
            val engine = engine(temp.newFolder())
            val file = temp.newFile().apply { writeBytes(ByteArray(65536) { 42 }) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (kind == 1) flags(TorrentBuilder.V1_ONLY)
                if (kind == 2) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val owner = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(bytes).identity
            val place = temp.newFolder()
            val added = if (kind == 1) engine.addStoppedChecked(bytes, place)
                else engine.addStoppedChecked(bytes, place, owner)
            val row = (added as LocalAddResult.AddedStopped).status
            val key = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row).key.storedIdentity()
            val expected = LocalFolderOwner(owner, row.nativeReviewToken, row.savePath)
            assertEquals(expected.token, engine.watchdogRegistration(key, expected))
            assertNull(engine.watchdogRegistration(key, expected.copy(token = "earlier")))
            assertNull(engine.watchdogRegistration(key, expected.copy(place = temp.newFolder().path)))
            if (kind != 1) assertNull(engine.watchdogRegistration(row.infoHash, expected))
        }
    }

    @Test fun detailsShareModePinsTheFullOwnerAndRestoresChoicesForBothBep52Kinds() {
        fun restart(old: LocalTorrentEngine, state: File): LocalTorrentEngine {
            assertTrue(old.saveResumeData() >= 1)
            old.close()
            engines.remove(old)
            return engine(state).also { assertTrue(it.restoreProblems.toString(), it.restoreProblems.isEmpty()) }
        }
        for (pure in listOf(true, false)) {
            val state = temp.newFolder()
            var engine = engine(state)
            val file = temp.newFile().apply { writeBytes(ByteArray(65536) { 42 }) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val added = (engine.addStoppedChecked(bytes, temp.newFolder(), id) as LocalAddResult.AddedStopped).status
            val key = added.infoHash
            assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilePriority(key, requireNotNull(engine.files(key)).single(), 1))
            fun observation() = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL,
                requireNotNull(engine.exactStatus(id)))
            val row = observation()
            val port = EngineLocalDetailsPort(engine)
            val hash = row.key.infoHash
            assertEquals(if (pure) 64 else 40, hash.length)
            assertEquals(null, port.reviewShareMode(hash, row.copy(localRegistration = "stale")))
            assertEquals(null, port.reviewShareMode(hash, row.copy(reportedSaveFolder = state.path)))
            val before = requireNotNull(port.reviewShareMode(hash, row))
            assertTrue(!before.second.live)
            assertEquals(LocalShareModeOutcome.ENTERED, port.enterShareMode(before.first))
            assertTrue(requireNotNull(port.reviewShareMode(hash, row)).second.recorded)
            engine = restart(engine, state)
            val reopened = EngineLocalDetailsPort(engine)
            assertEquals(null, reopened.reviewShareMode(hash, row))
            assertEquals(LocalShareModeOutcome.NOT_STOPPED, reopened.exitShareMode(before.first))
            val after = requireNotNull(reopened.reviewShareMode(hash, observation()))
            assertTrue(after.second.live && after.second.recorded)
            assertEquals(LocalShareModeOutcome.EXITED, reopened.exitShareMode(after.first))
            engine = restart(engine, state)
            assertEquals(listOf(1), requireNotNull(engine.files(key)).map { it.priority })
            assertEquals(LocalShareModeStatus(false, false, true), engine.shareMode(key))
            assertTrue(observation().started == false)
        }
    }

    @Test fun superSeedRequiresTheExactReviewedFolderAndRestoresBothBep52Kinds() {
        val state = temp.newFolder("state")
        val instance = engine(state)
        val ids = listOf(true, false).map { pure ->
            val place = temp.newFolder()
            val file = File(place, "seed-$pure.bin").apply { writeBytes(ByteArray(48000).also { Random(17).nextBytes(it) }) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val added = instance.addStoppedChecked(bytes, place, identity) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, instance.recheckRegistration(added.status).outcome)
            val row = requireNotNull(instance.exactStatus(identity))
            assertEquals(LocalSuperSeedingOutcome.UNCONFIRMED, instance.setSuperSeeding(row.infoHash, true,
                reviewed = row.copy(savePath = state.path)))
            assertEquals(false, instance.superSeeding(row.infoHash))
            assertEquals(LocalSuperSeedingOutcome.APPLIED, instance.setSuperSeeding(row.infoHash, true, reviewed = row))
            identity
        }
        instance.close()
        val restored = engine(state)
        for (id in ids) {
            val row = requireNotNull(restored.exactStatus(id))
            assertTrue(row.stopped)
            assertEquals(true, restored.superSeeding(row.infoHash))
            assertEquals(LocalSuperSeedingOutcome.APPLIED, restored.setSuperSeeding(row.infoHash, false, reviewed = row))
        }
    }

}
