package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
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

/** O153/O174: a saved permission for a magnet that turns out to be a hybrid torrent, with real torrent engines on both sides. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LateRouteFullIdentityTest {
    @get:Rule val temp = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val engines = ArrayList<LocalTorrentEngine>()
    private val targetId = "a".repeat(64)

    @Before fun native() {
        DesktopLibtorrent.ensureLoaded()
        LocalMutationFence.revision.let { it.acceptObservation(it.snapshot(), emptyList<io.github.gamesbyian.chunks.engine.LocalTransferStatus>()) }
    }
    @After fun stop() { engines.forEach { it.close() } }

    private class Device(val engine: LocalTorrentEngine, val place: File, val client: LocalTorrentClient)

    private fun device(fence: LocalWriteFence = LocalWriteFence.singleWriter): Device {
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder(),
            allowMultipleConnectionsPerIp = true)).also { it.start(); engines += it }
        val place = temp.newFolder().canonicalFile
        return Device(engine, place, LocalTorrentClient({ engine }, places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.path
            override fun resolve(directory: String?) = place
        }, fence = fence))
    }

    private fun policies(): SmartRoutingPolicyStore {
        val store = SmartRoutingPolicyStore(context)
        val ready = store.read() as SmartRoutingPolicyStore.Read.Ready
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(ready.revision, SmartRoutingPolicyStore.Policy(true,
            rules = listOf(SmartRoutingPreview.Rule("music", 0, SmartRoutingPreview.Kind.MUSIC, 90, targetId)))))
        return store
    }

    /** Two songs of several pieces, so that the v2 piece layers are needed too. */
    private fun album(seeder: Device): ByteArray {
        val name = "Album ${System.nanoTime()}"
        val files = listOf("01 First.mp3" to ByteArray(96 * 1024), "02 Second.mp3" to ByteArray(70 * 1024 + 5))
            .onEach { SecureRandom().nextBytes(it.second) }
        files.forEach { (file, bytes) -> File(seeder.place, "$name/$file").apply { parentFile!!.mkdirs(); writeBytes(bytes) } }
        return TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
            files.map { (f, b) -> TorrentMetainfoBuilder.Entry(listOf(f), b.size.toLong()) { b.inputStream() } },
            trackerTiers = emptyList(), pieceLength = 16 * 1024, hybrid = true), v2Only = false).torrent
    }

    private suspend fun waitFor(what: String, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition()) { check(System.currentTimeMillis() < deadline) { "Timed out: $what" }; delay(50) }
    }

    private class Resolved(val source: Device, val identity: TorrentIdentity, val grant: LateRouteGrant)

    /** A magnet of a new album whose metadata has arrived, stopped, with its permission saved before that. */
    private suspend fun resolved(bothTopics: Boolean, directory: String, removeHere: Boolean, policies: SmartRoutingPolicyStore,
                                 store: LateRouteGrantStore, carryRules: Boolean = false): Resolved {
        val source = device(LocalWriteFence.of(LocalMutationFence.revision))
        val seeder = device()
        val bytes = album(seeder)
        val identity = TorrentMetainfoReader.inspectV2(bytes).identity
        assertTrue(withContext(RemoteWriteOwnerFence { true }) { seeder.client.addFullStopped(identity, bytes) {} }
            is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified)
        val magnet = "magnet:?" + listOfNotNull("xt=urn:btih:${identity.v1}", "xt=urn:btmh:1220${identity.v2}".takeIf { bothTopics }).joinToString("&")
        val pending = source.engine.addMagnet(magnet, source.place,
            listOf(InetSocketAddress("127.0.0.1", seeder.engine.listenPort()))) as LocalAddResult.FetchingMetadata
        val grant = LateRouteGrants.grant(pending.status.infoHash, pending.status.savePath,
            requireNotNull(pending.status.addedAtEpochMillis), targetId, "account", directory,
            (policies.read() as SmartRoutingPolicyStore.Read.Ready).revision, "music", removeHere = removeHere, carryRules = carryRules)
        assertTrue(store.add(grant))
        assertEquals("kept across a restart", grant, LateRouteGrantStore(context).read()?.single { it.id == grant.id })
        waitFor("the seeder's own check") { seeder.engine.status(identity.legacyLocator())?.stopsAfterCheck == false }
        seeder.engine.resume(identity.legacyLocator())
        waitFor("metadata") { source.engine.status(grant.hash)?.let { it.metadataKnown && it.stopped && it.identityUnresolved != bothTopics } == true }
        return Resolved(source, identity, grant)
    }

    private suspend fun tick(client: () -> TorrentClient, from: Resolved, store: LateRouteGrantStore, policies: SmartRoutingPolicyStore,
                             receipts: ProtocolOperationReceiptOwner, now: () -> Long = System::currentTimeMillis) =
        LateRouteGrants.tick(context, ProtocolMoveTarget(targetId, "Studio", "scope") { ClientOperations(client()) }, "account",
            { true }, { true }, engine = { from.source.engine }, source = { ClientOperations(from.source.client) }, store = store,
            policies = policies, receipts = receipts, clock = now)

    private fun copiesOnce(directory: String, client: TorrentClient) = runBlocking {
        val port = client as FullIdentityJobPort
        val policies = policies()
        val store = LateRouteGrantStore(context)
        val receipts = ProtocolOperationReceiptOwner()
        for (removeHere in listOf(false, true)) {
            val from = resolved(bothTopics = true, directory, removeHere, policies, store)
            val step = "removeHere=$removeHere"
            waitFor("one copy $step") { tick({ client }, from, store, policies, receipts) == 1 }
            assertEquals(step, if (removeHere) LateRouteGrant.State.MOVED else LateRouteGrant.State.COPIED,
                store.read()?.single { it.id == from.grant.id }?.state)
            val copy = requireNotNull(port.fullJob(from.identity))
            assertTrue(step, copy.runState == ClientRunState.STOPPED || copy.runState == ClientRunState.CHECKING)
            assertEquals(step, removeHere, from.source.client.fullJob(from.identity) == null)
            assertEquals("a finished move leaves nothing to finish", !removeHere,
                TransferMoveStore(context).fromClient(EnvironmentSnapshots.LOCAL.value, from.identity.storedIdentity()).isNotEmpty())
            assertTrue("no Local screen is needed for the next change", !LocalMutationFence.revision.blocksMutations())
            // Used once: removed there again, it is not sent a second time.
            withContext(RemoteWriteOwnerFence { true }) { port.removeFullJob(copy) {} }
            assertEquals(0, tick({ client }, from, store, policies, receipts))
            assertNull(port.fullJob(from.identity))
        }
    }

    @Test fun aHybridMagnetIsCopiedOnceUnderItsFullIdentityAndRemovedHereOnlyWhenAllowed() {
        val target = device()
        copiesOnce(target.place.path, target.client)
    }

    @Test fun theSameOnRealQBittorrent() {
        val url = System.getenv("CHUNKS_INTEROP_QB5_URL").orEmpty()
        assumeTrue("A real qBittorrent 5.x daemon is not configured", url.isNotEmpty())
        val client = QBittorrentClient(RemoteCredentials(url, System.getenv("CHUNKS_INTEROP_QB5_USER").orEmpty(),
            System.getenv("CHUNKS_INTEROP_QB5_PASS").orEmpty()))
        copiesOnce(requireNotNull(runBlocking { client.session().defaultDownloadDirectory }), client)
        println("CHUNKS_LATE_ROUTE_FULL: PASS")
    }

    @Test fun itsOwnLimitGoesWithTheJobAndOneThatCannotGoKeepsTheJobHere() = runBlocking {
        val target = device()
        val policies = policies()
        val store = LateRouteGrantStore(context)
        for ((limit, moved) in listOf(20L * 1024 to true, 20_000L to false)) {
            val from = resolved(bothTopics = true, target.place.path, removeHere = true, policies, store, carryRules = true)
            assertTrue(from.source.engine.setUploadLimit(from.grant.hash, limit))
            waitFor("one copy with $limit") { tick({ target.client }, from, store, policies, ProtocolOperationReceiptOwner()) == 1 }
            assertEquals(if (moved) LateRouteGrant.State.MOVED else LateRouteGrant.State.RULES,
                store.read()?.single { it.id == from.grant.id }?.state)
            assertEquals("$limit", if (moved) 20L * 1024 else 0L, target.client.ownSpeedLimit(from.identity, upload = true)?.current)
            assertEquals("$limit", moved, from.source.client.fullJob(from.identity) == null)
        }
    }

    @Test fun aClientWithoutFullIdentityOrAnotherKindOfFileSendsNothingAndKeepsTheJob() = runBlocking {
        val target = device()
        val store = LateRouteGrantStore(context)
        val receipts = ProtocolOperationReceiptOwner()
        val policies = policies()
        val v1Only = object : TorrentClient by target.client {}
        val first = resolved(bothTopics = true, target.place.path, removeHere = true, policies, store)
        assertEquals(0, tick({ v1Only }, first, store, policies, receipts))
        assertEquals(LateRouteGrant.State.UNSUPPORTED, store.read()?.single { it.id == first.grant.id }?.state)
        // One file the person no longer wants: the whole job is not what was allowed.
        val second = resolved(bothTopics = true, target.place.path, removeHere = true, policies, store)
        val key = second.identity.legacyLocator()
        val review = requireNotNull(second.source.engine.readStoppedFilePriorities(key, second.identity))
        second.source.engine.applyStoppedFilePriorities(review, review.files.associate { it.index to it.priority } + (review.files.first().index to 0))
        waitFor("a decision") { tick({ target.client }, second, store, policies, receipts) == 1 }
        assertEquals(LateRouteGrant.State.REFUSED, store.read()?.single { it.id == second.grant.id }?.state)
        for (job in listOf(first, second)) {
            assertNull(target.client.fullJob(job.identity))
            assertNotNull(job.source.client.fullJob(job.identity))
        }
    }

    @Test fun aJobStartedHereRightAfterTheCopyIsKept() = runBlocking {
        val target = device()
        val store = LateRouteGrantStore(context)
        val receipts = ProtocolOperationReceiptOwner()
        val policies = policies()
        val from = resolved(bothTopics = true, target.place.path, removeHere = true, policies, store)
        var started = false
        // The removal reads the destination once more. The person presses Start here at that moment.
        val client = object : TorrentClient by target.client, FullIdentityJobPort by target.client {
            override suspend fun fullJob(identity: TorrentIdentity) = target.client.fullJob(identity).also {
                if (store.read()?.single()?.state == LateRouteGrant.State.KEPT && !started) {
                    started = true
                    from.source.engine.resume(from.grant.hash)
                    waitFor("Start") { from.source.engine.status(from.grant.hash)?.stopped == false }
                }
            }
        }
        waitFor("one copy") { tick({ client }, from, store, policies, receipts) == 1 }
        assertTrue(started)
        assertEquals(LateRouteGrant.State.KEPT, store.read()?.single()?.state)
        assertNotNull(from.source.client.fullJob(from.identity))
        assertNotNull(target.client.fullJob(from.identity))
        val definition = requireNotNull(target.client.fullDefinition(requireNotNull(target.client.fullJob(from.identity))))
        val other = device()
        assertTrue(other.client.addFullStopped(from.identity, definition, target.place.path) {} is
            io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Refused)
        assertNull("not in a folder that was not approved", other.client.fullJob(from.identity))
    }

    /** The v2 half of such a torrent is unproven until its own hashes are here, so neither identity may be sent. */
    @Test fun aV1OnlyLinkOfAHybridWaitsUnusedAndThenExpires() = runBlocking {
        val target = device()
        val store = LateRouteGrantStore(context)
        val receipts = ProtocolOperationReceiptOwner()
        val policies = policies()
        val from = resolved(bothTopics = false, target.place.path, removeHere = true, policies, store)
        repeat(3) { assertEquals(0, tick({ target.client }, from, store, policies, receipts)) }
        assertEquals(LateRouteGrant.State.WAITING, store.read()?.single()?.state)
        assertEquals(0, tick({ target.client }, from, store, policies, receipts, now = { from.grant.expiresAt }))
        assertEquals(LateRouteGrant.State.EXPIRED, store.read()?.single()?.state)
        assertTrue(target.engine.list().isEmpty())
        assertNotNull(from.source.engine.status(from.grant.hash))
    }
}
