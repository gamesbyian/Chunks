package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.RemoteStallWatch.State
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O035/O044 on a remote client: consented, evidence-based, spent before sending and spaced out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class RemoteStallRecoveryTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val receipts = ProtocolOperationReceiptOwner()
    private val rows = mutableListOf<List<Any>>()
    private var now = 1_000_000L

    private class Client(val hash: String, var state: ClientRunState = ClientRunState.DOWNLOADING, var done: Long? = 40,
                         var rate: Long = 0, val reply: () -> Unit = {}) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        override val supportsAnnounce = true
        var asked = 0
        var stops = 0
        var reads = 0
        var present = true
        var duplicate = false
        var failed = false
        var starts = 0
        var staysBroken = false
        private fun row() = ClientTorrent(hash, "One", state, done?.let { 100L }, done, rate, 0L, "/fixture", stoppedByError = failed)
        override suspend fun torrent(hash: String) = row().takeIf { present }
        override suspend fun torrents(): List<ClientTorrent> {
            reads++
            return if (!present) emptyList() else List(if (duplicate) 2 else 1) { row() }
        }
        override suspend fun reannounce(hash: String) { asked++; reply() }
        override suspend fun setStarted(hash: String, started: Boolean) {
            if (started) { starts++; reply(); if (!staysBroken) { failed = false; state = ClientRunState.DOWNLOADING } }
            else { stops++; reply(); state = ClientRunState.STOPPED }
        }
        override suspend fun session() = ClientSessionInfo(kind, "5", "/fixture", setOf(ClientCapability.START_STOP))
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    @After fun clear() { TransferActionLog.sink = null }

    private fun arm(client: Client, action: RemoteStallAction) = RemoteStallStore(context).also {
        assertTrue(it.arm(RemoteStallWatch("client", "account", client.hash, action), now))
    }

    /** The policy loop's own pace. */
    private suspend fun run(client: Client, minutes: Int, owner: Boolean = true, binding: String = "account") = repeat(minutes * 2) {
        now += 30_000
        RemoteStallRecovery.tick(context, "client", binding, { owner }, receipts = receipts, elapsed = { now }, clock = { now }) {
            ClientOperations(client, readbackAttempts = 1, readbackDelayMillis = 0)
        }
    }

    @Test fun asksTrackersOnlyAfterTenMinutesWithoutProgressThenWaitsLongerAndStops() = runBlocking {
        TransferActionLog.sink = object : TransferActionLog.Sink {
            override fun requested(environment: String, identity: String, kind: TransferActionKind,
                                   origin: TransferActionOrigin): Long { rows += listOf(environment, kind, origin); return 7 }
            override fun settled(id: Long, result: TransferActionResult) { rows += listOf(id, result) }
        }
        val client = Client("a1".repeat(20))
        val store = arm(client, RemoteStallAction.ANNOUNCE)
        run(client, 9)
        client.done = 41
        run(client, 10)
        assertEquals("progress restarts the window", 0, client.asked)
        run(client, 1)
        assertEquals(1, client.asked)
        assertEquals(listOf(listOf("client", TransferActionKind.ANNOUNCE, TransferActionOrigin.STALL),
            listOf(7L, TransferActionResult.ACCEPTED)), rows)
        run(client, 19)
        assertEquals("cooldown after the first run", 1, client.asked)
        run(client, 2)
        assertEquals(2, client.asked)
        run(client, 38)
        assertEquals("the second wait is twice as long", 2, client.asked)
        run(client, 3)
        assertEquals(3, client.asked)
        run(client, 200)
        assertEquals("the consent is used up", 3, client.asked)
        assertEquals(State.DONE, store.read()?.single()?.state)
        assertFalse("re-arming cannot skip the wait", store.arm(RemoteStallWatch("client", "account", client.hash,
            RemoteStallAction.ANNOUNCE), requireNotNull(store.read()?.single()).actedAt + 60_000))
    }

    @Test fun stopsOnceAndConfirmsIt() = runBlocking {
        val client = Client("a2".repeat(20))
        val store = arm(client, RemoteStallAction.STOP)
        run(client, 30)
        assertEquals(1, client.stops)
        assertEquals(State.DONE, store.read()?.single()?.state)
    }

    @Test fun startsAgainOnlyAfterAnErrorAndNeverAfterAStop() = runBlocking {
        val client = Client("c1".repeat(20))
        val store = arm(client, RemoteStallAction.RESTART)
        run(client, 30)
        assertEquals("a stall is not an error", 0, client.starts)
        client.state = ClientRunState.STOPPED
        run(client, 60)
        assertEquals("someone stopped it", 0, client.starts)
        client.state = ClientRunState.ERROR
        run(client, 60)
        assertEquals("missing files are not an error to retry", 0, client.starts)
        client.failed = true
        run(client, 9)
        assertEquals(0, client.starts)
        run(client, 2)
        assertEquals(1, client.starts)
        assertEquals(State.WATCHING, store.read()?.single()?.state)
        assertEquals(0, client.stops)
    }

    @Test fun anErrorThatReturnsIsTriedThreeTimesWithLongerWaits() = runBlocking {
        val client = Client("c2".repeat(20), state = ClientRunState.ERROR).apply { failed = true; staysBroken = true }
        val store = arm(client, RemoteStallAction.RESTART)
        run(client, 11)
        assertEquals(1, client.starts)
        run(client, 18)
        assertEquals(1, client.starts)
        run(client, 3)
        assertEquals(2, client.starts)
        run(client, 37)
        assertEquals(2, client.starts)
        run(client, 200)
        assertEquals(3, client.starts)
        assertEquals(State.DONE, store.read()?.single()?.state)
    }

    @Test fun aFailedDownloadOffersOnlyStartAgain() {
        val client = Client("c3".repeat(20), state = ClientRunState.ERROR).apply { failed = true }
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column {
            RemoteStallControl(client.hash, "Studio", "studio", false, true, client, { true }, unfinished = true) { TimedSwitchTarget("studio", "account") }
        } } }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$REMOTE_STALL_TAG.RESTART").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodesWithTag("$REMOTE_STALL_TAG.STOP").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText("Watch this download").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Watching for an error.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(RemoteStallAction.RESTART, RemoteStallStore(context).find("studio", client.hash)?.action)
    }

    @Test fun aLostReplySpendsTheRunAndIsNeverSentAgain() = runBlocking {
        for ((hash, action) in listOf("a3" to RemoteStallAction.ANNOUNCE, "a4" to RemoteStallAction.STOP)) {
            val client = Client(hash.repeat(20)) { throw java.io.IOException("gone") }
            val store = arm(client, action)
            run(client, 120)
            assertEquals(1, client.asked + client.stops)
            assertEquals(State.UNCONFIRMED, store.find("client", client.hash)?.state)
        }
    }

    @Test fun aRunThatWasBeingSentWhenTheAppStoppedIsNotRepeated() = runBlocking {
        val client = Client("a5".repeat(20))
        val store = arm(client, RemoteStallAction.STOP)
        val watch = requireNotNull(store.read()?.single())
        assertTrue(store.replace(watch, watch.copy(runs = 1, actedAt = now, state = State.SENDING)))
        run(client, 120)
        assertEquals(0, client.stops)
        assertEquals("nothing left to watch, so nothing is read", 0, client.reads)
    }

    @Test fun nothingIsSentWithoutProofOfAStall() = runBlocking {
        val busy = Client("a6".repeat(20), rate = 1)
        val queued = Client("a7".repeat(20), state = ClientRunState.QUEUED)
        val unknown = Client("a8".repeat(20), done = null)
        for (client in listOf(busy, queued, unknown)) {
            arm(client, RemoteStallAction.STOP)
            run(client, 30)
            assertEquals(0, client.stops)
            RemoteStallStore(context).run { read()?.forEach { forget(it) } }
        }
        // Reads too far apart prove nothing about the time between them.
        val sparse = Client("a9".repeat(20))
        arm(sparse, RemoteStallAction.STOP)
        repeat(20) { now += 5 * 60_000; run(sparse, 1) }
        assertEquals(0, sparse.stops)
        run(sparse, 30, owner = false)
        assertEquals("another owner reads and sends nothing", 0, sparse.stops)
    }

    @Test fun rearmingTheSameWatchNeedsFreshForegroundAndBackgroundEvidence() = runBlocking {
        val client = Client("d7".repeat(20))
        val store = RemoteStallStore(context)
        val newWatch = RemoteStallWatch("client", "account", client.hash, RemoteStallAction.STOP, background = true)
        assertTrue(store.arm(newWatch, now))
        val first = requireNotNull(store.find("client", client.hash))
        run(client, 9)
        val sample = requireNotNull(RemoteStallRecovery.evidence(first))
        store.keepBackgroundEvidence(first, sample)
        assertEquals(sample, store.backgroundEvidence(first))
        assertTrue(store.cancel(first))
        assertTrue(store.arm(newWatch, now))
        val second = requireNotNull(store.find("client", client.hash))
        assertNotEquals(first.consent, second.consent)
        assertNull(RemoteStallRecovery.evidence(second))
        assertNull(store.backgroundEvidence(second))
        run(client, 2)
        assertEquals(0, client.stops)
    }

    @Test fun duplicateInventoryRowsCannotSupplyAStallWindow() = runBlocking {
        val client = Client("d8".repeat(20))
        val store = arm(client, RemoteStallAction.STOP)
        run(client, 9)
        client.duplicate = true
        run(client, 2)
        assertEquals(0, client.stops)
        assertEquals(State.WATCHING, store.find("client", client.hash)?.state)
        client.duplicate = false
        run(client, 2)
        assertEquals(0, client.stops)
    }

    @Test fun backgroundChecksCompareWhatThePreviousCheckSavedAndOnlyForAWatchAllowedThere() = runBlocking {
        val client = Client("e1".repeat(20))
        val store = RemoteStallStore(context)
        suspend fun check(minutesLater: Int) {
            now += minutesLater * 60_000L
            RemoteStallRecovery.tick(context, "client", "account", { true }, receipts = receipts, elapsed = { now },
                clock = { now }, background = true) { ClientOperations(client, readbackAttempts = 1, readbackDelayMillis = 0) }
        }
        val watch = RemoteStallWatch("client", "account", client.hash, RemoteStallAction.ANNOUNCE)
        assertTrue(store.arm(watch, now))
        check(0); check(30)
        assertEquals("not allowed in the background", 0, client.reads)
        val saved = requireNotNull(store.find("client", client.hash))
        assertTrue(store.replace(saved, saved.copy(background = true)))
        check(0)
        assertEquals("one check proves nothing", 0, client.asked)
        client.done = 50
        check(30)
        assertEquals("it received something", 0, client.asked)
        check(5)
        assertEquals("too soon after it", 0, client.asked)
        check(150)
        assertEquals("too long without a check", 0, client.asked)
        check(30)
        assertEquals(1, client.asked)
        assertEquals(1, store.read()?.single()?.runs)
        assertNull(store.backgroundEvidence(store.read()!!.single()))
        check(10)
        assertEquals("still waiting", 1, client.asked)
        check(30)
        assertEquals(2, client.asked)
    }

    @Test fun aBackgroundCheckActsOnlyWhileAutomationIsAllowedForThatClient() = runBlocking {
        val endpoint = "https://seedbox.example/"
        val backend = io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT
        val profile = RememberedRemoteProtocolProfiles.Profile(
            io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(backend, endpoint, "user", null).value,
            backend, "Seedbox", RemoteCredentials(endpoint, "user", "pass"), null, 1000L)
        val binding = io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(profile)
        val client = Client("e2".repeat(20))
        val stalls = RemoteStallStore(context)
        assertTrue(stalls.arm(RemoteStallWatch(profile.id, binding, client.hash, RemoteStallAction.ANNOUNCE, background = true), 1))
        val monitor = RemoteBackgroundMonitor.Store(context)
        assertTrue(monitor.set(profile.id, binding))
        suspend fun check() {
            RemoteBackgroundMonitor.runOnce(context, profiles = { listOf(profile) }, clientFor = { client }, locked = { false },
                shown = { false }, notify = {})
        }
        check()
        assertNull("automation is off", stalls.backgroundEvidence(stalls.read()!!.single()))
        assertTrue(monitor.setAutomation(profile.id, true))
        check()
        val watch = stalls.read()!!.single()
        val seen = requireNotNull(stalls.backgroundEvidence(watch))
        assertEquals(0, client.asked)
        // Half an hour passes.
        stalls.keepBackgroundEvidence(watch, seen.copy(since = seen.since - 1_800_000, last = seen.last - 1_800_000))
        check()
        assertEquals(1, client.asked)
        assertEquals(1, stalls.read()!!.single().runs)
    }

    @Test fun aMagnetWithoutMetadataAsksTrackersButIsNotStopped() = runBlocking {
        val magnet = Client("b1".repeat(20), state = ClientRunState.METADATA, done = null)
        arm(magnet, RemoteStallAction.ANNOUNCE)
        run(magnet, 11)
        assertEquals(1, magnet.asked)
        val other = Client("b2".repeat(20), state = ClientRunState.METADATA, done = null)
        RemoteStallStore(context).run { read()?.forEach { forget(it) } }
        arm(other, RemoteStallAction.STOP)
        run(other, 30)
        assertEquals(0, other.stops)
    }

    @Test fun theConsentEndsWithTheJobTheDownloadOrTheAccount() = runBlocking {
        val gone = Client("b3".repeat(20)).apply { present = false }
        val finished = Client("b4".repeat(20), state = ClientRunState.SEEDING, done = 100)
        val moved = Client("b5".repeat(20))
        for (client in listOf(gone, finished, moved)) {
            val store = arm(client, RemoteStallAction.STOP)
            run(client, 1, binding = if (client === moved) "another account" else "account")
            assertNull(store.find("client", client.hash))
            assertEquals(0, client.stops)
        }
    }

    @Test fun detailsOffersItOnlyForASavedClientAndCanStopWatching() {
        val client = Client("b6".repeat(20))
        val id = "studio"
        val saved = androidx.compose.runtime.mutableStateOf(false)
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column {
            RemoteStallControl(client.hash, "Studio", if (saved.value) id else "not saved", true, true, client, { true }) {
                TimedSwitchTarget(id, "account").takeIf { saved.value }
            }
        } } }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(REMOTE_STALL_TAG).fetchSemanticsNodes().isEmpty())
        rule.runOnIdle { saved.value = true }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(REMOTE_STALL_TAG).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("$REMOTE_STALL_TAG.STOP").performClick()
        rule.onNodeWithTag("$REMOTE_STALL_TAG.background").performClick()
        // Allowing it here is not enough while this client's background automation is off.
        rule.onNodeWithText("turn it on in Connections first", substring = true).assertExists()
        rule.onNodeWithText("Watch this download").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Stop watching").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(RemoteStallAction.STOP, RemoteStallStore(context).find(id, client.hash)?.action)
        assertEquals(true, RemoteStallStore(context).find(id, client.hash)?.background)
        rule.onNodeWithText("Stop watching").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Watch this download").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<RemoteStallWatch>(), RemoteStallStore(context).read())
    }

    /** rTorrent lists a paused or hashing job as started, so the exact read has to rule those out first. */
    @Test fun rTorrentNeedsAnActiveJobThatIsNotHashing() = runBlocking {
        FakeRTorrent().use { server ->
            val remote = RTorrentRemote(RemoteCredentials(server.endpoint, "", ""))
            val id = requireNotNull(RTorrentStallClient.idOf(remote))
            val hash = "b1".repeat(20)
            server.seed(hash, "One", started = true)
            val store = RemoteStallStore(context)
            assertTrue(store.arm(RemoteStallWatch(id, id, hash, RemoteStallAction.STOP), now))
            suspend fun pass(minutes: Int) = (0 until minutes * 2).count {
                now += 30_000
                RemoteStallRecovery.tick(context, id, id, { true }, elapsed = { now }, clock = { now }, reserve = { AutoCloseable { } }) {
                    ClientOperations(RTorrentStallClient(remote), readbackAttempts = 1, readbackDelayMillis = 0)
                }
            }
            server.hashing = true
            assertEquals(0, pass(12))
            server.hashing = false
            server.activationBlocked = true
            assertEquals(0, pass(12))
            assertFalse("d.stop" in server.methods)
            server.activationBlocked = false
            assertEquals("one pass reports the write", 1, pass(12))
            assertEquals(State.DONE, store.find(id, hash)?.state)
            assertFalse(server.jobs.getValue(hash).started)
        }
    }

    @Test fun rTorrentStartsAgainAfterAFileCheckThatCouldNotFinish() = runBlocking {
        FakeRTorrent().use { server ->
            val remote = RTorrentRemote(RemoteCredentials(server.endpoint, "", ""))
            val id = requireNotNull(RTorrentStallClient.idOf(remote))
            val hash = "b2".repeat(20)
            server.seed(hash, "One", started = true)
            server.activationBlocked = true
            val store = RemoteStallStore(context)
            assertTrue(store.arm(RemoteStallWatch(id, id, hash, RemoteStallAction.RESTART), now))
            suspend fun pass(minutes: Int) = (0 until minutes * 2).count {
                now += 30_000
                RemoteStallRecovery.tick(context, id, id, { true }, elapsed = { now }, clock = { now }, reserve = { AutoCloseable { } }) {
                    ClientOperations(RTorrentStallClient(remote), readbackAttempts = 1, readbackDelayMillis = 0)
                }
            }
            assertEquals(0, pass(9))
            assertEquals(1, pass(2))
            assertTrue("d.start" in server.methods)
            assertEquals("it failed again, which spends one run", State.WATCHING, store.find(id, hash)?.state)
            assertEquals(1, store.find(id, hash)?.runs)
            server.activationBlocked = false
            assertEquals("a healthy transfer is left alone", 0, pass(60))
        }
    }

    @Test fun rTorrentMagnetsAreAskedForPeersButNeverStopped() = runBlocking {
        FakeRTorrent(metadataPending = true).use { server ->
            val client = RTorrentStallClient(RTorrentRemote(RemoteCredentials(server.endpoint, "", "")))
            val hash = "b2".repeat(20)
            server.seed(hash, "Magnet", started = true)
            assertEquals(ClientRunState.METADATA, client.torrent(hash)?.runState)
            assertEquals(client.torrents().single().copy(downloadDirectory = null), client.torrent(hash)?.copy(downloadDirectory = null))
        }
    }
}
