package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O153: a saved permission copies one resolved magnet once, with no Details screen open, using real torrent engines. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class LateRouteGrantsTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val rule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val engines = ArrayList<LocalTorrentEngine>()
    private val targetId = "a".repeat(64)

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private class Device(val engine: LocalTorrentEngine, val place: File, val ops: ClientOperations,
                         private val fence: LocalScreenObservationRevision) {
        fun observe() { fence.acceptObservation(fence.snapshot(), engine.list()) }
    }

    private fun device(name: String): Device {
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true))
            .also { it.start(); engines += it }
        val place = temp.newFolder(name).canonicalFile
        val fence = LocalScreenObservationRevision()
        val places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.path
            override fun resolve(directory: String?) = if (directory == null) place else LocalClientPlaces.within(listOf(place), directory)
        }
        return Device(engine, place, ClientOperations(LocalTorrentClient({ engine }, places = places,
            fence = LocalWriteFence.of(fence)), readbackAttempts = 40, readbackDelayMillis = 100), fence)
    }

    private suspend fun waitFor(condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + 60_000
        while (!condition()) { check(System.currentTimeMillis() < deadline) { "Timed out" }; delay(50) }
    }

    private fun policies(): SmartRoutingPolicyStore {
        val store = SmartRoutingPolicyStore(context)
        val ready = store.read() as SmartRoutingPolicyStore.Read.Ready
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(ready.revision, SmartRoutingPolicyStore.Policy(true,
            rules = listOf(SmartRoutingPreview.Rule("music", 0, SmartRoutingPreview.Kind.MUSIC, 90, targetId)))))
        return store
    }

    private fun song(): ByteArray {
        val payload = ByteArray(1024) { it.toByte() }
        return "d4:infod6:lengthi1024e4:name8:song.mp312:piece lengthi16384e6:pieces20:".toByteArray() +
            MessageDigest.getInstance("SHA-1").digest(payload) + "ee".toByteArray()
    }

    @Test fun aSavedPermissionCopiesTheResolvedMagnetOnceWithoutTheScreen() = runBlocking {
        val source = device("source")
        val target = device("target")
        val seeder = device("seeder")
        File(seeder.place, "song.mp3").writeBytes(ByteArray(1024) { it.toByte() })
        val hash = (seeder.engine.addStopped(song(), seeder.place) as LocalAddResult.AddedStopped).status.infoHash
        val policies = policies()
        val revision = (policies.read() as SmartRoutingPolicyStore.Read.Ready).revision
        val store = LateRouteGrantStore(context)
        val receipts = ProtocolOperationReceiptOwner()
        val magnet = "magnet:?xt=urn:btih:$hash&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce"
        val pending = source.engine.addMagnet(magnet, source.place,
            listOf(InetSocketAddress("127.0.0.1", seeder.engine.listenPort()))) as LocalAddResult.FetchingMetadata
        val added = requireNotNull(pending.status.addedAtEpochMillis)
        val grant = LateRouteGrants.grant(hash, pending.status.savePath, added, targetId, "account", target.place.path, revision, "music")
        assertTrue(store.add(grant))
        assertFalse("one waiting permission per magnet", store.add(grant.copy(id = "second")))
        val move = ProtocolMoveTarget(targetId, "Studio", "scope") { target.ops }
        suspend fun tick(local: Boolean = true, owner: Boolean = true) = LateRouteGrants.tick(context, move, "account", { local }, { owner },
            engine = { source.engine }, source = { source.ops }, store = store, policies = policies, receipts = receipts)
        assertEquals("metadata has not arrived", 0, tick())
        assertEquals(LateRouteGrant.State.WAITING, store.read()?.single()?.state)
        seeder.engine.resume(hash)
        waitFor { source.engine.status(hash)?.let { it.metadataKnown && it.stopped } == true }
        source.observe(); target.observe()
        assertEquals("this device's transfers are locked", 0, tick(local = false))
        assertEquals("the client disconnected", 0, tick(owner = false))
        assertNull(target.ops.client.torrent(hash))
        assertEquals(1, tick())
        assertEquals(LateRouteGrant.State.COPIED, store.read()?.single()?.state)
        assertEquals(ClientRunState.STOPPED, target.ops.client.torrent(hash)?.runState)
        assertNotNull("the job here stays", source.engine.status(hash))
        assertEquals(0L, source.engine.status(hash)?.payloadDownloadedBytes)
        // Removed there again: the used permission never copies it a second time, even if it is granted anew.
        assertTrue(target.engine.removeKeepingData(hash))
        assertEquals(0, tick())
        assertTrue(store.add(grant.copy(id = "again")))
        assertEquals(0, tick())
        assertEquals(LateRouteGrant.State.REFUSED, store.read()?.single()?.state)
        assertNull(target.ops.client.torrent(hash))
    }

    /** aria2 1.37.0 from CHUNKS_INTEROP_ARIA2_URL/SECRET, with the same factory a saved aria2 client uses. */
    @Test fun aLiveAria2GetsTheJobPausedOnceAndItIsThenRemovedHere() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        org.junit.Assume.assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val secret = System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty()
        val profile = AdditionalFeedRig.profile(io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2,
            io.github.gamesbyian.chunks.rpc.RemoteCredentials(url, "", secret))
        val rpc = io.github.gamesbyian.chunks.rpc.Aria2Rpc(url, secret)
        suspend fun jobs() = rpc.inspectForCatalog().snapshot.torrents
        val before = jobs().map { it.gid }.toSet()
        val source = device("source")
        val hash = (source.engine.addStopped(song(), source.place) as LocalAddResult.AddedStopped).status.infoHash
        source.observe()
        val policies = SmartRoutingPolicyStore(context)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, policies.save((policies.read() as SmartRoutingPolicyStore.Read.Ready).revision,
            SmartRoutingPolicyStore.Policy(true, rules = listOf(SmartRoutingPreview.Rule("music", 0, SmartRoutingPreview.Kind.MUSIC, 90, profile.id)))))
        val store = LateRouteGrantStore(context)
        val target = requireNotNull(AdditionalClientFeedIntake.copyTarget(profile) { true })
        val row = requireNotNull(source.engine.status(hash))
        val grant = LateRouteGrants.grant(hash, row.savePath, requireNotNull(row.addedAtEpochMillis), profile.id, "account",
            requireNotNull(target.createOperations().session().defaultDownloadDirectory),
            (policies.read() as SmartRoutingPolicyStore.Read.Ready).revision, "music", removeHere = true)
        assertTrue(store.add(grant))
        suspend fun tick() = LateRouteGrants.tick(context, target, "account", { true }, { true }, engine = { source.engine },
            source = { source.ops }, store = store, policies = policies, receipts = ProtocolOperationReceiptOwner())
        try {
            assertEquals(1, tick())
            assertEquals(LateRouteGrant.State.MOVED, store.read()?.single()?.state)
            assertNull(source.engine.status(hash))
            val added = jobs().single { it.gid !in before }
            assertEquals(hash to io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, added.infoHash to added.state)
            assertEquals(0, tick())
            println("CHUNKS_ARIA2_LATE_ROUTE: copied=paused removed_here=true repeated=false")
        } finally {
            jobs().filter { it.gid !in before }.forEach { job ->
                (java.net.URL(url).openConnection() as java.net.HttpURLConnection).run {
                    requestMethod = "POST"; doOutput = true
                    outputStream.use { it.write("""{"jsonrpc":"2.0","id":"t","method":"aria2.forceRemove","params":["token:$secret","${job.gid}"]}""".toByteArray()) }
                    responseCode
                }
            }
        }
    }

    /** BiglyBT 4 with XMWebUI from CHUNKS_INTEROP_BIGLYBT_URL/USER/PASS, with the same factory a saved BiglyBT client uses. */
    @Test fun aLiveBiglyBtGetsTheJobStoppedOnceAndItIsThenRemovedHere() = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_BIGLYBT_$name").orEmpty()
        org.junit.Assume.assumeTrue("Only with an explicitly configured real client", env("URL").isNotBlank())
        val profile = AdditionalFeedRig.profile(io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT,
            io.github.gamesbyian.chunks.rpc.RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val rpc = io.github.gamesbyian.chunks.rpc.BiglyBtRpc(profile.credentials)
        val source = device("source")
        val hash = (source.engine.addStopped(song(), source.place) as LocalAddResult.AddedStopped).status.infoHash
        source.observe()
        val policies = SmartRoutingPolicyStore(context)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, policies.save((policies.read() as SmartRoutingPolicyStore.Read.Ready).revision,
            SmartRoutingPolicyStore.Policy(true, rules = listOf(SmartRoutingPreview.Rule("music", 0, SmartRoutingPreview.Kind.MUSIC, 90, profile.id)))))
        val store = LateRouteGrantStore(context)
        val target = requireNotNull(AdditionalClientFeedIntake.copyTarget(profile) { true })
        val row = requireNotNull(source.engine.status(hash))
        assertTrue(store.add(LateRouteGrants.grant(hash, row.savePath, requireNotNull(row.addedAtEpochMillis), profile.id, "account",
            requireNotNull(target.createOperations().session().defaultDownloadDirectory),
            (policies.read() as SmartRoutingPolicyStore.Read.Ready).revision, "music", removeHere = true)))
        suspend fun tick() = LateRouteGrants.tick(context, target, "account", { true }, { true }, engine = { source.engine },
            source = { source.ops }, store = store, policies = policies, receipts = ProtocolOperationReceiptOwner())
        try {
            assertEquals(1, tick())
            assertEquals(LateRouteGrant.State.MOVED, store.read()?.single()?.state)
            assertNull(source.engine.status(hash))
            val added = rpc.transfers().jobs.single { it.catalogIdentity?.v1 == hash }
            assertEquals(0L, added.selectedCompletedBytes)
            assertEquals(io.github.gamesbyian.chunks.rpc.ClientRunState.STOPPED, target.createOperations().client.torrent(hash)?.runState)
            assertEquals(0, tick())
            println("CHUNKS_BIGLYBT_LATE_ROUTE: copied=stopped removed_here=true repeated=false")
        } finally {
            val now = rpc.transfers()
            now.jobs.singleOrNull { it.catalogIdentity?.v1 == hash }?.let { job ->
                kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence { true } +
                    io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary {}) { rpc.Reports(now).removeStopped(job) }
            }
        }
    }

    /** The automatic choice for later magnets: one grant each, only for enrolled ones, and never after a rule change. */
    @Test fun aStandingPermissionCopiesEachLaterMagnetOnceWhenItsRuleMatchesFirst() = runBlocking {
        val source = device("source"); val target = device("target"); val seeder = device("seeder")
        File(seeder.place, "song.mp3").writeBytes(ByteArray(1024) { it.toByte() })
        val hash = (seeder.engine.addStopped(song(), seeder.place) as LocalAddResult.AddedStopped).status.infoHash
        val policies = policies()
        fun rules() = policies.read() as SmartRoutingPolicyStore.Read.Ready
        val standing = StandingRouteStore(context)
        assertTrue(standing.reset())
        val grants = LateRouteGrantStore(context)
        fun magnet() = (source.engine.addMagnet("magnet:?xt=urn:btih:$hash&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce", source.place,
            listOf(InetSocketAddress("127.0.0.1", seeder.engine.listenPort()))) as LocalAddResult.FetchingMetadata).status
        val move = ProtocolMoveTarget(targetId, "Studio", "scope") { target.ops }
        suspend fun tick(id: ProtocolMoveTarget = move) = LateRouteGrants.tick(context, id, "account", { true }, { true },
            engine = { source.engine }, source = { source.ops }, store = grants, policies = policies, receipts = ProtocolOperationReceiptOwner())
        suspend fun known() = waitFor { source.engine.status(hash)?.let { it.metadataKnown && it.stopped } == true }
        val first = magnet()
        StandingRoutes.enroll(context, first)
        assertEquals("nothing is allowed yet", emptyList<StandingMagnet>(), standing.read()?.magnets)
        assertTrue(standing.allow(StandingRoute(targetId, "account", target.place.path, rules().revision, removeHere = false)))
        assertFalse("only magnets added after the permission", StandingRoutes.pending(context, targetId))
        StandingRoutes.enroll(context, first)
        assertTrue(StandingRoutes.pending(context, targetId))
        assertEquals("metadata has not arrived", 0, tick())
        assertEquals(emptyList<LateRouteGrant>(), grants.read())
        seeder.engine.resume(hash)
        known()
        source.observe(); target.observe()
        assertEquals("another account", 0, LateRouteGrants.tick(context, move, "other", { true }, { true }, engine = { source.engine },
            source = { source.ops }, store = grants, policies = policies, receipts = ProtocolOperationReceiptOwner()))
        assertEquals(1, tick())
        assertEquals(LateRouteGrant.State.COPIED, grants.read()?.single()?.state)
        assertEquals(ClientRunState.STOPPED, target.ops.client.torrent(hash)?.runState)
        assertNotNull(source.engine.status(hash))
        assertTrue(target.engine.removeKeepingData(hash))
        assertEquals("used once", 0, tick())
        assertEquals(emptyList<StandingMagnet>(), standing.read()?.magnets)

        // An earlier matching rule for another client decides first, and nothing may go to that client.
        val row = requireNotNull(source.engine.status(hash))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, policies.save(rules().revision, rules().policy.copy(rules =
            listOf(SmartRoutingPreview.Rule("other", 5, SmartRoutingPreview.Kind.MUSIC, 90, "b".repeat(64))) + rules().policy.rules)))
        StandingRoutes.enroll(context, row)
        assertEquals("a rule change pauses it", emptyList<StandingMagnet>(), standing.read()?.magnets)
        assertTrue(standing.allow(StandingRoute(targetId, "account", target.place.path, rules().revision, removeHere = false)))
        StandingRoutes.enroll(context, row)
        assertEquals(1, standing.read()?.magnets?.size)
        assertEquals(0, tick())
        assertEquals("judged once and forgotten", emptyList<StandingMagnet>(), standing.read()?.magnets)
        assertNull(target.ops.client.torrent(hash))

        // Kept here by the person.
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, policies.save(rules().revision, rules().policy.copy(rules = rules().policy.rules.drop(1))))
        assertTrue(standing.allow(StandingRoute(targetId, "account", target.place.path, rules().revision, removeHere = false)))
        StandingRoutes.enroll(context, row)
        assertTrue(standing.drop(hash))
        assertEquals(0, tick())
        assertNull(target.ops.client.torrent(hash))
        StandingRoutes.enroll(context, row)
        assertTrue(standing.forbid(targetId))
        assertFalse(StandingRoutes.pending(context, targetId))
        context.getSharedPreferences("chunks_standing_routes_v1", Context.MODE_PRIVATE).edit().putString("state", "{}").commit()
        assertNull(standing.read())
        assertFalse("an unreadable permission is not replaced",
            standing.allow(StandingRoute(targetId, "account", target.place.path, rules().revision, removeHere = false)))
        assertTrue(standing.reset())
    }

    /** Keep and Stop hold at every point before a copy is claimed, and a new permission never reaches back. */
    @Test fun keepAndStopWithdrawWhatAStandingPermissionHasNotSentYet() {
        val standing = StandingRouteStore(context)
        assertTrue(standing.reset())
        val grants = LateRouteGrantStore(context)
        grants.read()?.forEach { grants.remove(it.id) }
        val magnet = StandingMagnet("d".repeat(40), "/downloads", 1_000, 5_000)
        fun grant(hash: String = magnet.hash, client: String = targetId, given: Boolean = true) =
            LateRouteGrants.grant(hash, "/downloads", 1_000, client, "account", "/media", 1, "music", standing = given)
        val old = StandingRoute(targetId, "account", "/media", 1, removeHere = false, allowedAt = 5_000)
        assertTrue(standing.allow(old)); assertTrue(standing.wait(magnet))
        assertTrue(standing.give(magnet, old, grant()))
        assertTrue(standing.keep(magnet.hash))
        assertEquals(emptyList<LateRouteGrant>(), grants.read())
        assertFalse("kept while its details were being read", standing.give(magnet, old, grant()))

        assertTrue(standing.wait(magnet))
        val later = old.copy(removeHere = true, allowedAt = 5_001)
        assertTrue(standing.allow(later))
        assertFalse("allowed again only for later magnets", StandingRoutes.pending(context, targetId))
        assertFalse("the earlier permission is gone", standing.give(magnet, old, grant()))
        assertEquals(emptyList<LateRouteGrant>(), grants.read())

        val sent = grant("e".repeat(40)); val own = grant("f".repeat(40), given = false); val other = grant("1".repeat(40), "b".repeat(64))
        for (g in listOf(grant(), sent, own, other)) assertTrue(grants.add(g))
        assertTrue(grants.claim(sent))
        assertTrue(standing.forbid(targetId))
        assertEquals("a sent copy, a single permission and another client stay",
            setOf(sent.hash, own.hash, other.hash), grants.read()?.map { it.hash }?.toSet())
        assertEquals(LateRouteGrant.State.SENT, grants.read()?.single { it.hash == sent.hash }?.state)
        assertEquals(emptyList<StandingMagnet>(), standing.read()?.magnets)
        assertTrue(standing.reset())
    }

    @Test fun standingWithdrawalReviewsEachWaitingGrantOnceAndSkipsAnUnchangedWrite() {
        val store = LateRouteGrantStore(context)
        val target = LateRouteGrants.grant("b".repeat(40), "/downloads", 1_000, targetId, "account",
            "/media", 1, "music", standing = true)
        val other = target.copy(id = "other", hash = "c".repeat(40))
        assertTrue(store.add(target))
        assertTrue(store.add(other))
        val reviewed = mutableListOf<LateRouteGrant>()
        assertTrue(store.withdrawStanding { reviewed += it; it == target })
        assertEquals(listOf(target, other), reviewed)
        assertEquals(listOf(other), store.read())
        val revision = LateRouteGrantStore.revision.value
        assertTrue(store.withdrawStanding { it == target })
        assertEquals(revision, LateRouteGrantStore.revision.value)
    }

    @Test fun aRevokedStandingPermissionCannotClaimACopyAfterWithdrawalStorageFails() {
        val backing = context.getSharedPreferences("chunks_late_routes_v1", Context.MODE_PRIVATE)
        var fail = false
        val preferences = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val editor = backing.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean = editor.commit() && !fail
                }
            }
        }
        val wrapped = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "chunks_late_routes_v1") preferences else super.getSharedPreferences(name, mode)
        }
        val standing = StandingRouteStore(wrapped)
        assertTrue(standing.reset())
        val grants = LateRouteGrantStore(wrapped)
        val route = StandingRoute(targetId, "account", "/media", 1, false, allowedAt = 2_000)
        assertTrue(standing.allow(route))
        val magnet = StandingMagnet("a".repeat(40), "/downloads", 1_000, 3_000)
        val grant = LateRouteGrants.grant(magnet.hash, magnet.place, magnet.addedAt, targetId, "account",
            "/media", 1, "music", now = 4_000, standing = true)
        assertTrue(standing.wait(magnet))
        assertTrue(standing.give(magnet, route, grant))
        fail = true
        assertFalse(standing.claim(grant, grants, 5_000))
        val reopened = LateRouteGrantStore(wrapped)
        assertEquals(listOf(grant), reopened.read())
        assertFalse(standing.forbid(targetId))
        assertEquals(emptyList<StandingRoute>(), standing.read()?.routes)
        assertEquals(listOf(grant), reopened.read())
        fail = false
        assertFalse(standing.claim(grant, reopened, 6_000))
        assertEquals(LateRouteGrant.State.ENDED, reopened.read()?.single()?.state)
    }

    @Test fun aWaitingMagnetCanBeKeptFromOptions() {
        policies()
        val now = (SmartRoutingPolicyStore(context).read() as SmartRoutingPolicyStore.Read.Ready).revision
        val standing = StandingRouteStore(context)
        assertTrue(standing.reset())
        val at = System.currentTimeMillis()
        assertTrue(standing.allow(StandingRoute(targetId, "account", "/media", now, removeHere = true, allowedAt = at)))
        assertTrue(standing.wait(StandingMagnet("d".repeat(40), "/downloads", 1_000, at)))
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column { StandingRouteList(mapOf(targetId to "Studio"), now) } } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Keep dddddddd… only here").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Keep dddddddd… only here").performClick()
        rule.waitUntil(5_000) { standing.read()?.magnets?.isEmpty() == true }
        assertEquals("the permission itself stays", 1, standing.read()?.routes?.size)
        assertTrue(standing.reset())
    }

    @Test fun smartRoutingShowsAStandingPermissionThatRestsAfterARuleChange() {
        policies()
        val policies = SmartRoutingPolicyStore(context)
        val now = (policies.read() as SmartRoutingPolicyStore.Read.Ready).revision
        val standing = StandingRouteStore(context)
        assertTrue(standing.reset())
        assertTrue(standing.allow(StandingRoute(targetId, "account", "/media", now - 1, removeHere = true)))
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column { StandingRouteList(mapOf(targetId to "Studio"), now) } } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Paused: the rules changed", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Allow Studio with the current rules").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Paused: the rules changed", substring = true).fetchSemanticsNodes().isEmpty() }
        assertEquals(now, standing.read()?.routes?.single()?.policyRevision)
        rule.onNodeWithText("Stop copying later magnets to Studio").performClick()
        rule.waitUntil(5_000) { standing.read()?.routes?.isEmpty() == true }
    }

    @Test fun anythingThatChangedEndsThePermissionBeforeAnythingIsSent() = runBlocking {
        val source = device("source")
        val policies = policies()
        val revision = (policies.read() as SmartRoutingPolicyStore.Read.Ready).revision
        val store = LateRouteGrantStore(context)
        val hash = (source.engine.addStopped(song(), source.place) as LocalAddResult.AddedStopped).status.infoHash
        val row = requireNotNull(source.engine.status(hash))
        val now = System.currentTimeMillis()
        val good = LateRouteGrants.grant(hash, row.savePath, requireNotNull(row.addedAtEpochMillis), targetId, "account", "/media", revision, "music", now)
        val move = ProtocolMoveTarget(targetId, "Studio", "scope") { error("nothing may open the client") }
        for ((wanted, changed) in listOf(
            LateRouteGrant.State.ENDED to good.copy(targetBinding = "another account"),
            LateRouteGrant.State.ENDED to good.copy(policyRevision = revision + 1),
            LateRouteGrant.State.ENDED to good.copy(ruleId = "gone"),
            LateRouteGrant.State.ENDED to good.copy(place = "/elsewhere"),
            LateRouteGrant.State.ENDED to good.copy(addedAt = good.addedAt + 1_000),
            LateRouteGrant.State.EXPIRED to good.copy(grantedAt = now - 2_000, expiresAt = now - 1_000))) {
            assertTrue(store.add(changed))
            assertEquals(0, LateRouteGrants.tick(context, move, "account", { true }, { true }, engine = { source.engine },
                source = { error("nothing may read the source job") }, store = store, policies = policies,
                receipts = ProtocolOperationReceiptOwner()))
            assertEquals(wanted, store.read()?.single()?.state)
            assertTrue(store.remove(changed.id))
        }
    }

    @Test fun aClaimedOrUnreadablePermissionNeverActsAndIsNotReplaced() {
        val store = LateRouteGrantStore(context)
        val grant = LateRouteGrants.grant("b".repeat(40), "/downloads", 1_000, targetId, "account", "/media", 1, "music")
        assertTrue(store.add(grant))
        assertTrue(store.claim(grant))
        assertFalse("claimed once", store.claim(grant))
        assertFalse(store.add(grant.copy(id = "again")))
        assertEquals(LateRouteGrant.State.SENT, LateRouteGrantStore(context).read()?.single()?.state)
        context.getSharedPreferences("chunks_late_routes_v1", Context.MODE_PRIVATE).edit().putString("grants", "[{}]").commit()
        assertNull(store.read())
        assertFalse(store.add(grant))
    }

    @Test fun afterAddOnlyASavedClientThatARuleNamesIsOfferedAndThePermissionIsSaved() {
        val here = device("here")
        val target = device("target")
        policies()
        val hash = "d".repeat(40)
        val row = (here.engine.addMagnet("magnet:?xt=urn:btih:$hash&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce", here.place)
            as LocalAddResult.FetchingMetadata).status
        val holder = LocalEngineHolder::class.java.getDeclaredField("engine").apply { isAccessible = true }
        val before = holder.get(LocalEngineHolder)
        holder.set(LocalEngineHolder, here.engine)
        try {
            fun move(id: String, label: String) = ProtocolMoveTarget(id, label, "scope") { target.ops }
            rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column {
                LateRouteAfterAdd(row, listOf(move(targetId, "Studio"), move("b".repeat(64), "No rule"), move("not saved", "Guest")), true) { _, id ->
                    TimedSwitchTarget(id, "account").takeIf { id != "not saved" }
                }
            } } }
            val offer = "Copy this job to Studio when its details arrive…"
            rule.waitUntil(10_000) { rule.onAllNodesWithText(offer).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, rule.onAllNodesWithText("Copy this job to", substring = true).fetchSemanticsNodes().size)
            assertNull("nothing is allowed yet", LateRouteGrantStore(context).read()?.firstOrNull())
            rule.onNodeWithText(offer).performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithText("Allow for 7 days and leave this view").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("a permission that needs the view open is not offered here", 0,
                rule.onAllNodesWithText("Allow one stopped copy to Studio").fetchSemanticsNodes().size)
            assertTrue(StandingRouteStore(context).reset())
            rule.onNodeWithText("Also do this for later magnets").performClick()
            rule.onNodeWithText("Allow for 7 days and leave this view").performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithText("Cancel automatic copy to Studio").fetchSemanticsNodes().isNotEmpty() }
            val grant = requireNotNull(LateRouteGrantStore(context).read()).single()
            assertEquals(listOf(hash, targetId, "account", target.place.path, "music"),
                listOf(grant.hash, grant.targetId, grant.targetBinding, grant.directory, grant.ruleId))
            val allowed = requireNotNull(StandingRouteStore(context).read()).routes.single()
            assertEquals(StandingRoute(targetId, "account", target.place.path, grant.policyRevision, removeHere = false, allowed.allowedAt), allowed)
        } finally { holder.set(LocalEngineHolder, before) }
    }

    @Test fun smartRoutingListsAndCancelsAWaitingPermission() {
        val store = LateRouteGrantStore(context)
        assertTrue(store.add(LateRouteGrants.grant("c".repeat(40), "/downloads", 1_000, targetId, "account", "/media", 1, "music")))
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column { LateRouteGrantList(mapOf(targetId to "Studio")) } } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Magnet cccccccc…").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Cancel automatic copy to Studio").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Magnet cccccccc…").fetchSemanticsNodes().isEmpty() }
        assertEquals(emptyList<LateRouteGrant>(), store.read())
    }
}
