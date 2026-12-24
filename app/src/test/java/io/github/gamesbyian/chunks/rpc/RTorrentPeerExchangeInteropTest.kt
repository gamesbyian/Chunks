package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O218 on a real rTorrent (tools/interop/start_local_clients.sh): one job's own peer exchange, and never a private one's. */
class RTorrentPeerExchangeInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()

    @Test fun peerExchangeSwitchesForOnePublicJobOnly(): Unit = runBlocking {
        assumeTrue("Real rTorrent not configured", env("URL").isNotBlank() && env("PASS").isNotBlank())
        val remote = RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val client = RTorrentClientAdapter(remote)
        val hashes = ArrayList<String>()
        suspend fun add(private: Boolean): RemoteTransfer {
            val name = "pex-" + java.lang.Long.toString(System.nanoTime(), 36)
            val data = ByteArray(40_000).also(SecureRandom()::nextBytes)
            val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), data.size.toLong()) { data.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16384, private = private))
            client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), directory = null, startNow = false))
            hashes += made.infoHashV1
            suspend fun row() = remote.listTransfers().singleOrNull { it.hash.equals(made.infoHashV1, ignoreCase = true) }
            for (i in 0 until 40) { if (row() != null) break; delay(250) }
            return requireNotNull(row())
        }
        try {
            val (job, other, secret) = listOf(add(false), add(false), add(true))
            val editor = RTorrentPeerExchangeEditor(remote, job)
            suspend fun set(from: RTorrentPeerExchange, on: Boolean) =
                withContext(RemoteWriteOwnerFence { true }) { editor.set(from, on) }
            val before = requireNotNull(editor.read())
            val bystander = requireNotNull(RTorrentPeerExchangeEditor(remote, other).read())
            assertFalse(before.private)
            val switched = set(before, !before.enabled)
            assertTrue("$switched", switched is SettingEditOutcome.Verified)
            assertEquals(!before.enabled, requireNotNull(editor.read()).enabled)
            assertTrue("an old review sends nothing", set(before, before.enabled) is SettingEditOutcome.ChangedSinceReview)
            assertEquals("another job keeps its own", bystander, RTorrentPeerExchangeEditor(remote, other).read())
            assertTrue(set(requireNotNull(editor.read()), before.enabled) is SettingEditOutcome.Verified)
            assertNull("another registration is never read", RTorrentPeerExchangeEditor(remote, job.copy(name = "other")).read())

            val private = RTorrentPeerExchangeEditor(remote, secret)
            val reviewed = requireNotNull(private.read())
            assertTrue(reviewed.private && !reviewed.enabled)
            assertTrue(withContext(RemoteWriteOwnerFence { true }) { private.set(reviewed, true) } is SettingEditOutcome.Refused)
            println("CHUNKS_RTORRENT_PEX: switched=verified_both_ways private=refused bystander=unchanged")
        } finally {
            hashes.forEach { runCatching { client.remove(it, deleteData = false) } }
        }
    }
}
