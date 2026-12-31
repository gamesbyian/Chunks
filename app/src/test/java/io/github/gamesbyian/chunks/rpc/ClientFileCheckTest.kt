package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** O102: a client's own check is the evidence that files it moved arrived whole. */
class ClientFileCheckTest {
    private val hash = "a".repeat(40)
    private fun row(state: ClientRunState, done: Long = 100) = ClientTorrent(hash, "n", state, 100, done, 0, 0, "/new")

    private fun follow(vararg reads: Any?): ClientFileCheck.Result = runBlocking {
        var at = 0
        // Only the exact read is answered. Anything else, a write included, fails the test.
        val client = object : TorrentClient by unused() {
            override suspend fun torrent(hash: String) = when (val next = reads[minOf(at++, reads.size - 1)]) {
                is IOException -> throw next
                else -> next as ClientTorrent?
            }
        }
        ClientFileCheck.follow(client, hash, pollMillis = 1, limitMillis = 50)
    }

    private fun unused() = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TorrentClient::class.java)) { _, method, _ ->
        throw AssertionError("${method.name} was called") } as TorrentClient

    @Test fun onlyACheckSeenRunningAndEndingSaysWhatIsThere() {
        val whole = follow(row(ClientRunState.SEEDING), row(ClientRunState.CHECKING, 10), IOException("lost"), row(ClientRunState.CHECKING, 60), row(ClientRunState.SEEDING))
        assertEquals(ClientFileCheck.Result.Finished(row(ClientRunState.SEEDING)), whole)
        assertEquals("Box checked every piece in /new: all files are complete there.", ClientFileCheck.text(whole, "Box"))
        val unsaid = follow(row(ClientRunState.STOPPED, 0), row(ClientRunState.STOPPED, 100))
        assertEquals(ClientFileCheck.Result.Finished(row(ClientRunState.STOPPED)), unsaid)
        assertTrue("a download is not a check", follow(row(ClientRunState.DOWNLOADING, 1), row(ClientRunState.DOWNLOADING, 9)) is ClientFileCheck.Result.NotSeen)
        val part = follow(row(ClientRunState.CHECKING, 0), row(ClientRunState.STOPPED, 40))
        assertTrue(ClientFileCheck.text(part, "Box").startsWith("Box checked every piece in /new: 40% is there and correct."))
        val moving = follow(row(ClientRunState.STOPPED), *(0L..100L step 20).map { row(ClientRunState.STOPPED, it) }.toTypedArray())
        assertEquals("a moving count is not a result", ClientFileCheck.Result.Finished(row(ClientRunState.STOPPED)), moving)
        val resumed = follow(row(ClientRunState.CHECKING, 0), *(1L..99L).map { row(ClientRunState.DOWNLOADING, it) }.toTypedArray())
        assertTrue("a download that goes on is not waited for", resumed is ClientFileCheck.Result.Finished)
        val failed = follow(row(ClientRunState.CHECKING, 0), row(ClientRunState.ERROR, 0))
        assertTrue(ClientFileCheck.text(failed, "Box").contains("finished the check with an error"))
    }

    @Test fun timeSpentInAReadCountsAgainstTheFollowDeadline() = runBlocking {
        var cancelled = false
        val client = object : TorrentClient by unused() {
            override suspend fun torrent(hash: String): ClientTorrent? {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        assertEquals(ClientFileCheck.Result.Unfinished, ClientFileCheck.follow(client, hash, limitMillis = 250))
        assertTrue(cancelled)
    }

    @Test fun aReadLosingItsOwnerHasNoProgressOrCompletionAuthority() = runBlocking {
        var current = true
        val client = object : TorrentClient by unused() {
            override suspend fun torrent(hash: String): ClientTorrent {
                current = false
                return row(ClientRunState.CHECKING)
            }
        }
        assertEquals(ClientFileCheck.Result.Unfinished, ClientFileCheck.follow(client, hash, current = { current }) {
            throw AssertionError("Expired check published progress")
        })
    }

    @Test fun anUnseenEndlessLostOrRemovedCheckProvesNothing() {
        assertEquals(ClientFileCheck.Result.NotSeen(row(ClientRunState.SEEDING)), follow(row(ClientRunState.SEEDING)))
        assertTrue(ClientFileCheck.text(ClientFileCheck.Result.NotSeen(row(ClientRunState.SEEDING)), "Box").contains("not confirmed"))
        assertEquals(ClientFileCheck.Result.Unfinished, follow(row(ClientRunState.CHECKING)))
        assertEquals(ClientFileCheck.Result.Unfinished, follow(IOException("down")))
        assertEquals(ClientFileCheck.Result.Gone, follow(row(ClientRunState.CHECKING), null))
    }
}
