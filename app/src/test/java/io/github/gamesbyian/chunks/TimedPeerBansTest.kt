package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** O075: only a ban Chunks made and confirmed gets an end, and the end is one exact, read-back change. */
@RunWith(RobolectricTestRunner::class)
class TimedPeerBansTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val address = "203.0.113.9"
    private val other = "198.51.100.4"
    private val store = TimedPeerBans.Store(context)
    private val profile = saved("https://seedbox.example/", "user", "pass")
    private val target = requireNotNull(TimedSwitchTarget.of(profile))
    private var now = 1_000_000L

    private fun saved(url: String, user: String, pass: String) = RememberedRemoteProtocolProfiles.Profile(
        RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, url, user, null).value,
        RemoteBackendKind.QBITTORRENT, "Seedbox", RemoteCredentials(url, user, pass), null, 1000L)

    @Before fun clear() { store.reset(); TemporarySpeedMode.Store(context).reset() }

    private fun pass(client: TorrentClient, profiles: List<RememberedRemoteProtocolProfiles.Profile> = listOf(profile),
                     locked: Boolean = false) = runBlocking {
        TemporarySpeedMode.runOnce(context, profiles = { profiles }, clientFor = { client }, locked = { locked }, now = { now })
    }

    private fun ban(client: TorrentClient, span: Long = 1000) = runBlocking {
        TimedPeerBans.ban(context, client, target, address, span, "Seedbox", now)
    }

    @Test fun aTimedJournalReusesAnExactDecodeAndRejectsStaleOrCorruptStorage() {
        val saved = TimedPeerBans.Ban(target.profileId, target.binding, address, now)
        assertTrue(store.put(saved))
        val snapshot = requireNotNull(store.bansOrNull())
        val reopened = TimedPeerBans.Store(context)
        assertSame(snapshot, reopened.bansOrNull())

        val raw = context.getSharedPreferences("chunks_timed_peer_bans_v1", android.content.Context.MODE_PRIVATE)
        val prior = raw.getString("bans", null)
        assertTrue(raw.edit().putString("bans", "[]").commit())
        assertEquals(emptyList<TimedPeerBans.Ban>(), reopened.bansOrNull())
        assertFalse(reopened.finish(saved, now, "Stale result"))
        assertTrue(reopened.results().isEmpty())

        assertTrue(raw.edit().putString("bans", "{").commit())
        assertNull(reopened.bansOrNull())
        assertFalse(reopened.put(saved))
        assertTrue(raw.edit().putString("bans", prior).commit())
        assertEquals(listOf(saved), reopened.bansOrNull())
    }

    @Test fun theBanEndsOnceWhenDueAndLeavesOtherBans() {
        val client = RemotePeerBansTest.BanClient(setOf(other))
        assertEquals("Seedbox now bans $address.", ban(client))
        assertNotNull(context.getSystemService(android.app.job.JobScheduler::class.java).getPendingJob(TemporarySpeedMode.JOB_ID))
        pass(client)
        assertEquals("Not due yet", setOf(other, address), client.bans)
        now += 1000
        pass(client, locked = true)
        assertEquals("A locked client is left for later", 1, client.writes)
        now += TemporarySpeedMode.RETRY_MS
        pass(client)
        assertEquals(setOf(other), client.bans)
        assertEquals("The ban ended.", store.results().single().text)
        assertTrue(store.bansOrNull()!!.isEmpty())
        pass(client)
        assertEquals(2, client.writes)
        TemporarySpeedMode.sync(context)
        assertNull(context.getSystemService(android.app.job.JobScheduler::class.java).getPendingJob(TemporarySpeedMode.JOB_ID))
    }

    @Test fun aBanChunksDidNotMakeOrConfirmGetsNoEnd() {
        val already = RemotePeerBansTest.BanClient(setOf(address))
        assertTrue(ban(already).contains("already bans"))
        assertEquals(0, already.writes)
        val lost = RemotePeerBansTest.BanClient().apply { loseReply = true; applyBan = false }
        assertTrue(ban(lost).endsWith("No end was set."))
        val unreadable = RemotePeerBansTest.BanClient().apply { readFails = true }
        assertTrue(ban(unreadable).contains("nothing was changed"))
        assertEquals(0, unreadable.writes)
        assertTrue(store.bansOrNull()!!.isEmpty())
    }

    @Test fun aLostReplyIsSettledByAReadAndNeverSentTwice() {
        val client = object : RemotePeerBansTest.BanClient() {
            override suspend fun unbanPeerAddress(address: String) {
                writes++
                throw io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException("lost")
            }
        }
        ban(client)
        now += 1000
        pass(client)
        assertTrue(store.bansOrNull()!!.single().sent)
        now += TemporarySpeedMode.RETRY_MS
        pass(client)
        assertEquals("one ban, one unban", 2, client.writes)
        assertTrue(store.results().single().text.contains("still banned"))
    }

    @Test fun someoneElsesUnbanAnUnreadableListAndAnotherAccountChangeNothing() {
        val client = RemotePeerBansTest.BanClient()
        ban(client)
        now += 1000
        client.readFails = true
        pass(client)
        assertEquals("An unreadable list waits", 1, store.bansOrNull()!!.size)
        now += TemporarySpeedMode.RETRY_MS
        client.readFails = false
        client.bans.clear()
        pass(client)
        assertEquals("It was already unbanned.", store.results().single().text)
        ban(client)
        now += 1000
        pass(client, listOf(profile.copy(credentials = RemoteCredentials("https://seedbox.example/", "other", "pass"))))
        assertTrue(store.results().single().text.startsWith("This client changed"))
        assertEquals(setOf(address), client.bans)
    }

    /** qBittorrent from CHUNKS_INTEROP_QBITTORRENT_URL/USER/PASS. */
    @Test fun liveQBittorrentLiftsOnlyTheTimedBan(): Unit = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        assumeTrue(url.isNotEmpty())
        val live = saved(url, System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty(),
            System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty())
        val client = QBittorrentClient(live.credentials)
        val before = client.bannedPeerAddresses()
        assertTrue(address !in before && other !in before)
        try {
            assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.ban(client, other))
            val said = TimedPeerBans.ban(context, client, requireNotNull(TimedSwitchTarget.of(live)), address, 1000, "qBittorrent", now)
            assertEquals("qBittorrent now bans $address.", said)
            now += 1000
            TemporarySpeedMode.runOnce(context, profiles = { listOf(live) }, locked = { false }, now = { now })
            assertEquals("The ban ended.", store.results().single().text)
            assertEquals(before + other, client.bannedPeerAddresses())
            println("CHUNKS_TIMED_BAN: qBittorrent ended=true bystander_kept=true")
        } finally {
            client.bannedPeerAddresses().filter { it == address || it == other }.forEach { client.unbanPeerAddress(it) }
        }
    }
}
