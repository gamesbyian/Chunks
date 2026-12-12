package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalCapacityStartReview
import io.github.gamesbyian.chunks.LocalStartCapacity.Action
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalCapacityStartReviewTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fiveActiveCancelRejectUnapprovedDeleteThenExecuteEveryMixedChoice() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val payload = temp.newFolder("payload")
        val source = temp.newFolder("source")
        val state = temp.newFolder("state")
        val canary = File(payload, "unrelated").apply { writeText("keep this") }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)).use { engine ->
            engine.start()
            val jobs = (1..6).map { index ->
                val file = File(source, "job-$index.bin").apply { writeBytes(ByteArray(33_000) { index.toByte() }) }
                val metainfo = TorrentBuilder().path(file).pieceSize(16_384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                val job = (engine.addStoppedChecked(metainfo, payload) as LocalAddResult.AddedStopped).status
                if (index < 6) assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(job.infoHash).outcome)
                job.infoHash
            }
            withTimeout(15_000L) {
                while (engine.list().any { it.state != LocalTransferState.DOWNLOADING }) delay(50)
            }
            val original = ByteArray(17_001) { 42 }
            val kept = File(payload, "job-2.bin").apply { writeBytes(original) }
            val deleted = File(payload, "job-3.bin").apply { writeBytes(original) }
            val receipts = mutableListOf<String>()
            val review = LocalCapacityStartReview(engine, jobs.last(), setOf(jobs.last()), { true }, { true }, receipts)
            val choices = jobs.take(5).associateWith { key ->
                when (key) {
                    jobs[1] -> Action.REMOVE
                    jobs[2] -> Action.DELETE
                    else -> Action.HOLD
                }
            }
            assertEquals(LocalCommandOutcome.REFUSED, review.start { request ->
                assertEquals(5, request.plan.eligible.size)
                assertTrue(jobs[2] in request.deletionScopes)
                null
            })
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                LocalCapacityStartReview.Approval(choices, emptySet(), false)
            })
            assertTrue(jobs.take(5).all { engine.status(it)?.stopped == false })
            assertTrue(requireNotNull(engine.status(jobs.last())).stopped)
            assertArrayEquals(original, deleted.readBytes())
            receipts.clear()
            val outcome = review.start {
                LocalCapacityStartReview.Approval(choices, setOf(jobs[2]), false)
            }
            assertEquals(receipts.toString(), LocalCommandOutcome.VERIFIED, outcome)
            assertEquals(5, receipts.count { it.endsWith("· confirmed") })
            for (i in listOf(0, 3, 4)) assertTrue(requireNotNull(engine.status(jobs[i])).stopped)
            assertNull(engine.status(jobs[1]))
            assertNull(engine.status(jobs[2]))
            assertFalse(requireNotNull(engine.status(jobs.last())).stopped)
            assertFalse(deleted.exists())
            assertArrayEquals(original, kept.readBytes())
            assertEquals("keep this", canary.readText())
        }
    }
}
