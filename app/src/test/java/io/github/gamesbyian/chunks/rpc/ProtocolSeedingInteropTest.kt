package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.ProtocolOperationKind
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.NativeEngineFixtures
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.InteropAssignmentStore
import io.github.gamesbyian.chunks.seeding.ProtocolSeedingPort
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Comparator
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Remote Smart Seeding on REAL Transmission, qBittorrent and Deluge daemons:
 * each client's own seeding-time counter drives one verified, at-most-once
 * automatic Stop through the shared controller and ClientOperations readback.
 * A pre-placed, client-verified payload seeds at once; no peer is needed.
 * Jobs present before activation are never touched. Retire only the exact
 * fixture registration, then its exclusively owned backing after readback.
 *
 * Plain JUnit (never Robolectric): the desktop libtorrent JNI library binds to one
 * classloader; the opt-in gate and persistence are covered by RemoteSeedingTickTest.
 *
 * Skipped unless CHUNKS_INTEROP_<BACKEND>_URL/_PASS/_PAYLOAD_DIR are set
 * (tools/interop/start_local_clients.sh + local_env.sh).
 */
class ProtocolSeedingInteropTest {
    private var store = InteropAssignmentStore()
    private var default = SeedingPolicy()
    /** Exactly what RemoteSeeding.tickProtocol does once its per-profile switch is on. */
    private suspend fun tick(ops: ClientOperations, environment: String): RemoteSeeding.Tick {
        val port = ProtocolSeedingPort(ops, store.epoch() == null)
        SeedingController(port, store).tick(environment, emptyList(), default, System.currentTimeMillis())
        return if (port.stopAttempted) RemoteSeeding.Tick.STOP_ATTEMPTED else RemoteSeeding.Tick.NO_WRITE
    }

    private suspend fun assertRetiredOwnerCannotStop(
        client: TorrentClient, hash: String, environment: String,
        eligible: (ClientSeedingFacts) -> Boolean
    ) {
        waitFor("real daemon counters make the transfer eligible", 90_000) {
            client.seedingFacts(hash)?.let(eligible) == true
        }
        val receipts = ProtocolOperationReceiptOwner()
        val key = ProtocolOperationReceiptOwner.Key(environment, hash)
        val manual = requireNotNull(receipts.begin(key, "interop-generation", ProtocolOperationKind.FILE_PRIORITIES))
        val blockedPort = ProtocolSeedingPort(ClientOperations(client), activationBaseline = false,
            reservePolicy = { job -> receipts.reservePolicy(environment, job, ProtocolOperationKind.SMART_SEEDING) })
        SeedingController(blockedPort, store).tick(environment, emptyList(), default, System.currentTimeMillis())
        assertTrue("manual lease prevented automatic dispatch", !blockedPort.stopAttempted)
        assertEquals(null, store.get(hash)?.stopAttemptedReason)
        assertEquals(true, client.torrent(hash)?.runState?.started)
        receipts.cancel(manual)
        stage("manual_command=real_eligible_job_no_stop_or_journal")

        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        var stops = 0
        val observed = object : TorrentClient by client {
            override suspend fun seedingFacts(hashRead: String): ClientSeedingFacts? =
                client.seedingFacts(hashRead).also { facts ->
                    if (hashRead == hash && facts != null && eligible(facts) && store.get(hash) != null)
                        current.set(false)
                }

            override suspend fun setStarted(hash: String, started: Boolean) {
                if (!started) stops++
                client.setStarted(hash, started)
            }
        }
        val port = ProtocolSeedingPort(ClientOperations(observed), activationBaseline = false,
            ownerCurrent = current::get)
        SeedingController(port, store).tick(environment, emptyList(), default, System.currentTimeMillis())
        assertTrue("test retired the owner after an actual daemon observation", !current.get())
        assertEquals("retired policy owner sends no Stop", 0, stops)
        assertEquals(null, store.get(hash)?.stopAttemptedReason)
        assertEquals(true, client.torrent(hash)?.runState?.started)
        stage("retired_owner=real_observation_no_stop_or_journal")
    }

    private lateinit var kind: RemoteBackendKind
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()
    private fun stage(text: String) = println("CHUNKS_PROTOCOL_SEEDING_INTEROP: " + kind.name + " " + text)

    private fun client(): TorrentClient {
        val credentials = RemoteCredentials(env("URL"), env("USER"), env("PASS"))
        return when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            RemoteBackendKind.DELUGE -> DelugeClient(credentials, env("DAEMON_ID").ifBlank {
                runBlocking { DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds() }.single() })
            RemoteBackendKind.BIGLYBT, RemoteBackendKind.ARIA2 -> error("Inventory-only client")
            RemoteBackendKind.RTORRENT -> error("rTorrent has its own port")
        }
    }

    private suspend fun waitFor(what: String, timeoutMs: Long = 120_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!runCatching { condition() }.getOrDefault(false)) {
            check(System.currentTimeMillis() < deadline) { "Timed out: $what" }
            delay(1_000)
        }
    }

    @org.junit.Before fun native() = io.github.gamesbyian.chunks.engine.DesktopLibtorrent.ensureLoaded()

    /** Deluge refreshes seeding time for an idle seed: a time limit stops it. */
    @Test fun deluge() = timeJourney(RemoteBackendKind.DELUGE)

    /**
     * Transmission: 4.0.5 keeps secondsSeeding at 0 for an idle seed verified at Add,
     * 4.1.1 advances it, and the rig cannot connect a peer to it. Either way: real
     * counters are read, and a Stop happens only once the client's own counter passes the limit.
     */
    @Test fun transmission() = timeJourney(RemoteBackendKind.TRANSMISSION, expectStop = false)

    /** qBittorrent: a ratio Stop from its own counters after real piece traffic both ways. */
    @Test fun qbittorrent() = ratioJourney(RemoteBackendKind.QBITTORRENT, peerPort = 51514)

    /** Transmission: the same ratio Stop from its own counters, the Local peers dialling its peer port. */
    @Test fun transmissionRatio() = ratioJourney(RemoteBackendKind.TRANSMISSION, peerPort = 51513)

    private fun timeJourney(backend: RemoteBackendKind, expectStop: Boolean = true) = runBlocking {
        kind = backend
        val root = File(env("PAYLOAD_DIR"))
        assumeTrue("Only with an explicitly configured real client",
            env("URL").isNotBlank() && env("PASS").isNotBlank() && root.isDirectory)
        val client = client()
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 500)
        val environment = RemoteSeeding.protocolEnvironment("seeding-interop-" + kind.name.lowercase())
        store = InteropAssignmentStore()
        default = SeedingPolicy(maxSeedSeconds = 8)
        val existing = client.torrents().map { it.hash.lowercase() }
        assertEquals("activation tick", RemoteSeeding.Tick.NO_WRITE, tick(ops, environment))
        val assignments = store
        assertTrue(existing.all { assignments.get(it)?.policy == null })

        val random = SecureRandom()
        val name = "chunks-protocol-seeding-" + System.currentTimeMillis().toString(36) + "-" + Integer.toHexString(random.nextInt())
        val bytes = ByteArray(96 * 1024 + 5).also(random::nextBytes)
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val hash = fx.infoHashV1.lowercase()
        check(hash !in existing) { "Fresh seeding fixture identity was already registered" }
        val folder = Files.createTempDirectory(root.toPath(), "chunks-seeding-" + hash.take(12) + "-").toFile()
        val owner = SeedingTimeFixtureOwner(folder, hash)
        var primaryFailure: Throwable? = null
        try {
            File(folder, "$name/a.bin").apply { parentFile.mkdirs(); writeBytes(bytes) }
            val added = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.torrent), folder.absolutePath, startNow = true))
            assertTrue("$added", added is ClientOperationOutcome.Verified || added is ClientOperationOutcome.Pending)
            waitFor("the client verified the pre-placed pieces and seeds") {
                client.seedingFacts(hash)?.seeding == true
            }
            val facts = requireNotNull(client.seedingFacts(hash))
            assertNotNull("uploaded counter", facts.uploadedBytes)
            assertNotNull("downloaded counter", facts.downloadedBytes)
            assertNotNull("seeding time", facts.seedingSeconds)
            stage("counters up=${facts.uploadedBytes != null} down=${facts.downloadedBytes != null} " +
                "seed_time=${facts.seedingSeconds != null} private=${facts.isPrivate} public_trackers=${facts.publicTrackerUrls?.size}")

            if (!expectStop) {
                // Version-dependent: Transmission 4.0.5 keeps secondsSeeding at 0 for an idle seed,
                // 4.1.1 (CI) advances it. Either way a Stop may follow only the client's own counter.
                var stopped = false
                for (attempt in 0 until 30) {
                    val before = client.seedingFacts(hash)?.seedingSeconds ?: 0
                    val tick = tick(ops, environment)
                    val a = assignments.get(hash)
                    if (a?.stoppedByRule != null || a?.stopAttemptedReason != null) {
                        assertEquals(RemoteSeeding.Tick.STOP_ATTEMPTED, tick)
                        assertTrue("never before the client's own 8 s", before >= 8 ||
                            (client.seedingFacts(hash)?.seedingSeconds ?: 0) >= 8)
                        assertTrue("verified stop: $a", a.stoppedByRule != null)
                        assertEquals(ClientRunState.STOPPED, client.torrent(hash)?.runState)
                        stopped = true
                        break
                    }
                    assertEquals("no Stop below the limit", RemoteSeeding.Tick.NO_WRITE, tick)
                    delay(1_000)
                }
                val a = requireNotNull(assignments.get(hash))
                assertTrue("managed: $a", a.policy != null)
                stage("time_counter_seconds=${client.seedingFacts(hash)?.seedingSeconds} " +
                    (if (stopped) "stopped_by_rule=verified" else "no_false_stop=true"))
                return@runBlocking
            }
            assertRetiredOwnerCannotStop(client, hash, environment) {
                it.seeding == true && (it.seedingSeconds ?: 0) >= 8
            }
            var probes = 0
            waitFor("the client's own seeding time passes 8 s and the rule stops the job") {
                if (probes++ % 10 == 0) client.seedingFacts(hash)?.let {
                    stage("probe seeding=${it.seeding} seconds=${it.seedingSeconds} note=${assignments.get(hash)?.note} " +
                        "source=${assignments.get(hash)?.source} policy=${assignments.get(hash)?.policy?.maxSeedSeconds}")
                }
                val tick = tick(ops, environment)
                val a = assignments.get(hash)
                if (a?.stoppedByRule != null) assertEquals(RemoteSeeding.Tick.STOP_ATTEMPTED, tick)
                a?.stoppedByRule != null || a?.stopAttemptedReason != null
            }
            val assignment = requireNotNull(assignments.get(hash))
            assertTrue("verified stop: $assignment", assignment.stoppedByRule != null)
            assertEquals(ClientRunState.STOPPED, client.torrent(hash)?.runState)
            assertTrue("stopped by its own time counter", (client.seedingFacts(hash)?.seedingSeconds ?: 0) >= 8)
            stage("stopped_by_rule=verified")

            assertTrue(ops.setStarted(hash, true) is ClientOperationOutcome.Verified)
            repeat(3) {
                assertEquals("no further Stop", RemoteSeeding.Tick.NO_WRITE, tick(ops, environment))
            }
            assertEquals(true, client.torrent(hash)?.runState?.started)
            assertTrue(existing.all { assignments.get(it)?.stoppedByRule == null && assignments.get(it)?.stopAttemptedReason == null })
            stage("manual_start_respected=true")
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                // This is fixture retirement, not a REMOVE_WITH_DATA product witness.
                // Independently prove absence before releasing its local backing.
                owner.retire({ client.torrents() }, { ops.remove(hash, deleteData = false) }, ::stage)
            } catch (cleanup: Throwable) {
                val original = primaryFailure
                if (original != null) original.addSuppressed(cleanup) else throw cleanup
            }
        }
    }

    private fun ratioJourney(backend: RemoteBackendKind, peerPort: Int) = runBlocking {
        kind = backend
        val root = File(env("PAYLOAD_DIR"))
        assumeTrue("Only with an explicitly configured real client",
            env("URL").isNotBlank() && env("PASS").isNotBlank() && root.isDirectory)
        val client = client()
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 500)
        val environment = RemoteSeeding.protocolEnvironment("seeding-ratio-interop-" + kind.name.lowercase())
        store = InteropAssignmentStore()
        default = SeedingPolicy(ratioGoal = java.math.BigDecimal("0.5"))
        assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(ops, environment))
        val assignments = store

        val engines = NativeEngineFixtures()
        val scratch = OwnedSeedingDirectory(Files.createTempDirectory("chunks-ratio-local-").toFile())
        var retireRemote: (suspend () -> Unit)? = null
        var primaryFailure: Throwable? = null
        fun engine() = engines.start(LocalEngineConfig(
            listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1
        ))
        try {
            val random = SecureRandom()
            val name = "chunks-protocol-ratio-" + System.currentTimeMillis().toString(36) + "-" + Integer.toHexString(random.nextInt())
            val source = File(scratch.directory, "seed").apply { check(mkdir()) }
            val leechPlace = File(scratch.directory, "leech").apply { check(mkdir()) }
            val payload = ByteArray(400_000).also(random::nextBytes)
            File(source, "$name/episode.bin").apply { parentFile.mkdirs(); writeBytes(payload) }
            val torrent = org.libtorrent4j.TorrentBuilder().path(File(source, name)).pieceSize(16 * 1024)
                .flags(org.libtorrent4j.TorrentBuilder.V1_ONLY).addTracker("http://127.0.0.1:1/announce")
                .generate().entry().bencode()
            val hash = ClientAddSource.TorrentFile(torrent).infoHash.lowercase()
            check(client.torrents().none { it.hash.equals(hash, ignoreCase = true) }) {
                "Fresh ratio fixture identity was already registered"
            }
            val folder = Files.createTempDirectory(root.toPath(), "chunks-ratio-" + hash.take(12) + "-").toFile()
            val owner = SeedingTimeFixtureOwner(folder, hash)
            retireRemote = {
                owner.retire({ client.torrents() }, { ops.remove(hash, deleteData = false) }, ::stage)
            }
            val added = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), folder.absolutePath, startNow = true))
            assertTrue("$added", added is ClientOperationOutcome.Verified || added is ClientOperationOutcome.Pending)
            // The client downloads every piece from a Local seeder that dials it: ratio 0.
            val seeder = engine()
            assertTrue(seeder.addStopped(torrent, source) is io.github.gamesbyian.chunks.engine.LocalAddResult.AddedStopped)
            seeder.resume(hash)
            seeder.connectPeer(hash, java.net.InetSocketAddress("127.0.0.1", peerPort))
            waitFor("the client downloaded every piece from Local") {
                client.torrent(hash)?.let { it.totalBytes != null && it.completedBytes == it.totalBytes } == true
            }
            tick(ops, environment)
            assertEquals("ratio 0: still running", true, client.torrent(hash)?.runState?.started)
            engines.retire(seeder)
            // A fresh Local leech pulls every piece back: the client's own upload counter grows.
            val leech = engine()
            assertTrue(leech.addStoppedChecked(torrent, leechPlace) is io.github.gamesbyian.chunks.engine.LocalAddResult.AddedStopped)
            leech.resume(hash)
            leech.connectPeer(hash, java.net.InetSocketAddress("127.0.0.1", peerPort))
            waitFor("Local leech got every piece from the client") { leech.status(hash)?.progressPpm == 1_000_000 }
            assertRetiredOwnerCannotStop(client, hash, environment) {
                val downloaded = it.downloadedBytes ?: 0
                it.seeding == true && downloaded > 0 &&
                    java.math.BigDecimal(it.uploadedBytes ?: 0) >=
                    java.math.BigDecimal(downloaded).multiply(java.math.BigDecimal("0.5"))
            }
            waitFor("the client's own counters pass the ratio and the rule stops the job", 90_000) {
                tick(ops, environment)
                assignments.get(hash)?.let { it.stoppedByRule != null || it.stopAttemptedReason != null } == true
            }
            assertTrue("verified stop", assignments.get(hash)?.stoppedByRule != null)
            assertEquals(ClientRunState.STOPPED, client.torrent(hash)?.runState)
            val facts = requireNotNull(client.seedingFacts(hash))
            assertTrue("real counters: up >= 0.5 x down", java.math.BigDecimal(requireNotNull(facts.uploadedBytes)) >=
                java.math.BigDecimal("0.5").multiply(java.math.BigDecimal(requireNotNull(facts.downloadedBytes))))
            stage("ratio_stop=verified")
            assertTrue(ops.setStarted(hash, true) is ClientOperationOutcome.Verified)
            repeat(3) { assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(ops, environment)) }
            assertEquals(true, client.torrent(hash)?.runState?.started)
            stage("manual_start_respected=true")
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                retireRatioFixture(engines::close, retireRemote, scratch, ::stage)
            } catch (cleanup: Throwable) {
                val original = primaryFailure
                if (original != null) original.addSuppressed(cleanup) else throw cleanup
            }
        }
    }
}

/** Exclusive directory identity, retained whenever its owner cannot be retired. */
internal class OwnedSeedingDirectory(val directory: File) {
    val path: Path = directory.toPath().toAbsolutePath().normalize()
    private val identity = requireNotNull(
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    ) { "Fixture directory identity unavailable" }

    fun requireOwned() {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        check(attrs.isDirectory && attrs.fileKey() == identity) { "Seeding fixture backing owner changed" }
    }

    fun retire() {
        requireOwned()
        // Files.walk does not follow symbolic links by default. Delete only
        // the exclusively created fixture subtree, never its parent.
        Files.walk(path).use { paths ->
            paths.sorted(Comparator.reverseOrder<Path>()).forEach { Files.delete(it) }
        }
        check(Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) { "Fixture backing still present" }
    }
}

/** Both native peers must retire before either remote or local backing is released. */
internal suspend fun retireRatioFixture(
    closeLocalEngines: () -> Unit,
    retireRemote: (suspend () -> Unit)?,
    scratch: OwnedSeedingDirectory,
    stage: (String) -> Unit
) {
    var localRetired = false
    var remoteRetired = false
    var scratchRetired = false
    try {
        closeLocalEngines()
        localRetired = true
        retireRemote?.invoke()
        remoteRetired = retireRemote != null
        scratch.retire()
        scratchRetired = true
    } finally {
        stage("ratio_cleanup local_engines_retired=$localRetired " +
            "remote_fixture_retired=${if (retireRemote == null) "not-created" else remoteRetired} " +
            "local_scratch_retired=$scratchRetired")
    }
}

/**
 * Exclusive, disposable remote seeding fixture. A lost reply or a dead daemon
 * never authorizes deleting its backing. Only the reviewed exact registration
 * is eligible for a single non-payload removal; independently re-read the
 * complete roster before retiring the original directory.
 */
internal class SeedingTimeFixtureOwner(folder: File, private val hash: String) {
    private val backing = OwnedSeedingDirectory(folder)
    private val path = backing.path

    private fun ownsDirectory(row: ClientTorrent): Boolean {
        val reported = row.downloadDirectory ?: return false
        val root = path.toString().trimEnd('/')
        return ClientHashes.sameDirectory(reported, root) || reported.startsWith("$root/")
    }

    suspend fun retire(
        readRoster: suspend () -> List<ClientTorrent>,
        removeJob: suspend () -> ClientOperationOutcome,
        stage: (String) -> Unit
    ) {
        var category = "Unverified"
        var removeCalls = 0
        var absent = false
        var backingRetired = false
        try {
            backing.requireOwned()
            val before = readRoster()
            val matches = before.filter { it.hash.equals(hash, ignoreCase = true) }
            check(matches.size <= 1) { "Ambiguous time-seeding fixture identity" }
            check(before.none { !it.hash.equals(hash, ignoreCase = true) && ownsDirectory(it) }) {
                "Another job claims time-seeding fixture backing"
            }
            matches.singleOrNull()?.let { row ->
                check(ClientHashes.sameDirectory(row.downloadDirectory, path.toString())) {
                    "Time-seeding registration moved outside its owned fixture"
                }
                removeCalls = 1
                val outcome = removeJob()
                check(outcome.hash.equals(hash, ignoreCase = true)) { "Wrong cleanup receipt identity" }
                category = outcome.javaClass.simpleName
            }
            val after = readRoster()
            check(after.none { it.hash.equals(hash, ignoreCase = true) || ownsDirectory(it) }) {
                "Time-seeding fixture retirement was not verified"
            }
            absent = true
            backing.retire()
            backingRetired = true
            if (removeCalls == 0) category = "Verified"
        } finally {
            stage("cleanup=$category")
            stage("cleanup_remove_calls=$removeCalls registration_absent=$absent backing_retired=$backingRetired")
        }
    }
}
