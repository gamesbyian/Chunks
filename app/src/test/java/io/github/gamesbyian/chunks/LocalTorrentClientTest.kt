package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.rpc.LateRoute
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LoopbackTracker
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * The device's REAL libtorrent engine (desktop libtorrent4j) driven through
 * the one shared [ClientOperations] workflow and job-only [ClientJobTransfer],
 * exactly as the remote engines are. No fakes below the port.
 */
class LocalTorrentClientTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(
        stateDirectory = state,
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true
    )).also { it.start(); engines += it }

    private class Device(val engine: LocalTorrentEngine, val place: File, val fence: LocalScreenObservationRevision,
                         val client: LocalTorrentClient, val ops: ClientOperations) {
        /** What the Combined/device screen pump does after each change: a complete fresh list. */
        fun observe() { fence.acceptObservation(fence.snapshot(), engine.list()) }
    }

    private fun device(engine: LocalTorrentEngine = engine(), name: String = "place",
        currentEngine: () -> LocalTorrentEngine = { engine },
        speedConfirmedForStart: (LocalTorrentEngine) -> Boolean = { true }): Device {
        val place = temp.newFolder(name).canonicalFile
        val fence = LocalScreenObservationRevision()
        val places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.path
            override fun resolve(directory: String?) =
                if (directory == null) place else LocalClientPlaces.within(listOf(place), directory)
        }
        val client = LocalTorrentClient(currentEngine, places = places, fence = LocalWriteFence.of(fence),
            deleteReadbackTimeoutMs = 20_000, speedConfirmedForStart = speedConfirmedForStart)
        return Device(engine, place, fence, client, ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 250))
    }

    private class Payload(val root: File, val torrent: ByteArray, val files: Map<String, ByteArray>) {
        val hash: String get() = ClientAddSource.TorrentFile(torrent).infoHash
    }

    private fun payload(name: String, tracker: String? = null, seed: Int = 7): Payload {
        val parent = temp.newFolder("src-$name")
        val root = File(parent, name).apply { mkdirs() }
        val random = Random(seed)
        val files = linkedMapOf(
            "a.bin" to ByteArray(300_000).also { random.nextBytes(it) },
            "b/c.bin" to ByteArray(90_123).also { random.nextBytes(it) },
            "d.txt" to "chunks local port fixture".toByteArray()
        )
        for ((path, bytes) in files) File(root, path).apply { parentFile.mkdirs() }.writeBytes(bytes)
        val builder = TorrentBuilder().path(root).pieceSize(32 * 1024).flags(TorrentBuilder.V1_ONLY)
        if (tracker != null) builder.addTracker(tracker)
        return Payload(root, builder.generate().entry().bencode(), files)
    }

    private suspend fun waitFor(timeoutMs: Long = 60_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for engine state" }
            kotlinx.coroutines.delay(100)
        }
    }

    @Test fun sessionReportsLocalCapabilitiesAndVerifiedDefault() = runBlocking {
        val d = device()
        val info = d.ops.session()
        assertEquals(TorrentClientKind.LOCAL, info.kind)
        assertEquals(d.place.path, info.defaultDownloadDirectory)
        assertEquals(LocalTorrentClient.CAPABILITIES, info.capabilities)
        assertTrue(d.client.torrents().isEmpty())
    }

    @Test fun replacingAnIdenticalStoppedJobAtTheWriteFenceRefusesLifecycleCommands() = runBlocking {
        val live = engine()
        val place = temp.newFolder("identical").canonicalFile
        val p = payload("same")
        fun add() = (live.addStoppedChecked(p.torrent, place) as LocalAddResult.AddedStopped).status
        add()
        val places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.path
            override fun resolve(directory: String?) = place
        }
        var replacements = 0
        val fence = object : LocalWriteFence {
            override fun begin(): Boolean {
                val before = requireNotNull(live.status(p.hash))
                check(live.removeKeepingData(p.hash))
                check(add().nativeReviewToken != before.nativeReviewToken)
                replacements++
                return true
            }
            override fun settle() = Unit
        }
        val ops = ClientOperations(LocalTorrentClient({ live }, places = places, fence = fence))
        assertTrue(ops.setStarted(p.hash, true) is ClientOperationOutcome.Refused)
        assertTrue(ops.setStarted(p.hash, false) is ClientOperationOutcome.Refused)
        assertTrue(ops.recheck(p.hash) is ClientOperationOutcome.Refused)
        assertTrue(ops.setFilePriorities(p.hash, mapOf(0 to ClientFilePriority.SKIP)) is ClientOperationOutcome.Refused)
        assertTrue(ops.remove(p.hash, false) is ClientOperationOutcome.Refused)
        assertTrue(ops.removeReviewedPayload(p.hash, place.path) is ClientOperationOutcome.Refused)
        assertEquals(6, replacements)
        assertEquals(true, live.status(p.hash)?.stopped)
        assertTrue(place.listFiles().orEmpty().isEmpty())
    }

    @Test fun ownershipLostAfterAcquiringTheLocalFenceDoesNotRecheckAStoppedJob() = runBlocking {
        val live = engine()
        val downloaded = temp.newFolder("revoked-owner-place").canonicalFile
        val source = payload("revoked-owner")
        assertTrue(live.addStoppedChecked(source.torrent, downloaded) is LocalAddResult.AddedStopped)
        var allowed = true
        var settled = false
        val places = object : LocalClientPlaces {
            override fun defaultDirectory() = downloaded.path
            override fun resolve(directory: String?) = downloaded
        }
        val fence = object : LocalWriteFence {
            override fun begin(): Boolean {
                allowed = false
                return true
            }
            override fun settle() { settled = true }
        }
        val client = LocalTorrentClient({ live }, places = places, fence = fence,
            onPayloadStarted = { error("Revoked owner must never start payload") })
        val result = runCatching {
            withContext(RemoteWriteOwnerFence { allowed }) { ClientOperations(client).recheck(source.hash) }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(settled)
        assertEquals(true, live.exactStatus(source.hash)?.stopped)
        source.files.forEach { (path, bytes) -> assertArrayEquals(bytes, source.root.resolve(path).readBytes()) }
    }

    @Test fun addRechecksAuthorityAfterAConfirmedStartLimitRead() = runBlocking {
        var allowed = true
        val d = device(speedConfirmedForStart = { allowed = false; true })
        val source = payload("revoked-before-add")
        val request = ClientAddRequest(ClientAddSource.TorrentFile(source.torrent), d.place.path, startNow = true)
        val result = runCatching {
            withContext(RemoteWriteOwnerFence { allowed }) { d.ops.add(request) }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertNull(d.engine.exactStatus(source.hash))
        assertTrue(d.place.listFiles().orEmpty().isEmpty())
    }

    @Test fun retiredLocalEngineCannotProveAbsence() = runBlocking {
        val d = device()
        val hash = "ab".repeat(20)
        assertNull(d.client.torrent(hash))
        d.engine.close()
        assertTrue(runCatching { d.client.torrent(hash) }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun unconfirmedSpeedCalendarBlocksStartAndStartingAddWhileAllowingStop() = runBlocking {
        var confirmed = false
        var checks = 0
        val d = device(speedConfirmedForStart = { checks++; confirmed })
        val p = payload("calendar-gate")
        suspend fun add(start: Boolean) = d.client.add(ClientAddRequest(
            ClientAddSource.TorrentFile(p.torrent), d.place.path, startNow = start))
        assertTrue(runCatching { add(true) }.exceptionOrNull() is io.github.gamesbyian.chunks.rpc.ClientRefusedException)
        assertTrue(d.engine.list().isEmpty())
        d.observe()
        add(false)
        d.observe()
        assertTrue(runCatching { d.client.setStarted(p.hash, true) }.exceptionOrNull() is io.github.gamesbyian.chunks.rpc.ClientRefusedException)
        assertEquals(true, d.engine.status(p.hash)?.stopped)
        assertEquals(2, checks)
        d.observe()
        confirmed = true
        d.client.setStarted(p.hash, true)
        d.observe()
        confirmed = false
        d.client.setStarted(p.hash, false)
        assertEquals(true, d.engine.status(p.hash)?.stopped)
        assertEquals(3, checks)
    }

    @Test fun sharedPrioritiesCommitOneReviewedVectorAndRejectHybridLocators() = runBlocking {
        val state = temp.newFolder("state")
        val d = device(engine(state))
        val p = payload("mixed")
        assertTrue(d.engine.addStoppedChecked(p.torrent, d.place) is LocalAddResult.AddedStopped)
        d.observe()
        val before = requireNotNull(d.engine.files(p.hash))
        val wanted = before.map { it.index }.zip(listOf(ClientFilePriority.HIGH,
            ClientFilePriority.SKIP, ClientFilePriority.LOW)).toMap()
        val result = d.ops.setFilePriorities(p.hash, wanted)
        assertTrue("$result", result is ClientOperationOutcome.Verified)
        assertEquals(io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome.STALE_REVIEW,
            d.engine.applyClientPriorities(p.hash, before, mapOf(before.first().index to 0)))
        d.engine.close()
        val reopened = engine(state)
        val restored = requireNotNull(reopened.files(p.hash))
        assertEquals(wanted, restored.associate { it.index to LocalTorrentClient.priorityOf(it) })
    }

    @Test fun stoppedAddLifecyclePrioritiesRecheckExportAndRemoveKeepingFiles() = runBlocking {
        val d = device()
        val p = payload("lifecycle")
        val added = d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), d.place.path, startNow = false))
        assertTrue("$added", added is ClientOperationOutcome.Verified)
        val observed = (added as ClientOperationOutcome.Verified).observed!!
        assertEquals(ClientRunState.STOPPED, observed.runState)
        assertEquals(d.place.path, observed.downloadDirectory)
        d.observe()

        // Exact duplicate: a no-write refusal before any native call.
        val again = d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = false))
        assertTrue(again is ClientOperationOutcome.Refused)

        val files = d.ops.files(p.hash)
        assertEquals(3, files.size)
        assertTrue(files.all { it.priority == ClientFilePriority.NORMAL })
        val byPath = files.associateBy { it.path.substringAfter('/') }
        val wanted = mapOf(
            byPath.getValue("a.bin").index to ClientFilePriority.HIGH,
            byPath.getValue("b/c.bin").index to ClientFilePriority.LOW,
            byPath.getValue("d.txt").index to ClientFilePriority.SKIP)
        assertTrue(d.ops.setFilePriorities(p.hash, wanted) is ClientOperationOutcome.Verified)
        d.observe()
        assertEquals(wanted, d.ops.files(p.hash).associate { it.index to it.priority })
        // Un-skip back to Normal through the same shared workflow.
        assertTrue(d.ops.setFilePriorities(p.hash, mapOf(byPath.getValue("d.txt").index to ClientFilePriority.NORMAL))
            is ClientOperationOutcome.Verified)
        d.observe()

        val start = d.ops.setStarted(p.hash, true)
        assertTrue("$start", start is ClientOperationOutcome.Verified)
        d.observe()
        // Recheck is a stopped-only capability on Local: refused while running, nothing changed.
        val busy = d.ops.recheck(p.hash)
        assertTrue("$busy", busy is ClientOperationOutcome.Refused)
        d.observe() // even a refused native command waits for a fresh list on every surface
        val stop = d.ops.setStarted(p.hash, false)
        assertTrue("$stop", stop is ClientOperationOutcome.Verified)
        d.observe()
        val rechecked = d.ops.recheck(p.hash)
        // On a miss, name the engine's own state (state, stopped, progress): a recheck that
        // times out after 60 s with the job still running would be a real engine defect.
        assertTrue("$rechecked engine=${d.engine.status(p.hash)}", rechecked is ClientOperationOutcome.Verified)
        d.observe()

        val exported = d.client.transferSource(p.hash)
        assertTrue(exported is ClientAddSource.TorrentFile)
        assertEquals(p.hash, exported!!.infoHash)

        // Place a byte we can check survives a keep-data Remove.
        val kept = File(d.place, "lifecycle/a.bin").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        waitFor { d.engine.status(p.hash)?.state != io.github.gamesbyian.chunks.engine.LocalTransferState.CHECKING }
        val removed = d.ops.remove(p.hash, deleteData = false)
        assertTrue("$removed", removed is ClientOperationOutcome.Verified)
        assertNull(d.client.torrent(p.hash))
        assertTrue("Session Remove keeps payload files", kept.isFile)
    }

    @Test fun refusesUnverifiedFoldersAndHeldFenceWithoutAnyNativeWrite() = runBlocking {
        val d = device()
        val p = payload("refusals")
        val outside = temp.newFolder("outside").canonicalPath
        val wrong = d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), outside, startNow = false))
        assertTrue("$wrong", wrong is ClientOperationOutcome.Refused)
        assertTrue(d.engine.list().isEmpty())

        // Another surface holds the one process-wide Local mutation fence.
        assertTrue(d.fence.beginMutation())
        val locked = d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = false))
        assertTrue("$locked", locked is ClientOperationOutcome.Refused)
        assertTrue("A held fence admits no native Add", d.engine.list().isEmpty())
        d.fence.settledMutation()
        d.observe()
        assertTrue(d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = false))
            is ClientOperationOutcome.Verified)
    }

    @Test fun startOnAddDownloadsRealPiecesFromALocalPeerThenRemoveWithDataIsVerifiedOnDisk() = runBlocking {
        LoopbackTracker().use { tracker ->
            val p = payload("swarm", tracker = tracker.announceUrl, seed = 3)
            val seeder = device(name = "seed-place")
            // The seeder adds stopped at the folder that already holds every byte, then starts.
            File(seeder.place, "swarm").also { p.root.copyRecursively(it) }
            assertTrue(seeder.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = true))
                .let { it is ClientOperationOutcome.Verified || it is ClientOperationOutcome.Pending })
            waitFor { seeder.client.torrent(p.hash)?.runState == ClientRunState.SEEDING }
            try { waitFor(20_000) { tracker.announces.get() >= 1 } } catch (_: IllegalStateException) {
                println("CHUNKS_DIAGNOSTIC: no announce in 20 s; trackers=${seeder.engine.trackerEntries(p.hash)} state=${seeder.engine.status(p.hash)?.state}")
                println("CHUNKS_DIAGNOSTIC: tracker connections=${tracker.connections()}")
                println("CHUNKS_DIAGNOSTIC: tracker received=${tracker.received()}")
                // Which end hangs: does the tracker answer this JVM, and what is its thread doing?
                val answers = runCatching {
                    (java.net.URL(tracker.announceUrl).openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection).run {
                        connectTimeout = 3_000; readTimeout = 3_000
                        responseCode
                    }
                }.fold({ "$it" }, { it.javaClass.simpleName })
                println("CHUNKS_DIAGNOSTIC: tracker answers=$answers announces=${tracker.announces.get()} listening=${seeder.engine.listenPort()}")
                Thread.getAllStackTraces().filterKeys { "HTTP-Dispatcher" in it.name || "loopback-tracker" in it.name || "HttpServer" in it.name }.forEach { (thread, stack) ->
                    println("CHUNKS_DIAGNOSTIC: ${thread.name} ${thread.state} ${stack.take(14).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }}")
                }
                // Whether it was only late, and by how much.
                val late = runCatching { waitFor(25_000) { tracker.announces.get() >= 1 } }.isSuccess
                println("CHUNKS_DIAGNOSTIC: announced later=$late trackers=${seeder.engine.trackerEntries(p.hash)}")
                fail("The seeder never announced")
            }

            val leecher = device(name = "leech-place")
            val added = leecher.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = true))
            assertTrue("Start-on-Add verified only when the payload is actually started: $added",
                added is ClientOperationOutcome.Verified)
            waitFor(90_000) { leecher.client.torrent(p.hash)?.runState == ClientRunState.SEEDING }
            assertTrue(leecher.engine.flushCompletedForLibraryRead(p.hash))
            for ((path, bytes) in p.files) assertArrayEquals(bytes, File(leecher.place, "swarm/$path").readBytes())
            leecher.observe()

            val removed = leecher.ops.remove(p.hash, deleteData = true)
            assertTrue("$removed", removed is ClientOperationOutcome.Verified)
            for (path in p.files.keys) assertFalse("$path deleted", File(leecher.place, "swarm/$path").exists())
            // The seeder's own copy is a different client's data: untouched.
            for ((path, bytes) in p.files) assertArrayEquals(bytes, File(seeder.place, "swarm/$path").readBytes())
        }
    }

    @Test fun lateRouteUsesOnlyApprovedStoppedDefinitionAndNeverReplays() = lateCopy(false)
    @Test fun lateFolderRouteRequiresItsOwnGrantAndEveryWantedMember() = lateCopy(true)

    @Test fun lateFolderRouteChecksSubfoldersWithoutExtendingFeedAuthority() = lateCopy(true, nested = true)

    private fun lateCopy(folder: Boolean, nested: Boolean = false) = runBlocking {
        val source = device(name = "late-source")
        val target = device(name = "late-target")
        val seeder = device(name = "late-seed")
        val payload = ByteArray(1024) { it.toByte() }
        val piece = java.security.MessageDigest.getInstance("SHA-1").digest(payload)
        val bytes = if (folder) {
            val root = File(seeder.place, "songs").apply { mkdir() }
            File(root, "song.mp3").writeBytes(payload.copyOfRange(0, 512))
            val parent = if (nested) File(root, "Disc").apply { mkdir() } else root
            File(parent, "next.mp3").writeBytes(payload.copyOfRange(512, 1024))
            fun definition(second: String) = ("d4:infod5:filesld6:lengthi512e4:pathl8:song.mp3ee" +
                "d6:lengthi512e4:pathl8:${second}eee4:name5:songs12:piece lengthi16384e6:pieces20:").toByteArray() +
                piece + "ee".toByteArray()
            for (unsafe in listOf("SONG.mp3", "CONx.mp.", "nul .mp3")) {
                assertTrue(runCatching {
                    io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.routingFolder(definition(unsafe))
                }.isFailure)
            }
            if (!nested) definition("next.mp3") else {
                fun nestedBytes(prefix: String) = ("d4:infod5:filesld6:lengthi512e4:pathl8:song.mp3ee" +
                    "d6:lengthi512e4:pathl${prefix}8:next.mp3eee4:name5:songs12:piece lengthi16384e6:pieces20:").toByteArray() +
                    piece + "ee".toByteArray()
                val parser = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
                for (prefix in listOf("8:SONG.mp3", "2:..", "3:a\\b", "0:", "1:a".repeat(8))) {
                    assertTrue(prefix, runCatching { parser.routedDefinition(nestedBytes(prefix)) }.isFailure)
                }
                assertEquals(2, parser.routedDefinition(nestedBytes("4:Disc3:Sub")).files.size)
                val valid = nestedBytes("4:Disc")
                assertTrue(runCatching { parser.routingFolder(valid) }.isFailure)
                valid
            }
        } else {
            File(seeder.place, "song.mp3").writeBytes(payload)
            "d4:infod6:lengthi1024e4:name8:song.mp312:piece lengthi16384e6:pieces20:".toByteArray() +
                piece + "ee".toByteArray()
        }
        val seed = seeder.engine.addStopped(bytes, seeder.place) as LocalAddResult.AddedStopped
        val hash = seed.status.infoHash
        seeder.engine.resume(hash)
        waitFor { seeder.client.torrent(hash)?.runState == ClientRunState.SEEDING }
        val magnet = "magnet:?xt=urn:btih:$hash&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce"
        val pending = source.engine.addMagnet(magnet, source.place,
            listOf(java.net.InetSocketAddress("127.0.0.1", seeder.engine.listenPort()))) as LocalAddResult.FetchingMetadata
        val owner = requireNotNull(LocalTorrentClient.torrentOf(pending.status).localRegistration)
        val rule = SmartRoutingPreview.Rule("test", 0, SmartRoutingPreview.Kind.MUSIC, 90, "other")
        val policy = SmartRoutingPolicyStore.Read.Ready(1, SmartRoutingPolicyStore.Policy(true, rules = listOf(rule)))
        fun grant(ok: Boolean = true, selected: SmartRoutingPreview.Rule = rule, token: String = owner.token) =
            LateRoute(hash, owner.copy(token = token), "other", target.place.path,
                policy.copy(policy = policy.policy.copy(rules = listOf(selected))), prepareLookup = { true }) { ok }
        val exact = rule.copy(conditions = listOf(RoutingCondition.Extension("mp3"),
            RoutingCondition.FileCount(if (folder) 2 else 1), RoutingCondition.EveryExtension(".MP3"),
            RoutingCondition.MinimumBytes(1024), RoutingCondition.MaximumBytes(1024), RoutingCondition.NameContains("song")))
        val earlier = rule.copy(id = "other-rule", priority = 1, kind = SmartRoutingPreview.Kind.TV)
        fun ordered(first: SmartRoutingPreview.Rule) = policy.copy(policy = policy.policy.copy(rules = listOf(exact, first)))
        fun choose(first: SmartRoutingPreview.Rule, persist: Boolean = true) = LateRoute(hash, owner, "other", target.place.path,
            ordered(first), exact.id, prepareLookup = { persist }) { true }
        val incomplete = ordered(earlier.copy(conditions = listOf(RoutingCondition.TrackerHost("example.org"))))
        assertTrue(LateRoute.eligible(incomplete, "other").isEmpty())
        val once = choose(earlier)
        waitFor { source.engine.status(hash)?.let { it.metadataKnown && it.stopped } == true }
        source.observe()
        target.observe()
        assertTrue(source.client.stoppedRouteOwner(hash, owner))
        assertEquals(0L, source.engine.status(hash)?.payloadDownloadedBytes)
        val move = ClientJobTransfer(source.ops, source.client, target.ops, target.client, "local", "other")
        var recorded = 0
        suspend fun copy(approval: LateRoute, start: Boolean = false) =
            move.copy(hash, target.place.path, start, late = approval, recordMatch = {
                assertEquals(SmartRoutingPreview.Kind.MUSIC, it.kind)
                assertEquals(1L, it.revision)
                assertTrue(it.confidence >= 90)
                recorded++
                true
            })
        for (result in listOf(copy(grant(false)), copy(grant(), true), copy(grant(token = "replaced")),
                copy(grant(selected = rule.copy(conditions = listOf(RoutingCondition.MinimumBytes(1025))))),
                copy(grant(selected = rule.copy(conditions = listOf(RoutingCondition.FileCount(3))))),
                copy(grant(selected = rule.copy(conditions = listOf(RoutingCondition.EveryExtension("flac"))))),
                copy(choose(earlier.copy(kind = rule.kind))),
                copy(choose(earlier.copy(kind = rule.kind, targetEnvironmentId = "unavailable"))),
                copy(grant(selected = rule.copy(kind = SmartRoutingPreview.Kind.TV))))) {
            assertTrue("$result", result is ClientJobTransfer.CopyResult.Refused)
        }
        assertTrue(move.copy(hash, target.place.path, false, late = grant(),
            recordMatch = { false }) is ClientJobTransfer.CopyResult.Refused)
        assertNull(target.client.torrent(hash))
        assertEquals(0, recorded)
        val blocked = move.copy(hash, target.place.path, false, late = choose(earlier, false), recordMatch = { true })
        assertTrue(blocked is ClientJobTransfer.CopyResult.NotCopied)
        assertNull(target.client.torrent(hash))
        val result = copy(once)
        assertEquals(1, recorded)
        assertTrue("$result", result is ClientJobTransfer.CopyResult.Copied)
        assertEquals(ClientRunState.STOPPED, target.client.torrent(hash)?.runState)
        val exported = target.client.transferSource(hash) as ClientAddSource.TorrentFile
        assertEquals(0, exported.preview.trackerCount)
        if (folder) {
            assertEquals(listOf("songs/song.mp3", if (nested) "songs/Disc/next.mp3" else "songs/next.mp3"), exported.preview.files.map { it.path })
            assertEquals(0L, target.engine.status(hash)?.payloadDownloadedBytes)
            val layout = exported.preview.files
            assertTrue(source.client.stoppedRouteOwner(hash, owner, layout))
            assertFalse(source.client.stoppedRouteOwner(hash, owner, layout.reversed()))
            source.engine.setFileWanted(hash, 1, false)
            waitFor { source.engine.readFilePriorities(hash, 32)?.last()?.wanted == false }
            assertFalse(source.client.stoppedRouteOwner(hash, owner, layout))
        }
        assertTrue(copy(once) is ClientJobTransfer.CopyResult.Refused)
        assertEquals(owner, source.client.torrent(hash)?.localRegistration)
    }

    @Test fun aStillFetchingMagnetJobMovesAsLibtorrentsOwnMagnetWithTheExactIdentity() = runBlocking {
        // Found by the installed journey: a magnet job copied to This device had
        // no metadata (no peers), so Copy back was refused "no metainfo".
        val source = device(name = "magnet-source")
        val target = device(name = "magnet-target")
        val hash = ByteArray(20).also(java.security.SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it) }
        val magnet = "magnet:?xt=urn:btih:$hash&dn=chunks-fetching&tr=" +
            java.net.URLEncoder.encode("http://127.0.0.1:1/announce", "UTF-8")
        val added = source.ops.add(ClientAddRequest(ClientAddSource.Magnet(magnet), null, startNow = false))
        assertTrue("$added", added !is ClientOperationOutcome.Refused && added !is ClientOperationOutcome.Uncertain)
        source.observe()

        val exported = source.client.transferSource(hash)
        assertTrue("$exported", exported is ClientAddSource.Magnet)
        assertEquals(hash, exported!!.infoHash)
        assertTrue("libtorrent's magnet keeps the job's tracker",
            (exported as ClientAddSource.Magnet).uri.contains("127.0.0.1"))

        val move = ClientJobTransfer(source.ops, source.client, target.ops, target.client, "local-a", "local-b")
        val copy = move.copy(hash, null, startOnTarget = false)
        assertTrue("$copy", copy is ClientJobTransfer.CopyResult.Copied)
        assertTrue("re-created from the magnet", !(copy as ClientJobTransfer.CopyResult.Copied).viaMetainfo)
        assertNotNull(target.client.torrent(hash))
        target.observe()
        val retired = move.retireSource(hash, copy)
        assertTrue("$retired", retired is ClientOperationOutcome.Verified)
        assertNull(source.client.torrent(hash))
    }

    @Test fun moveKeepsBothJobsWhenEitherLocalRegistrationWasReplacedAtTheSamePlace() = runBlocking {
        for (replaceSource in listOf(true, false)) {
            var liveSource = engine()
            var liveTarget = engine()
            val source = device(liveSource, "from-$replaceSource", currentEngine = { liveSource })
            val target = device(liveTarget, "to-$replaceSource", currentEngine = { liveTarget })
            val p = payload("receipt-$replaceSource")
            assertTrue(liveSource.addStopped(p.torrent, source.place) is LocalAddResult.AddedStopped)
            source.observe()
            target.observe()
            val move = ClientJobTransfer(source.ops, source.client, target.ops, target.client, "local-a", "local-b")
            val copy = move.copy(p.hash, null, startOnTarget = false)
            assertTrue("$copy", copy is ClientJobTransfer.CopyResult.Copied)
            target.observe()
            val changed = if (replaceSource) source else target
            changed.engine.close()
            val replacement = engine()
            assertTrue(replacement.addStopped(p.torrent, changed.place) is LocalAddResult.AddedStopped)
            if (replaceSource) liveSource = replacement else liveTarget = replacement
            changed.fence.acceptObservation(changed.fence.snapshot(), replacement.list())
            repeat(2) {
                val outcome = move.retireSource(p.hash, copy as ClientJobTransfer.CopyResult.Copied)
                assertTrue("$outcome", outcome is ClientOperationOutcome.Refused)
                assertNotNull(liveSource.status(p.hash))
                assertNotNull(liveTarget.status(p.hash))
            }
        }
    }

    @Test fun jobOnlyMoveBetweenTwoLocalEnginesUsesTheSharedReceiptAndKeepsSourceFiles() = runBlocking {
        val source = device(name = "move-source")
        val target = device(name = "move-target")
        val p = payload("moved")
        File(source.place, "moved").also { p.root.copyRecursively(it) }
        // Existing complete files: libtorrent verifies every piece, then stops by itself.
        val added = source.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = false))
        assertTrue("$added", added is ClientOperationOutcome.Verified)
        waitFor { source.client.torrent(p.hash)?.runState == ClientRunState.STOPPED }
        assertEquals("verified existing pieces", source.client.torrent(p.hash)?.totalBytes,
            source.client.torrent(p.hash)?.completedBytes)
        source.observe()

        val move = ClientJobTransfer(source.ops, source.client, target.ops, target.client, "local-a", "local-b")
        val copy = move.copy(p.hash, null, startOnTarget = false)
        assertTrue("$copy", copy is ClientJobTransfer.CopyResult.Copied)
        assertTrue((copy as ClientJobTransfer.CopyResult.Copied).viaMetainfo)
        assertNotNull("Copy alone never retires the source", source.client.torrent(p.hash))
        assertEquals(target.place.path, target.client.torrent(p.hash)?.downloadDirectory)
        target.observe()

        val retired = move.retireSource(p.hash, copy)
        assertTrue("$retired", retired is ClientOperationOutcome.Verified)
        assertNull(source.client.torrent(p.hash))
        for ((path, bytes) in p.files) assertArrayEquals("job-only Move keeps $path",
            bytes, File(source.place, "moved/$path").readBytes())
        // The one-use receipt cannot be replayed.
        assertTrue(move.retireSource(p.hash, copy) is ClientOperationOutcome.Refused)
    }

    @Test fun sharedFileChoicesAtAddSkipReviewedFilesBeforeStartOnRealLibtorrent() = runBlocking {
        val d = device()
        val p = payload("choices")
        // The reviewed layout exactly as Universal Add presents it.
        val reviewed = requireNotNull(AddFileChoices.declared(
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(p.torrent)))
        val skip = reviewed.single { it.path.endsWith("c.bin") }
        val outcome = d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = true,
            skippedFiles = mapOf(skip.index to skip.path)))
        assertTrue("$outcome", outcome is ClientOperationOutcome.Verified)
        val files = d.client.files(p.hash).associateBy { it.index }
        assertEquals(ClientFilePriority.SKIP, files.getValue(skip.index).priority)
        assertTrue(files.values.filter { it.index != skip.index }.all { it.priority == ClientFilePriority.NORMAL })
        assertEquals(ClientRunState.DOWNLOADING, d.client.torrent(p.hash)?.runState)
    }
    @Test fun reviewedSkipLowAndHighAtAddAreAppliedStoppedOnRealLibtorrent() = runBlocking {
        val d = device()
        val p = payload("levels")
        val reviewed = requireNotNull(AddFileChoices.declared(
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(p.torrent)))
        val skip = reviewed.single { it.path.endsWith("c.bin") }
        val high = reviewed.single { it.path.endsWith("a.bin") }
        val low = reviewed.single { it.path.endsWith("d.txt") }
        val outcome = d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = false,
            skippedFiles = mapOf(skip.index to skip.path),
            filePriorities = mapOf(
                high.index to io.github.gamesbyian.chunks.rpc.ReviewedFilePriority(high.path, ClientFilePriority.HIGH),
                low.index to io.github.gamesbyian.chunks.rpc.ReviewedFilePriority(low.path, ClientFilePriority.LOW))))
        assertTrue("$outcome", outcome is ClientOperationOutcome.Verified)
        val files = d.client.files(p.hash).associateBy { it.index }
        assertEquals(ClientFilePriority.SKIP, files.getValue(skip.index).priority)
        assertEquals(ClientFilePriority.HIGH, files.getValue(high.index).priority)
        assertEquals(ClientFilePriority.LOW, files.getValue(low.index).priority)
        assertEquals("stopped Add stays stopped", ClientRunState.STOPPED, d.client.torrent(p.hash)?.runState)
    }

    @Test fun aLayoutThatDiffersFromTheReviewAppliesNoPriorityAndNeverStarts() = runBlocking {
        val d = device()
        val p = payload("mismatch")
        val reviewed = requireNotNull(AddFileChoices.declared(
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(p.torrent)))
        val high = reviewed.single { it.path.endsWith("a.bin") }
        // The reviewed path no longer names that index: never a guessed target.
        val outcome = d.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(p.torrent), null, startNow = true,
            filePriorities = mapOf(high.index to
                io.github.gamesbyian.chunks.rpc.ReviewedFilePriority("elsewhere/z.bin", ClientFilePriority.HIGH))))
        assertTrue("$outcome", outcome is ClientOperationOutcome.Refused)
        assertNull("Invalid review is refused before registration", d.client.torrent(p.hash))
    }
}
