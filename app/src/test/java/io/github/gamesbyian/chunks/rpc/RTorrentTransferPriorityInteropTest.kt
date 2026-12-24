package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.RTorrentTransferPriority.Level
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O029 on a real rTorrent (tools/interop/start_local_clients.sh): one job's own priority, stopped and running. */
class RTorrentTransferPriorityInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()

    @Test fun priorityChangesForOneJobInAnyRunState(): Unit = runBlocking {
        assumeTrue("Real rTorrent not configured", env("URL").isNotBlank() && env("PASS").isNotBlank())
        val remote = RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val client = RTorrentClientAdapter(remote)
        val hashes = ArrayList<String>()
        suspend fun add(): RemoteTransfer {
            val name = "priority-" + java.lang.Long.toString(System.nanoTime(), 36)
            val data = ByteArray(40_000).also(SecureRandom()::nextBytes)
            val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), data.size.toLong()) { data.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16384))
            client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), directory = null, startNow = false))
            hashes += made.infoHashV1
            suspend fun row() = remote.listTransfers().singleOrNull { it.hash.equals(made.infoHashV1, ignoreCase = true) }
            for (i in 0 until 40) { if (row() != null) break; delay(250) }
            return requireNotNull(row())
        }
        try {
            val (job, other) = listOf(add(), add())
            val editor = RTorrentTransferPriorityEditor(remote, job)
            suspend fun set(from: RTorrentTransferPriority, level: Level) =
                withContext(RemoteWriteOwnerFence { true }) { editor.set(from, level) }
            val before = requireNotNull(editor.read())
            assertEquals(Level.NORMAL, before.level)
            for (started in listOf(false, true)) {
                if (started) client.setStarted(job.hash, true)
                for (level in listOf(Level.HIGH, Level.LOW, Level.NORMAL)) {
                    val outcome = set(requireNotNull(editor.read()), level)
                    assertTrue("$started $level $outcome", outcome is SettingEditOutcome.Verified)
                    assertEquals(level, requireNotNull(editor.read()).level)
                }
            }
            assertTrue("the transfer keeps running", requireNotNull(client.torrent(job.hash)).runState != ClientRunState.STOPPED)
            assertTrue(set(before, Level.HIGH) is SettingEditOutcome.Verified)
            assertTrue("an old review sends nothing", set(before, Level.LOW) is SettingEditOutcome.ChangedSinceReview)
            assertTrue("off is never sent", set(requireNotNull(editor.read()), Level.OFF) is SettingEditOutcome.Refused)
            assertEquals("another job keeps its own", Level.NORMAL, RTorrentTransferPriorityEditor(remote, other).read()?.level)
            assertNull("another registration is never read", RTorrentTransferPriorityEditor(remote, job.copy(name = "other")).read())
            println("CHUNKS_RTORRENT_PRIORITY: stopped=verified running=verified bystander=unchanged")
        } finally {
            hashes.forEach { runCatching { client.remove(it, deleteData = false) } }
        }
    }
}
