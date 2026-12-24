package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** O077: changes to a client itself are in the command history, with their origin and result but not their value. */
@RunWith(RobolectricTestRunner::class)
class ClientSettingHistoryTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val store = TransferActionStore(context, writer = { it.run() })
    private var before: TransferActionLog.Sink? = null
    private val login = RemoteCredentials("https://seedbox.example/", "user", "pass")
    private val id = RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, login.endpoint, login.username, null).value

    private class Client(override val actionEnvironment: String?) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        var value = NativeBandwidth(NativeBandwidth.Limit(false, 0), NativeBandwidth.Limit(false, 0), null, 1024)
        var lose = false
        val bans = linkedSetOf<String>()
        override val supportsPeerBans = true
        override suspend fun bannedPeerAddresses(): Set<String> = bans.toSet()
        override suspend fun banPeerAddress(address: String) { bans += address }
        override suspend fun unbanPeerAddress(address: String) { bans -= address }
        override suspend fun nativeBandwidth(): NativeBandwidth = value
        override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
            if (lose) throw IOException("reset")
            val limit = if (target is BandwidthTarget.Limit) NativeBandwidth.Limit(true, target.bytesPerSecond) else NativeBandwidth.Limit(false, 0)
            value = value.copy(download = limit)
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

    @Before fun install() { before = TransferActionLog.sink; TransferActionLog.sink = store; store.clear() }
    @After fun restore() { TransferActionLog.sink = before }

    private fun rows() = store.read().map { Triple(it.kind, it.origin, it.result) }
    private fun set(client: Client, reviewed: NativeBandwidth, target: BandwidthTarget) = runBlocking {
        ClientBandwidthEditor(client, 1, 0).apply(reviewed, BandwidthField.DOWNLOAD, target)
    }

    @Test fun onlyAChangeThatWasSentIsRecordedAndNeverItsValue() {
        val client = Client(id)
        val start = client.value
        set(client, start, BandwidthTarget.Unlimited)
        set(client, start.copy(nativeStepBytes = 1000), BandwidthTarget.Limit(1000))
        assertTrue("nothing was sent", rows().isEmpty())
        set(client, start, BandwidthTarget.Limit(102_400))
        client.lose = true
        set(client, client.value, BandwidthTarget.Unlimited)
        assertEquals(listOf(
            Triple(TransferActionKind.CLIENT_SPEED, TransferActionOrigin.PERSON, TransferActionResult.VERIFIED),
            Triple(TransferActionKind.CLIENT_SPEED, TransferActionOrigin.PERSON, TransferActionResult.UNCERTAIN)), rows())
        assertFalse(actionReport(store.read())!!.contains("102"))
        set(Client(null), start, BandwidthTarget.Limit(102_400))
        assertEquals("a client Chunks cannot name exactly is not recorded", 2, rows().size)
    }

    @Test fun aTimedEndNamesTheTimerAndABanHasNoAddress() = runBlocking {
        val client = Client(id)
        assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.ban(client, "203.0.113.7"))
        client.value = client.value.copy(download = NativeBandwidth.Limit(true, 102_400))
        val timed = TimedLimits.Store(context)
        assertTrue(timed.reset())
        assertTrue(timed.put(TimedLimits.Timed("rt", "rt", BandwidthField.DOWNLOAD, BandwidthTarget.Limit(102_400),
            BandwidthTarget.Unlimited, 1L)))
        assertTrue(TimedLimits.tickRTorrent(context, "rt", { true }, client, 2L))
        assertEquals(listOf(
            Triple(TransferActionKind.PEER_BAN, TransferActionOrigin.PERSON, TransferActionResult.VERIFIED),
            Triple(TransferActionKind.CLIENT_SPEED, TransferActionOrigin.TIMER, TransferActionResult.VERIFIED)), rows())
        val text = actionReport(store.read())!!
        assertFalse(text.contains("203.0"))
        assertTrue(text.contains("Client speed limits · requested by a time you set · confirmed"))
    }

    @Test fun theRealAdapterNamesTheSavedClient() = assertEquals(id, QBittorrentClient(login).actionEnvironment)
}
