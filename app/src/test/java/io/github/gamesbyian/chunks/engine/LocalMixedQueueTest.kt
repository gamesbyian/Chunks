package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalClientPlaces
import io.github.gamesbyian.chunks.LocalTorrentClient
import io.github.gamesbyian.chunks.LocalWriteFence
import io.github.gamesbyian.chunks.rpc.*
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalMixedQueueTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun moveOneV1AroundVerifiedBystandersOnlyOnTheReviewedRoster() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val payload = temp.newFolder("target")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val client = LocalTorrentClient({ engine }, places = object : LocalClientPlaces {
                override fun defaultDirectory(): String? = error("No Place change")
                override fun resolve(directory: String?): File? = error("No Place change")
            }, fence = LocalWriteFence.singleWriter)
            fun add(kind: String): LocalTransferStatus {
                val file = temp.newFile("$kind.bin").apply { writeBytes(ByteArray(32768)) }
                val builder = TorrentBuilder().path(file).pieceSize(16384)
                if (kind == "v2") builder.flags(TorrentBuilder.V2_ONLY)
                if (kind == "v1") builder.flags(TorrentBuilder.V1_ONLY)
                val bytes = builder.generate().entry().bencode()
                val added = if (kind == "v1") engine.addStoppedChecked(bytes, payload)
                    else engine.addStoppedChecked(bytes, payload, TorrentMetainfoReader.inspectV2(bytes).identity)
                val row = (added as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                return requireNotNull(engine.status(row.infoHash))
            }
            val second = add("v2")
            val third = add("hybrid")
            val stale = client.queueRoster()
            val target = add("v1")
            val review = client.queueRoster()
            assertNotNull(review.targetProblem(target.infoHash, "replaced"))
            assertNull(review.targetProblem(target.infoHash, target.nativeReviewToken))
            assertNotNull(review.targetProblem(third.infoHash, third.nativeReviewToken))
            var writes = 0
            withContext(ClientOperationWriteBoundary { writes++ }) {
                for (other in listOf(second, third))
                    assertTrue(client.moveInStoppedQueue(other.infoHash, review, QueueOrderMove.BACK)
                        is ClientOperationOutcome.Refused)
                assertTrue(client.moveInStoppedQueue(target.infoHash, stale, QueueOrderMove.FRONT)
                    is ClientOperationOutcome.Refused)
                assertEquals(0, writes)
                assertTrue(client.moveInStoppedQueue(target.infoHash, review, QueueOrderMove.FRONT)
                    is ClientOperationOutcome.Verified)
                assertEquals(1, writes)
            }
            val after = client.queueRoster()
            assertEquals(listOf(1, 2, 3), listOf(target, second, third).map { after.position(it.infoHash) })
            for (other in listOf(second, third)) {
                val current = requireNotNull(engine.exactStatus(requireNotNull(other.verifiedV2Identity)))
                assertEquals(other.nativeReviewToken, current.nativeReviewToken)
                assertTrue(current.stopped && current.doneBytes == 0L)
            }
            assertTrue(payload.listFiles().orEmpty().none { it.length() > 0 })
        }
    }
}
