package io.github.gamesbyian.chunks.interop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.RemoteCapacityDialog
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O214: the full-queue review can remove one transfer with its files, and touches nothing else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteCapacityDeleteInteropTest {
    @get:Rule val compose = createComposeRule()

    private suspend fun <T> owned(block: suspend () -> T) =
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) { block() }

    @Test fun aSeedMakesRoomAndItsFilesAreDeletedWhileTheNeighbourKeepsIts() {
        val url = System.getenv("CHUNKS_INTEROP_TRANSMISSION_URL").orEmpty()
        val root = System.getenv("CHUNKS_INTEROP_TRANSMISSION_PAYLOAD_DIR").orEmpty()
        assumeTrue("Transmission with a readable folder not requested", url.isNotBlank() && root.isNotBlank())
        val client = TransmissionClient(RemoteCredentials(url, System.getenv("CHUNKS_INTEROP_TRANSMISSION_USER").orEmpty(),
            System.getenv("CHUNKS_INTEROP_TRANSMISSION_PASS").orEmpty()))
        // Its running jobs would count against the one seed slot this test sets.
        assertTrue("This journey needs an empty disposable client", runBlocking { client.torrents() }.isEmpty())
        val operations = ClientOperations(client, 30, 250)
        val folder = File(root, "room-${System.nanoTime()}").apply { check(mkdirs()) }
        val payloads = List(3) { ByteArray(70_000).also(SecureRandom()::nextBytes) }
        val files = payloads.mapIndexed { index, bytes -> File(folder, "room-$index.bin").apply { writeBytes(bytes) } }
        val jobs = payloads.mapIndexed { index, bytes ->
            TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name = "room-$index.bin",
                entries = listOf(TorrentMetainfoBuilder.Entry(listOf("room-$index.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = emptyList(), private = true, pieceLength = 16 * 1024))
        }
        val hashes = jobs.map { it.infoHashV1.lowercase() }
        val editor = ClientQueueEditor(client)
        var original: NativeQueue? = null
        try {
            runBlocking {
                owned {
                    jobs.forEach {
                        val added = operations.add(ClientAddRequest(ClientAddSource.TorrentFile(it.torrent), folder.path, startNow = false))
                        assertTrue("$added", added is ClientOperationOutcome.Verified)
                    }
                    hashes.forEach { hash ->
                        client.recheck(hash)
                        withTimeout(30_000) { while (client.torrent(hash)?.let { it.completedBytes == 70_000L && it.runState == ClientRunState.STOPPED } != true) delay(200) }
                    }
                    original = requireNotNull(client.nativeQueue())
                    editor.apply(requireNotNull(original), QueueField.SEEDS, QueueTarget.Slots(1))
                    client.setStarted(hashes[0], true)
                    withTimeout(15_000) { while (client.torrent(hashes[0])?.runState != ClientRunState.SEEDING) delay(150) }
                }
            }
            val dialog = RemoteCapacityDialog(client, "profile", "generation", ProtocolOperationReceiptOwner())
            var outcome by mutableStateOf<ClientOperationOutcome?>(null)
            compose.setContent {
                dialog.Host("Transmission", true)
                val once = remember { Any() }
                LaunchedEffect(once) { delay(50); outcome = owned { dialog.start(hashes[1], operations) } }
            }
            fun shown(text: String) = compose.waitUntil(30_000) {
                compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() || outcome != null
            }
            fun press(text: String) {
                compose.onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = true))
                compose.onNodeWithText(text, substring = true).performClick()
                compose.waitForIdle()
            }
            shown("Queue full")
            assertEquals(null, outcome)
            press("Pause / Stop")
            press("Switch to Remove, keep files")
            press("Also delete its files")
            press("Review Make room and start")
            compose.onNode(hasScrollAction()).performScrollToNode(hasText("Folder on Transmission: ${folder.path}", substring = true))
            assertTrue("nothing is sent before the confirmation", files[0].exists())
            press("Remove, delete chosen files and start")
            compose.waitUntil(60_000) { outcome != null }
            assertTrue("$outcome", outcome is ClientOperationOutcome.Verified)
            runBlocking {
                assertEquals(null, client.torrent(hashes[0]))
                assertEquals(ClientRunState.SEEDING, client.torrent(hashes[1])?.runState)
                assertEquals(ClientRunState.STOPPED, client.torrent(hashes[2])?.runState)
            }
            assertFalse("the chosen files are gone", files[0].exists())
            assertTrue(files[1].readBytes().contentEquals(payloads[1]) && files[2].readBytes().contentEquals(payloads[2]))
            println("CHUNKS_ROOM_DELETE: removed=true files=true neighbour=true started=true")
        } finally {
            runBlocking {
                owned {
                    hashes.forEach { runCatching { client.remove(it, deleteData = false) } }
                    original?.let { reviewed ->
                        client.nativeQueue()?.let { editor.apply(it, QueueField.SEEDS,
                            if (reviewed.seeds.limited) QueueTarget.Slots(reviewed.seeds.slots) else QueueTarget.Unlimited) }
                    }
                }
            }
            folder.deleteRecursively()
        }
    }
}
