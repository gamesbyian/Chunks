package io.github.gamesbyian.chunks.interop

import io.github.gamesbyian.chunks.BatchQueueEdge
import io.github.gamesbyian.chunks.StoppedBatchQueue
import io.github.gamesbyian.chunks.planBatchQueue
import io.github.gamesbyian.chunks.runBatchQueues
import io.github.gamesbyian.chunks.tickProtocolRemotePolicies
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.AddFinishOrder
import io.github.gamesbyian.chunks.DeclaredAddFile
import io.github.gamesbyian.chunks.enableReportedFinishInOrderAfterAdd
import io.github.gamesbyian.chunks.stepReportedFinishInOrder
import io.github.gamesbyian.chunks.FinishInOrderScopes
import io.github.gamesbyian.chunks.FinishInOrderStore
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.removeSelectedJobs
import io.github.gamesbyian.chunks.TypedRemoveTarget
import io.github.gamesbyian.chunks.RoutingHistory
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.ClientBatchJob
import io.github.gamesbyian.chunks.ClientBatchResult
import io.github.gamesbyian.chunks.LocalClientPlaces
import io.github.gamesbyian.chunks.LocalTorrentClient
import io.github.gamesbyian.chunks.LocalWriteFence
import io.github.gamesbyian.chunks.ProtocolMoveTarget
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.ProtocolOperationReceipts
import io.github.gamesbyian.chunks.TransferMoveStore
import io.github.gamesbyian.chunks.copyClientJobs
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.finishClientMoves
import io.github.gamesbyian.chunks.finishableClientMoves
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedBatchLifecycle
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.performFullJobRemove
import io.github.gamesbyian.chunks.reviewClientMoves
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.FullIdentityJobTransfer
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.seeding.RateLimit
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import io.github.gamesbyian.chunks.typedLifecycleAdapter
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Full-identity job Copy/Move against two real disposable qBittorrent 5.1/5.3 daemons
 * (CHUNKS_INTEROP_QB5_URL and CHUNKS_INTEROP_QB5B_URL, sharing QB5_USER/QB5_PASS)
 * and the real Local engine. Job-only: no payload is downloaded or deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FullIdentityJobInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()

    private fun local(): LocalTorrentClient {
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder())).also { it.start(); engines += it }
        val place = temp.newFolder()
        return LocalTorrentClient({ engine }, places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.canonicalPath
            override fun resolve(directory: String?) = place.canonicalFile
        }, fence = LocalWriteFence.singleWriter)
    }

    /** [payload] receives the job's files under its name, for a daemon that should already hold them. */
    private fun definition(v2Only: Boolean, payload: java.io.File? = null): ByteArray {
        val random = SecureRandom()
        val name = "chunks-full-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val files = listOf("a.bin" to ByteArray(96 * 1024), "b.bin" to ByteArray(70 * 1024 + 5))
            .onEach { random.nextBytes(it.second) }
        payload?.let { root -> files.forEach { (f, b) -> java.io.File(root, "$name/$f").apply { parentFile!!.mkdirs(); writeBytes(b) } } }
        return TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
            files.map { (f, b) -> TorrentMetainfoBuilder.Entry(listOf(f), b.size.toLong()) { b.inputStream() } },
            trackerTiers = listOf(listOf("http://127.0.0.1:9/announce")), pieceLength = 16 * 1024,
            hybrid = !v2Only), v2Only = v2Only).torrent
    }

    @Test fun copiesAndMovesPureV2AndHybridJobsBetweenRealDaemonsAndThisDevice() = runBlocking {
        val first = env("QB5_URL")
        val second = env("QB5B_URL")
        assumeTrue("Two real qBittorrent 5.x daemons are not configured", first.isNotEmpty() && second.isNotEmpty())
        fun remote(url: String) = QBittorrentClient(RemoteCredentials(url, env("QB5_USER"), env("QB5_PASS")))
        val a = remote(first)
        val b = remote(second)
        val device = local()
        withContext(RemoteWriteOwnerFence { true }) {
            for (v2Only in listOf(true, false)) {
                val bytes = definition(v2Only)
                val id = TorrentMetainfoReader.inspectV2(bytes).identity
                var writes = 0
                val seeded = a.addFullStopped(id, bytes) { writes++ }
                assertTrue("seed v2Only=$v2Only: $seeded", seeded is ClientOperationOutcome.Verified)
                assertEquals(id.storedIdentity(), seeded.hash)
                assertEquals(1, writes)
                move("a to b", a, b, id)
                move("b to device", b, device, id)
                move("device to a", device, a, id)
                // A duplicate destination and a re-added source are refused without a write.
                assertTrue(b.addFullStopped(id, bytes) {} is ClientOperationOutcome.Verified)
                val duplicate = FullIdentityJobTransfer(a, b).copy(id, { error("No write expected") })
                assertTrue("$duplicate", duplicate is FullIdentityJobTransfer.CopyResult.Refused)
                val reviewed = requireNotNull(a.fullJob(id))
                assertTrue(a.removeFullJob(reviewed) {} is ClientOperationOutcome.Verified)
                Thread.sleep(1100) // qBittorrent reports whole seconds.
                assertTrue(a.addFullStopped(id, bytes) {} is ClientOperationOutcome.Verified)
                val stale = FullIdentityJobTransfer(a, b).retireSource(reviewed, { error("No journal expected") })
                assertTrue("$stale", stale is ClientOperationOutcome.Refused)
                assertNotNull(a.fullJob(id))
            }
        }
    }

    @Test fun aMixedBatchCopiesAndFinishesFullIdentityJobsThroughTheSharedReceiptsAndJournal() = runBlocking {
        val first = env("QB5_URL")
        val second = env("QB5B_URL")
        assumeTrue("Two real qBittorrent 5.x daemons are not configured", first.isNotEmpty() && second.isNotEmpty())
        fun remote(url: String) = QBittorrentClient(RemoteCredentials(url, env("QB5_USER"), env("QB5_PASS")))
        val a = remote(first)
        val b = remote(second)
        val device = local()
        val (idA, idB) = listOf("a", "b").map { it.repeat(64) }
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProtocolOperationReceipts.install(context)
        val receipts = ProtocolOperationReceipts.owner
        val connections = listOf(idA to a, EnvironmentSnapshots.LOCAL.value to device, idB to b).associate { (id, client) ->
            id to ProtocolMoveTarget(id, id, "scope-$id") { ClientOperations(client) }
        }
        fun history(source: String, identity: TorrentIdentity) = RoutingHistory(context.noBackupFilesDir,
            "scope-$source", "scope-$idB", identity.storedIdentity())
        val ids = listOf(true, false).map { v2Only ->
            val bytes = definition(v2Only)
            TorrentMetainfoReader.inspectV2(bytes).identity.also { id ->
                val owner = if (v2Only) a else device
                val seeded = withContext(RemoteWriteOwnerFence { true }) { owner.addFullStopped(id, bytes) {} }
                assertTrue("$seeded", seeded is ClientOperationOutcome.Verified)
            }
        }
        val jobs = listOf(idA to ids[0], EnvironmentSnapshots.LOCAL.value to ids[1]).map { (client, id) ->
            ClientBatchJob(UnifiedTransferKey.verified(EnvironmentId(client), id), "job", false)
        }
        val copied = mutableListOf<ClientBatchResult>()
        copyClientJobs(context, receipts, jobs, connections, connections.getValue(idB), false, { true }) { copied += it }
        assertEquals("$copied", listOf(true, true), copied.map { it.done })
        ids.forEach { assertNotNull(b.fullJob(it)) }
        val sources = listOf(idA, EnvironmentSnapshots.LOCAL.value).zip(ids)
        copyClientJobs(context, receipts, jobs, connections, connections.getValue(idB), false, { true }) {}
        sources.forEach { (source, id) ->
            assertEquals(RoutingHistory.Copy.VERIFIED, history(source, id).read().getOrNull()?.copy)
        }
        val reviewed = reviewClientMoves(finishableClientMoves(TransferMoveStore(context), connections))
        assertEquals(2, reviewed.size)
        assertTrue(reviewed.none { it.changed })
        val finished = mutableListOf<ClientBatchResult>()
        finishClientMoves(context, receipts, reviewed, { true }) { finished += it }
        assertEquals("$finished", listOf(true, true), finished.map { it.done })
        assertNull(a.fullJob(ids[0]))
        assertNull(device.fullJob(ids[1]))
        ids.forEach { assertNotNull(b.fullJob(it)) }
        assertEquals(RoutingHistory.Seen.TARGET_ONLY, RoutingHistory.inspectFull({ true },
            { a.fullJob(ids[0]) }, { b.fullJob(ids[0]) })?.seen)
        assertTrue(finishableClientMoves(TransferMoveStore(context), connections).isEmpty())
        ids.forEach { id ->
            val removed = performFullJobRemove(receipts, idB, b, requireNotNull(b.fullJob(id))) { true }
            assertTrue("$removed", removed is ClientOperationOutcome.Verified)
            assertNull(b.fullJob(id))
            assertFalse(receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(idB, id.storedIdentity())))
        }
    }

    @Test fun aReviewedSelectionRemovesOnlyItsJobsFromASavedClientAndKeepsFiles() = runBlocking {
        val first = env("QB5_URL")
        assumeTrue("A real qBittorrent 5.x daemon is not configured", first.isNotEmpty())
        val a = QBittorrentClient(RemoteCredentials(first, env("QB5_USER"), env("QB5_PASS")))
        val id = "c".repeat(64)
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProtocolOperationReceipts.install(context)
        val ids = listOf(true, false).map { v2Only ->
            val bytes = definition(v2Only)
            TorrentMetainfoReader.inspectV2(bytes).identity.also { identity ->
                val added = withContext(RemoteWriteOwnerFence { true }) { a.addFullStopped(identity, bytes) {} }
                assertTrue("$added", added is ClientOperationOutcome.Verified)
            }
        }
        val rows = ids.map { identity ->
            val job = requireNotNull(a.fullJob(identity))
            UnifiedTransferObservation(UnifiedTransferKey.verified(EnvironmentId(id), identity), job.name, job.name,
                null, null, false, null, null, null)
        }
        val targets = mapOf(EnvironmentId(id) to TypedRemoveTarget("qB", { ClientOperations(a) }) { true })
        val renamed = removeSelectedJobs(context, listOf(rows[0].copy(originalName = "another")), targets) { true }
        assertNotNull("$renamed", a.fullJob(ids[0]))
        val lines = removeSelectedJobs(context, rows, targets) { true }
        ids.forEach { assertNull("$lines", a.fullJob(it)) }
        assertTrue("$lines", lines.all { it.endsWith("Removed from qB; files kept.") })

        // A v1 job takes the same selection path through the shared typed operations.
        val hash = java.security.MessageDigest.getInstance("SHA-1").digest(java.util.UUID.randomUUID().toString()
            .encodeToByteArray()).joinToString("") { "%02x".format(it) }
        val added = withContext(RemoteWriteOwnerFence { true }) {
            ClientOperations(a).add(ClientAddRequest(ClientAddSource.Magnet("magnet:?xt=urn:btih:$hash"), null, false))
        }
        assertTrue("$added", added is ClientOperationOutcome.Verified)
        val job = requireNotNull(a.torrent(hash))
        val row = UnifiedTransferObservation(UnifiedTransferKey.of(EnvironmentId(id), hash), job.name, job.name,
            null, null, false, null, null, null)
        val removed = removeSelectedJobs(context, listOf(row), targets) { true }
        assertNull("$removed", a.torrent(hash))
    }

    @Test fun aReviewedSelectionOrdersAndRemovesThisDevicesV1AndFullIdentityJobs() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProtocolOperationReceipts.install(context)
        val device = local()
        val name = "chunks-v1-" + System.nanoTime()
        val source = ClientAddSource.TorrentFile(("d4:infod6:lengthi16384e4:name" + name.length + ":" + name +
            "12:piece lengthi16384e6:pieces20:" + "a".repeat(20) + "ee").encodeToByteArray())
        val hash = source.infoHash
        val added = withContext(RemoteWriteOwnerFence { true }) {
            ClientOperations(device).add(ClientAddRequest(source, null, false))
        }
        assertTrue("$added", added is ClientOperationOutcome.Verified)
        val bytes = definition(true)
        val full = TorrentMetainfoReader.inspectV2(bytes).identity
        withContext(RemoteWriteOwnerFence { true }) { device.addFullStopped(full, bytes) {} }
        val job = requireNotNull(device.torrent(hash))
        val fullJob = requireNotNull(device.fullJob(full))
        val registration = fullJob.registration as io.github.gamesbyian.chunks.rpc.LocalJobRegistration
        val token = registration.token
        val v1Row = UnifiedTransferObservation(UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, hash), job.name, job.name,
            null, null, false, null, null, null, localRegistration = requireNotNull(job.localRegistration).token)
        val fullRow = UnifiedTransferObservation(UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, full), fullJob.name,
            fullJob.name, null, null, false, null, null, null, localRegistration = token,
            reportedSaveFolder = registration.place)

        // Queue priority: the v2 job goes ahead of the v1 job and back, each from one reviewed native order.
        suspend fun order(row: UnifiedTransferObservation, edge: BatchQueueEdge): List<String> {
            val queue = StoppedBatchQueue(device, EnvironmentSnapshots.LOCAL.value, device.queueRoster())
            return runBatchQueues(listOf(planBatchQueue(EnvironmentSnapshots.LOCAL, "This device", queue, listOf(row), edge) { true }),
                ProtocolOperationReceipts.owner) { true }
        }
        val locator = full.legacyLocator()
        assertEquals(2, device.queueRoster().position(locator))
        val front = order(fullRow, BatchQueueEdge.FRONT)
        assertEquals("$front", 1, device.queueRoster().position(locator))
        val v1Front = order(v1Row, BatchQueueEdge.FRONT)
        assertEquals("$v1Front", 2, device.queueRoster().position(locator))
        val stale = order(fullRow.copy(localRegistration = "f".repeat(token.length)), BatchQueueEdge.FRONT)
        assertEquals("$stale", 2, device.queueRoster().position(locator))

        val rows = listOf(v1Row, fullRow)
        val targets = mapOf(EnvironmentSnapshots.LOCAL to TypedRemoveTarget("this device", { ClientOperations(device) }) { true })
        // Another registration of the same torrent is never removed on this review.
        val other = removeSelectedJobs(context, rows.map { it.copy(localRegistration = "f".repeat(token.length)) }, targets) { true }
        assertNotNull("$other", device.torrent(hash))
        assertNotNull("$other", device.fullJob(full))
        val lines = removeSelectedJobs(context, rows, targets) { true }
        assertNull("$lines", device.torrent(hash))
        assertNull("$lines", device.fullJob(full))
        assertEquals("$lines", listOf("${job.name}: Removed from this device; files kept.",
            "${fullJob.name}: Removed from this device; files kept."), lines)
    }

    @Test fun finishInOrderMovesARunningFullIdentityJobThroughItsFilesAndKeepsAPersonsChoice() = runBlocking {
        val first = env("QB5_URL")
        assumeTrue("A real qBittorrent 5.x daemon is not configured", first.isNotEmpty())
        val a = QBittorrentClient(RemoteCredentials(first, env("QB5_USER"), env("QB5_PASS")))
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProtocolOperationReceipts.install(context)
        for (v2Only in listOf(true, false)) {
            val bytes = definition(v2Only)
            val identity = TorrentMetainfoReader.inspectV2(bytes).identity
            val added = withContext(RemoteWriteOwnerFence { true }) { a.addFullStopped(identity, bytes) {} }
            assertTrue("$added", added is ClientOperationOutcome.Verified)
            val registration = requireNotNull(a.reportedMagnet(identity)?.reportedBep52)
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                a.setReportedStarted(registration, true)
            }
            val files = requireNotNull(a.reportedOrderFiles(registration))
            assertTrue("${files.size}", files.size > 1)
            val store = FinishInOrderStore(context, FinishInOrderScopes.protocol("d".repeat(64)))
            val planner = files.map(ClientFinishInOrderPort::asPlannerFile)
            val order = planner.map { it.index }
            val policy = FinishInOrderPlanner.policyFor(FinishInOrderPlanner.Mode.BALANCED, planner, order)
            val hash = registration.receiptHash
            assertTrue(store.save(hash, FinishInOrderRecord(policy)))
            // The background pass applies the first step.
            tickProtocolRemotePolicies(context, "d".repeat(64), FinishInOrderStore.scheduledPolicies(context),
                { true }) { ClientOperations(a) }
            val after = requireNotNull(a.reportedOrderFiles(registration)).associate { it.index to it.priority }
            assertEquals("$after", ClientFilePriority.HIGH, after[order.first()])
            assertEquals(ClientFilePriority.NORMAL, after[order.last()])
            // A person's own later change is kept, not overwritten.
            val outcome = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                a.setReportedFileLevels(registration, mapOf(order.last() to ClientFilePriority.HIGH)) { true }
            }
            assertTrue("$outcome", outcome is ClientOperationOutcome.Verified)
            stepReportedFinishInOrder(a, registration, store, { true }, "d".repeat(64))
            assertEquals(ClientFilePriority.HIGH,
                requireNotNull(a.reportedOrderFiles(registration)).associate { it.index to it.priority }[order.last()])
            // An order the person arranged before adding is the one that runs, not the detected one.
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                a.setReportedFileLevels(registration, order.associateWith { ClientFilePriority.NORMAL }) { true }
            }
            val arranged = AddFinishOrder(FinishInOrderPlanner.Mode.BALANCED, planner.reversed().map {
                DeclaredAddFile(it.index, it.path, it.sizeBytes) })
            val note = enableReportedFinishInOrderAfterAdd(context, a, "d".repeat(64), registration, { true }, arranged)
            assertTrue(note, note.startsWith("Finish in Order is on"))
            val own = requireNotNull(a.reportedOrderFiles(registration)).associate { it.index to it.priority }
            assertEquals("$own", ClientFilePriority.HIGH, own[order.last()])
            assertEquals("$own", ClientFilePriority.NORMAL, own[order.first()])
            performFullJobRemove(ProtocolOperationReceipts.owner, "d".repeat(64), a,
                requireNotNull(a.fullJob(identity))) { true }
        }
    }

    @Test fun aReviewedBatchStartsAndStopsFullIdentityAndV1JobsOnASavedClient() = runBlocking {
        val first = env("QB5_URL")
        assumeTrue("A real qBittorrent 5.x daemon is not configured", first.isNotEmpty())
        val a = QBittorrentClient(RemoteCredentials(first, env("QB5_USER"), env("QB5_PASS")))
        val id = RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, first, env("QB5_USER")).value
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProtocolOperationReceipts.install(context)
        val receipts = ProtocolOperationReceipts.owner
        val identities = listOf(true, false).map { v2Only ->
            val bytes = definition(v2Only)
            TorrentMetainfoReader.inspectV2(bytes).identity.also {
                val seeded = withContext(RemoteWriteOwnerFence { true }) { a.addFullStopped(it, bytes) {} }
                assertTrue("$seeded", seeded is ClientOperationOutcome.Verified)
            }
        }
        suspend fun rows() = identities.map { identity ->
            val job = requireNotNull(a.reportedMagnet(identity))
            UnifiedTransferObservation(UnifiedTransferKey.verified(EnvironmentId(id), identity), job.name, job.name,
                null, null, job.runState.started, null, null, null, metadataPending = false,
                qbittorrentRegistration = job.reportedBep52)
        }
        for (start in listOf(true, false)) {
            val observed = rows()
            val snapshot = EnvironmentTransferSnapshot(EnvironmentId(id), EnvironmentAvailability.LIVE, true,
                System.currentTimeMillis(), observed)
            val adapter = typedLifecycleAdapter(id, observed, receipts, { ClientOperations(a) }) { true }
            val report = UnifiedBatchLifecycle.run(observed.map { UnifiedBatchLifecycle.Target(it.key, it.started) },
                start, listOf(snapshot), mapOf(EnvironmentId(id) to adapter))
            assertTrue("start=$start: ${report.items}", report.fullyVerified)
            rows().forEach { assertEquals(start, it.started) }
        }
        withContext(RemoteWriteOwnerFence { true }) {
            identities.forEach { assertTrue(a.removeFullJob(requireNotNull(a.fullJob(it))) {} is ClientOperationOutcome.Verified) }
        }
    }

    /** The real automatic intake runner against a real daemon; only the feed itself is made up. */
    @Test fun aFeedAddsV2AndHybridItemsOnceUnderTheirCompleteIdentity() = runBlocking {
        val url = env("QB5_URL")
        assumeTrue("A real qBittorrent 5.x daemon is not configured", url.isNotEmpty())
        val a = QBittorrentClient(RemoteCredentials(url, env("QB5_USER"), env("QB5_PASS")))
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("chunks_feed_auto_intake_v1", 0).edit().clear().commit()
        val store = io.github.gamesbyian.chunks.discovery.FeedAutoIntake.Store(context)
        val saved = object : io.github.gamesbyian.chunks.discovery.DiscoveryGate.Store {
            var value = io.github.gamesbyian.chunks.discovery.DiscoveryGate.Settings(enabled = true, automaticIntake = true)
            override fun read() = value
            override fun write(settings: io.github.gamesbyian.chunks.discovery.DiscoveryGate.Settings): Boolean { value = settings; return true }
        }
        val gate = io.github.gamesbyian.chunks.discovery.DiscoveryGate(saved)
        gate.setAutoStart(true)
        val feed = io.github.gamesbyian.chunks.discovery.FeedSubscription("feed-1", "Releases", "https://feeds.example/rss", 1000L)
        fun id(bytes: ByteArray) = TorrentMetainfoReader.inspectV2(bytes).identity
        val file = definition(v2Only = false)
        val fileId = id(file)
        val pure = id(definition(v2Only = true))
        val both = id(definition(v2Only = false))
        fun entry(key: String, magnet: String?, v1: String?, link: String? = null) =
            io.github.gamesbyian.chunks.discovery.FeedEntry(key, "ubuntu $key", magnet, link, v1, null, null, null)
        var entries = emptyList<io.github.gamesbyian.chunks.discovery.FeedEntry>()
        var now = 10_000_000L
        suspend fun check(): Int {
            now += io.github.gamesbyian.chunks.discovery.FeedAutoIntake.INTERVAL_MS + 1
            return withContext(RemoteWriteOwnerFence { true }) {
                io.github.gamesbyian.chunks.discovery.FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf("ubuntu") },
                    { _, _, _ -> io.github.gamesbyian.chunks.discovery.FeedFetch.Fetched(
                        io.github.gamesbyian.chunks.discovery.FeedParse.Parsed("Feed", entries, false), now) }, clock = { now },
                    fetchLink = { _, _ -> io.github.gamesbyian.chunks.TorrentLinkResult.Fetched(file,
                        TorrentMetainfoReader.reviewLocalFile(file), "x") })
                    .tick("client-1", { true }) { ClientOperations(a) }
            }
        }
        try {
            assertTrue(store.setRule(io.github.gamesbyian.chunks.discovery.FeedAutoIntake.Rule(feed.id,
                io.github.gamesbyian.chunks.discovery.FeedAutoIntake.binding(feed),
                io.github.gamesbyian.chunks.discovery.DiscoveryWatchPolicy.filterIdentity("ubuntu"), "client-1", start = true,
                links = true, label = "chunks-feed"), feed.id))
            assertEquals(0, check())
            entries = listOf(entry("file", null, fileId.v1, "https://feeds.example/x.torrent"),
                entry("pure", "magnet:?xt=urn:btmh:1220${pure.v2}", null),
                entry("both", "magnet:?xt=urn:btih:${both.v1}&xt=urn:btmh:1220${both.v2}", both.v1))
            assertEquals(3, check())
            val states = store.journal().associate { it.hash to (it.state.wire to it.labelled) }
            assertEquals(setOf(fileId, pure, both).associate { it.storedIdentity() to ("added" to true) }, states)
            assertEquals(ClientRunState.DOWNLOADING, requireNotNull(a.fullJob(fileId)).runState)
            // The rule's approved Start also covers a magnet: qBittorrent looks up its metadata and goes on by itself.
            assertEquals(ClientRunState.METADATA, requireNotNull(a.reportedMagnet(pure)).runState)
            assertEquals(ClientRunState.METADATA, requireNotNull(a.reportedMagnet(both)).runState)
            assertEquals(0, check())
            println("CHUNKS_FULL_FEED: file=started magnets=started labels=true once=true")
        } finally {
            withContext(RemoteWriteOwnerFence { true }) {
                for (id in listOf(fileId, pure, both)) a.fullJob(id)?.let { a.removeFullJob(it) {} }
            }
        }
    }

    /** qBittorrent's queue is on by default. A free place needs no review; a full queue never displaces a job by itself. */
    @Test fun aFullQueueIsReviewedBeforeAV2OrHybridJobStarts() = runBlocking {
        val url = env("QB5_URL")
        assumeTrue("A real qBittorrent 5.x daemon is not configured", url.isNotEmpty())
        val a = QBittorrentClient(RemoteCredentials(url, env("QB5_USER"), env("QB5_PASS")))
        var cookie = ""
        fun call(path: String, vararg fields: Pair<String, String>): String =
            (java.net.URL("${url.trimEnd('/')}/api/v2/$path").openConnection() as java.net.HttpURLConnection).run {
                setRequestProperty("Referer", url)
                if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
                if (fields.isNotEmpty()) {
                    requestMethod = "POST"; doOutput = true
                    outputStream.use { out -> out.write(fields.joinToString("&") {
                        "${it.first}=${java.net.URLEncoder.encode(it.second, "UTF-8")}" }.toByteArray()) }
                }
                getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
                inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            }
        call("auth/login", "username" to env("QB5_USER"), "password" to env("QB5_PASS"))
        val keys = listOf("queueing_enabled", "max_active_downloads", "max_active_uploads", "max_active_torrents", "dont_count_slow_torrents")
        val prior = org.json.JSONObject(call("app/preferences")).let { all ->
            org.json.JSONObject().apply { keys.forEach { put(it, all.get(it)) } } }
        val identities = ArrayList<TorrentIdentity>()
        suspend fun job(id: TorrentIdentity) = requireNotNull(a.reportedMagnet(id))
        suspend fun registration(id: TorrentIdentity) = requireNotNull(job(id).reportedBep52)
        suspend fun observe(id: TorrentIdentity, state: ClientRunState) {
            repeat(80) { if (job(id).runState == state) return; Thread.sleep(250) }
            assertEquals(state, job(id).runState)
        }
        suspend fun <T> writing(block: suspend () -> T): T =
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) { block() }
        try {
            call("app/setPreferences", "json" to org.json.JSONObject().put("queueing_enabled", true).put("max_active_downloads", 2)
                .put("max_active_uploads", 2).put("max_active_torrents", 2).put("dont_count_slow_torrents", false).toString())
            for (v2Only in listOf(true, false, true)) {
                val bytes = definition(v2Only)
                val id = TorrentMetainfoReader.inspectV2(bytes).identity
                identities += id
                assertTrue(writing { a.addFullStopped(id, bytes) {} } is ClientOperationOutcome.Verified)
            }
            val (first, second, target) = identities
            for (firstLast in listOf(false, true)) for (on in listOf(false, true)) {
                val review = writing { requireNotNull(a.reviewReportedSequence(registration(target), firstLast)) }
                assertEquals(on, review.on)
                val toggled = writing { review.toggle() }
                assertTrue("$toggled", toggled is ClientOperationOutcome.Verified)
            }
            for (id in listOf(first, second)) {
                val started = writing { a.setReportedStarted(registration(id), start = true) }
                assertTrue("a free place needs no review: $started", started is ClientOperationOutcome.Verified)
            }
            val refused = writing { a.setReportedStarted(registration(target), start = true) }
            assertEquals(QBittorrentClient.QUEUE_FULL, (refused as ClientOperationOutcome.Refused).reason)
            assertTrue(a.readyToStart(registration(target)))
            val locator = registration(target).locator
            val wait = requireNotNull(a.reviewAdmission(locator))
            val queued = writing { a.applyAdmissionStep(wait, io.github.gamesbyian.chunks.rpc.RemoteAdmission.Mode.WAIT, emptySet(), emptySet()) }
            assertTrue("$queued", queued is ClientOperationOutcome.Verified)
            observe(target, ClientRunState.QUEUED)
            val held = writing { a.setReportedStarted(registration(target), start = false) }
            assertTrue("a waiting job can be stopped: $held", held is ClientOperationOutcome.Verified)
            val plan = requireNotNull(a.reviewAdmission(locator))
            val victim = setOf(registration(second).locator)
            val room = io.github.gamesbyian.chunks.rpc.RemoteAdmission.Mode.MAKE_ROOM
            val stopped = writing { a.applyAdmissionStep(plan, room, victim, emptySet()) }
            assertTrue("$stopped", stopped is ClientOperationOutcome.Verified)
            val admitted = writing { a.applyAdmissionStep(plan, room, victim, victim) }
            assertTrue("$admitted", admitted is ClientOperationOutcome.Verified)
            observe(first, ClientRunState.DOWNLOADING)
            observe(second, ClientRunState.STOPPED)
            observe(target, ClientRunState.DOWNLOADING)
            // The stall watch uses the same Stop, bound to the complete registration.
            val watch = ClientOperations(io.github.gamesbyian.chunks.QBittorrentReportedClient(a, registration(target)))
            val rule = withContext(RemoteWriteOwnerFence { true }) { watch.setStarted(locator, false) }
            assertTrue("$rule", rule is ClientOperationOutcome.Verified)
            println("CHUNKS_FULL_QUEUE_V2: piece_order=true free_place=started full=refused waited=true made_room=true stall_stop=true")
        } finally {
            withContext(RemoteWriteOwnerFence { true }) {
                identities.forEach { id -> runCatching { a.removeFullJob(requireNotNull(a.fullJob(id))) {} } }
            }
            call("app/setPreferences", "json" to prior.toString())
        }
    }

    @Test fun smartSeedingStopsOnlyFullIdentityJobsAddedAfterItFirstSawTheAccount() = runBlocking {
        val first = env("QB5_URL")
        val container = env("QB5_CONTAINER")
        val shared = env("QB5_PAYLOAD_DIR")
        assumeTrue("A disposable qBittorrent 5.x with reachable files is not configured",
            first.isNotEmpty() && (container.isNotEmpty() || shared.isNotEmpty()))
        val a = QBittorrentClient(RemoteCredentials(first, env("QB5_USER"), env("QB5_PASS")))
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProtocolOperationReceipts.install(context)
        val profile = RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, first, env("QB5_USER")).value
        val environment = RemoteSeeding.protocolEnvironment(profile)
        assertTrue(RemoteSeeding.EnforcementSwitch(context).set(environment, true))
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(emptyList(),
            mapOf(environment to SeedingPolicy(maxSeedSeconds = 1, uploadLimit = RateLimit(64 * 1024L, RateLimit.Unit.KIB))))))
        suspend fun seed(v2Only: Boolean): TorrentIdentity {
            val payload = temp.newFolder()
            val bytes = definition(v2Only, payload)
            val name = requireNotNull(payload.list()).single()
            if (shared.isNotEmpty()) java.io.File(payload, name).copyRecursively(java.io.File(shared, name))
            else check(ProcessBuilder("docker", "cp", java.io.File(payload, name).path, "$container:/tmp/dl/$name")
                .inheritIO().start().waitFor() == 0)
            val id = TorrentMetainfoReader.inspectV2(bytes).identity
            withContext(RemoteWriteOwnerFence { true }) {
                assertTrue(a.addFullStopped(id, bytes) {} is ClientOperationOutcome.Verified)
                repeat(40) { a.reportedMagnet(id)?.let { if (it.completedBytes != it.totalBytes) Thread.sleep(250) } }
                val started = withContext(ClientOperationWriteBoundary {}) {
                    a.setReportedStarted(requireNotNull(a.reportedMagnet(id)?.reportedBep52), true)
                }
                assertTrue("$started", started is ClientOperationOutcome.Verified)
            }
            return id
        }
        suspend fun tick() = RemoteSeeding.tickProtocol(context, profile, ClientOperations(a))
        val earlier = seed(false)
        repeat(3) { tick() }
        val later = listOf(seed(true), seed(false))
        Thread.sleep(2500)
        repeat(4) { tick() }
        later.forEach { assertEquals("new job $it", ClientRunState.STOPPED, a.reportedMagnet(it)?.runState) }
        later.forEach { assertEquals("limit $it", 64 * 1024L,
            a.reportedUploadCap(requireNotNull(a.reportedMagnet(it)?.reportedBep52))) }
        assertEquals(0L, a.reportedUploadCap(requireNotNull(a.reportedMagnet(earlier)?.reportedBep52)))
        assertEquals("present before Smart Seeding saw it", ClientRunState.SEEDING, a.reportedMagnet(earlier)?.runState)
        withContext(RemoteWriteOwnerFence { true }) {
            (later + earlier).forEach { assertTrue(a.removeFullJob(requireNotNull(a.fullJob(it))) {} is ClientOperationOutcome.Verified) }
        }
    }

    /** One line per daemon version, so hosted CI can require that this suite really ran. */
    @Test fun theDaemonsUnderTestAreReviewedVersions() = runBlocking {
        val urls = listOf(env("QB5_URL"), env("QB5B_URL"))
        assumeTrue("Two real qBittorrent 5.x daemons are not configured", urls.all { it.isNotEmpty() })
        for (url in urls) {
            val version = QBittorrentClient(RemoteCredentials(url, env("QB5_USER"), env("QB5_PASS"))).session().version
            assertTrue(version, version in QBittorrentClient.fullIdentityVersions)
            println("CHUNKS_FULL_IDENTITY: QBITTORRENT version=$version")
        }
    }

    private suspend fun move(label: String, source: FullIdentityJobPort, target: FullIdentityJobPort,
                             id: io.github.gamesbyian.chunks.model.TorrentIdentity) {
        val transfer = FullIdentityJobTransfer(source, target)
        val copied = transfer.copy(id, {})
        assertTrue("$label copy: $copied", copied is FullIdentityJobTransfer.CopyResult.Copied)
        assertNotNull("$label registered", target.fullJob(id))
        assertNotNull("$label source kept", source.fullJob(id))
        var journaled = 0
        val retired = transfer.retireSource((copied as FullIdentityJobTransfer.CopyResult.Copied).source,
            { journaled++; true })
        assertTrue("$label retire: $retired", retired is ClientOperationOutcome.Verified)
        assertEquals(1, journaled)
        assertNull("$label source removed", source.fullJob(id))
        assertNotNull(target.fullJob(id))
    }
}
