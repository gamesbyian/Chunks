package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RemoteConnectedPeer
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** F04.11 on a remote client: only a fresh banned list proves a change; a lost reply is never retried. */
class RemotePeerBansTest {
    internal open class BanClient(initial: Set<String> = emptySet()) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val bans = initial.toMutableSet()
        var writes = 0
        var applyBan = true
        var loseReply = false
        var refuse = false
        var alsoDrop: String? = null
        var readFails = false
        var peers: List<RemoteConnectedPeer>? = emptyList()
        override val supportsPeerBans get() = true
        override suspend fun connectedPeers(hash: String) = peers
        override suspend fun bannedPeerAddresses(): Set<String> {
            if (readFails) throw java.io.IOException("read failed")
            return bans.toSet()
        }
        override suspend fun banPeerAddress(address: String) {
            writes++
            if (refuse) throw ClientRefusedException("refused")
            if (applyBan) bans += address
            if (loseReply) throw ClientWriteUncertainException("lost")
        }
        override suspend fun unbanPeerAddress(address: String) {
            writes++
            if (refuse) throw ClientRefusedException("refused")
            bans -= address
            alsoDrop?.let { bans -= it }
            if (loseReply) throw ClientWriteUncertainException("lost")
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    @Test fun aBanIsVerifiedOnlyByTheFreshBannedList(): Unit = runBlocking {
        val client = BanClient()
        assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.ban(client, "203.0.113.9"))
        assertEquals(setOf("203.0.113.9"), client.bans)
        val dropped = BanClient().apply { applyBan = false }
        assertTrue("an answered ban missing from the list is not claimed",
            RemotePeerBans.ban(dropped, "203.0.113.9") is RemotePeerBans.Result.NotConfirmed)
    }

    @Test fun aLostReplyIsUncertainUnlessTheListShowsTheBanAndIsNeverRetried(): Unit = runBlocking {
        val lostApplied = BanClient().apply { loseReply = true }
        assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.ban(lostApplied, "203.0.113.9"))
        val lostNotApplied = BanClient().apply { loseReply = true; applyBan = false }
        assertEquals(RemotePeerBans.Result.Uncertain, RemotePeerBans.ban(lostNotApplied, "203.0.113.9"))
        assertEquals("no blind retry", 1, lostNotApplied.writes)
        val unreadable = BanClient().apply { readFails = true }
        assertEquals("an unreadable list after the write proves nothing", RemotePeerBans.Result.Uncertain,
            RemotePeerBans.ban(unreadable, "203.0.113.9"))
    }

    @Test fun onlyOneExactAddressIsEverSent(): Unit = runBlocking {
        val client = BanClient()
        for (bad in listOf("203.0.113.0/24", "203.0.113.*", "example.org", "0.0.0.0", "::", "255.255.255.255",
                "224.0.0.1", "203.0.113", "", " 203.0.113.9 extra")) {
            assertTrue(bad, RemotePeerBans.ban(client, bad) is RemotePeerBans.Result.Refused)
            assertTrue(bad, RemotePeerBans.unban(client, bad) is RemotePeerBans.Result.Refused)
        }
        assertEquals(0, client.writes)
        assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.ban(client, "2001:DB8::5"))
        assertEquals("sent and kept in canonical form", setOf("2001:db8:0:0:0:0:0:5"), client.bans)
    }

    @Test fun anUnbanLiftsOnlyThatAddressAndReportsAnyOtherBanThatDisappeared(): Unit = runBlocking {
        val client = BanClient(setOf("203.0.113.9", "198.51.100.4"))
        assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.unban(client, "203.0.113.9"))
        assertEquals(setOf("198.51.100.4"), client.bans)
        val clobbering = BanClient(setOf("203.0.113.9", "198.51.100.4")).apply { alsoDrop = "198.51.100.4" }
        val r = RemotePeerBans.unban(clobbering, "203.0.113.9")
        assertTrue("$r", r is RemotePeerBans.Result.NotConfirmed && "1 other ban" in r.reason)
        val absent = BanClient(setOf("198.51.100.4"))
        assertEquals("already absent needs no write", RemotePeerBans.Result.Verified, RemotePeerBans.unban(absent, "203.0.113.9"))
        assertEquals(0, absent.writes)
        val unreadable = BanClient(setOf("203.0.113.9")).apply { readFails = true }
        assertTrue("no read before, no write", RemotePeerBans.unban(unreadable, "203.0.113.9") is RemotePeerBans.Result.Refused)
        assertEquals(0, unreadable.writes)
    }

    @Test fun aRefusalChangesNothingAndSaysSo(): Unit = runBlocking {
        val client = BanClient().apply { refuse = true }
        assertTrue(RemotePeerBans.ban(client, "203.0.113.9") is RemotePeerBans.Result.Refused)
        assertEquals(emptySet<String>(), client.bans)
        val text = RemotePeerBans.describe(RemotePeerBans.Result.Uncertain, "203.0.113.9", "Studio", banning = true)
        assertTrue(text, "not known whether" in text)
    }
}
