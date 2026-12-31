package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientSpeedModeEditor
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TemporarySpeedModeTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val profile = RememberedRemoteProtocolProfiles.Profile(
        io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, "https://seedbox.example/", "user", null).value,
        RemoteBackendKind.QBITTORRENT, "Seedbox", RemoteCredentials("https://seedbox.example/", "user", "pass"), null, 1000L)
    private val on = NativeBandwidth(NativeBandwidth.Limit(true, 1000), NativeBandwidth.Limit(false, 0),
        NativeBandwidth.Alternate(true, 100, 50, zeroIsUnlimited = true), null)

    /** Bandwidth only; [loseReply] applies the switch but loses the answer. */
    private class Client(var value: NativeBandwidth?) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        override val supportsPeerBans = true
        override suspend fun bannedPeerAddresses(): Set<String> = emptySet()
        var writes = 0
        var loseReply = false
        var applyOnLoss = true
        var down = false
        var reads = 0
        override suspend fun nativeBandwidth(): NativeBandwidth? {
            reads++
            if (down) throw IOException("down")
            return value
        }
        override suspend fun setAlternativeLimitsActive(reviewed: NativeBandwidth, active: Boolean) {
            writes++
            if (!loseReply || applyOnLoss) value = value?.copy(alternate = value?.alternate?.copy(enabled = active))
            if (loseReply) throw IOException("reset")
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = emptyList<ClientTorrent>()
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: io.github.gamesbyian.chunks.rpc.ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private lateinit var store: TemporarySpeedMode.Store
    private var now = 1_000_000L

    @Before fun setUp() {
        store = TemporarySpeedMode.Store(context)
        assertTrue(store.reset())
    }

    private fun override(at: Long = now) = TemporarySpeedMode.Override(profile.id, CompletionHandoff.clientBinding(profile), at, on)

    private fun revert(client: Client, owner: () -> Boolean = { true }) = runBlocking {
        TemporarySpeedMode.revert(store, store.overridesOrNull()!!.single(), now, owner, client)
    }

    @Test fun itSwitchesBackOnlyWhenDueAndUnchanged() {
        val client = Client(on)
        assertTrue(store.put(override(at = now + 10)))
        assertEquals(override(at = now + 10), store.overridesOrNull()!!.single())
        assertFalse(revert(client))
        assertEquals(0, client.writes)
        now += 10
        // A stop before sending leaves it for later.
        assertFalse(revert(client) { false })
        assertEquals(now + TemporarySpeedMode.RETRY_MS, store.overridesOrNull()!!.single().nextTryMillis)
        now += TemporarySpeedMode.RETRY_MS
        assertTrue(revert(client))
        assertEquals(1, client.writes)
        assertEquals("One exact pre-write read and an independent readback", 2, client.reads)
        assertEquals(false, client.value!!.alternate!!.enabled)
        assertTrue(store.overridesOrNull()!!.isEmpty())
        assertEquals("Switched back to normal limits.", store.results().single().text)
    }

    @Test fun aChangedLimitOrModeIsLeftAsItIsAndAReadFailureWaits() {
        val client = Client(on.copy(download = NativeBandwidth.Limit(true, 2000)))
        store.put(override())
        client.down = true
        assertFalse(revert(client))
        assertEquals(now + TemporarySpeedMode.RETRY_MS, store.overridesOrNull()!!.single().nextTryMillis)
        client.down = false
        now += TemporarySpeedMode.RETRY_MS
        assertFalse(revert(client))
        assertEquals(0, client.writes)
        assertTrue(store.results().single().text.startsWith("Limits changed"))
        // Already back on normal limits: nothing is sent.
        val normal = Client(on.copy(alternate = on.alternate!!.copy(enabled = false)))
        store.put(override())
        assertFalse(revert(normal))
        assertEquals(0, normal.writes)
        assertTrue(store.results().single().text.startsWith("Already on normal"))
    }

    @Test fun aLostReplyIsSettledByAReadAndNeverSentTwice() {
        val client = Client(on).apply { loseReply = true; applyOnLoss = false }
        store.put(override())
        assertTrue(revert(client))
        assertTrue(store.overridesOrNull()!!.single().sent)
        now += TemporarySpeedMode.RETRY_MS
        assertFalse(revert(client))
        assertEquals(1, client.writes)
        assertTrue(store.results().single().text.startsWith("Could not confirm"))
        // When the lost switch did take effect, the next read confirms it.
        val took = Client(on).apply { loseReply = true }
        store.put(override())
        assertTrue(revert(took))
        now += TemporarySpeedMode.RETRY_MS
        assertFalse(revert(took))
        assertEquals(1, took.writes)
        assertEquals("Switched back to normal limits.", store.results().single().text)
    }

    @Test fun theBackgroundPassNeedsTheSameSavedClientAndRespectsItsLock() {
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        val client = Client(on)
        var saved = listOf(profile)
        var locked = true
        fun pass() = runBlocking {
            TemporarySpeedMode.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { locked }, now = { now })
        }
        store.put(override())
        assertTrue(TemporarySpeedMode.sync(context))
        assertNotNull(scheduler.getPendingJob(TemporarySpeedMode.JOB_ID))
        pass()
        assertEquals(0, client.writes)
        assertEquals(now + TemporarySpeedMode.RETRY_MS, store.overridesOrNull()!!.single().nextTryMillis)
        locked = false
        now += TemporarySpeedMode.RETRY_MS
        pass()
        assertEquals(1, client.writes)
        // The job reschedules from what is left when it finishes.
        assertTrue(TemporarySpeedMode.sync(context))
        assertNull(scheduler.getPendingJob(TemporarySpeedMode.JOB_ID))
        // Another account at the same saved id, or a forgotten client, is never switched.
        store.put(override())
        saved = listOf(profile.copy(credentials = RemoteCredentials("https://seedbox.example/", "other", "pass")))
        pass()
        assertEquals(1, client.writes)
        assertTrue(store.results().single().text.startsWith("This client changed"))
    }

    @Test fun automaticSettlementReusesOneClientAndRetainsChangesForAnUnreadableRoster() = runBlocking {
        val bans = TimedPeerBans.Store(context)
        assertTrue(bans.reset())
        val saved = override()
        assertTrue(store.put(saved))
        assertTrue(bans.put(TimedPeerBans.Ban(profile.id, saved.binding, "192.0.2.1", now)))
        val client = Client(on)
        var creations = 0
        var roster: List<RememberedRemoteProtocolProfiles.Profile>? = null
        suspend fun pass() = TemporarySpeedMode.runOnce(context, profiles = { roster }, clientFor = {
            creations++
            client
        }, locked = { false }, now = { now })

        pass()
        assertEquals(0, creations)
        assertEquals(saved, store.overridesOrNull()?.single())
        assertEquals(1, bans.bansOrNull()?.size)

        roster = listOf(profile)
        pass()
        assertEquals(1, creations)
        assertEquals(1, client.writes)
        assertTrue(store.overridesOrNull()!!.isEmpty())
        assertTrue(bans.bansOrNull()!!.isEmpty())
    }

    @Test fun anOlderServiceCompletionCannotRetireTheNewSchedulerOwner() {
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        val old = Any()
        val current = Any()
        store.put(override())
        TemporarySpeedMode.startScheduledRun(old)
        TemporarySpeedMode.startScheduledRun(current)
        try {
            assertFalse(TemporarySpeedMode.retireScheduledRun(old))
            assertTrue(TemporarySpeedMode.sync(context))
            assertNull(scheduler.getPendingJob(TemporarySpeedMode.JOB_ID))
        } finally {
            assertTrue(TemporarySpeedMode.retireScheduledRun(current))
        }
        assertTrue(TemporarySpeedMode.sync(context))
        assertNotNull(scheduler.getPendingJob(TemporarySpeedMode.JOB_ID))
    }

    @Test fun jobFollowsEarliestRemoteDeadlineAndIgnoresRtorrentLimits() {
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        val limits = TimedLimits.Store(context)
        val bans = TimedPeerBans.Store(context)
        fun latency() = requireNotNull(scheduler.getPendingJob(TemporarySpeedMode.JOB_ID)).minLatencyMillis
        val start = System.currentTimeMillis()
        val later = start + 300_000L
        val speed = override(later)
        val remote = TimedLimits.Timed(profile.id, speed.binding, BandwidthField.DOWNLOAD,
            BandwidthTarget.Limit(1000), BandwidthTarget.Unlimited, start + 180_000L)
        assertTrue(limits.put(remote.copy(profileId = "rt", binding = "rt", nextTryMillis = start)))
        assertTrue(limits.put(remote))
        assertTrue(store.put(speed))
        assertTrue(bans.put(TimedPeerBans.Ban(profile.id, speed.binding, "192.0.2.1", start)))

        assertTrue(TemporarySpeedMode.sync(context))
        assertEquals(TemporarySpeedMode.MIN_DELAY_MS, latency())
        assertTrue(bans.reset())
        assertTrue(TemporarySpeedMode.sync(context))
        assertTrue(latency() in 120_000L..180_000L)
        assertTrue(limits.forget(profile.id, BandwidthField.DOWNLOAD))
        assertTrue(TemporarySpeedMode.sync(context))
        assertTrue(latency() in 240_000L..300_000L)
        assertTrue(store.reset())
        assertTrue(TemporarySpeedMode.sync(context))
        assertNull(scheduler.getPendingJob(TemporarySpeedMode.JOB_ID))
    }

    /** qBittorrent from CHUNKS_INTEROP_QBITTORRENT_URL/USER/PASS: switches alternative limits on, then back in the background pass. */
    @Test fun liveQBittorrentTimedSwitchReturnsToNormalLimits() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        org.junit.Assume.assumeTrue(url.isNotEmpty())
        val user = System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty()
        val live = RememberedRemoteProtocolProfiles.Profile(
            io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, url, user, null).value,
            RemoteBackendKind.QBITTORRENT, "Live", RemoteCredentials(url, user, System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()),
            null, 1000L)
        val client = io.github.gamesbyian.chunks.rpc.QBittorrentClient(live.credentials)
        val before = requireNotNull(client.nativeBandwidth())
        assertEquals(false, before.alternate?.enabled)
        val switched = ClientSpeedModeEditor(client).apply(before, true)
        assertTrue(switched is SettingEditOutcome.Verified)
        try {
            val observed = (switched as SettingEditOutcome.Verified).observed
            assertTrue(store.put(TemporarySpeedMode.Override(live.id, CompletionHandoff.clientBinding(live), now, observed)))
            TemporarySpeedMode.runOnce(context, profiles = { listOf(live) }, locked = { false }, now = { now })
            println("PROBE timed ${store.results().single().text}")
            assertEquals("Switched back to normal limits.", store.results().single().text)
            assertEquals(before, client.nativeBandwidth())
        } finally {
            if (client.nativeBandwidth()?.alternate?.enabled == true) ClientSpeedModeEditor(client).apply(client.nativeBandwidth()!!, false)
        }
    }
}
