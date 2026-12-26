package io.github.gamesbyian.chunks.rpc

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.FULL_JOB_DELETE_FILES
import io.github.gamesbyian.chunks.FullIdentityJobRemove
import io.github.gamesbyian.chunks.ProtocolOperationKind
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.ProtocolReceiptCheck
import io.github.gamesbyian.chunks.checkRetainedProtocolReceipt
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.performFullJobRemove
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Remove and delete files of a v2 or hybrid qBittorrent job: exact registration, shared files, one request. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FullIdentityDeleteInteropTest {
    @get:Rule val compose = createComposeRule()

    private class Job(val identity: TorrentIdentity, val file: String, var added: Long = 1_711_111_111) {
        val locator = requireNotNull(identity.v2).take(40)
        fun row() = """{"hash":"$locator","infohash_v1":"${identity.v1.orEmpty()}","infohash_v2":"${identity.v2}","priority":0,""" +
            """"added_on":$added,"state":"stoppedUP","save_path":"/d","download_path":"","completed":16384,"total_size":16384,"force_start":false,"name":"$file"}"""
        fun files() = """[{"index":0,"name":"$file","size":16384,"progress":1,"priority":1,"availability":-1}]"""
    }

    private class Wire(vararg jobs: Job) : QBittorrentReadOnlyRpc.Wire {
        val jobs = jobs.toMutableList()
        val writes = mutableListOf<String>()
        var fileReads = 0
        var onFiles: (Wire) -> Unit = {}
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
            return when (val path = request.url.path.substringAfter("/api/v2/")) {
                "auth/login" -> QBittorrentReadOnlyRpc.Response(204, "",
                    mapOf("Set-Cookie" to listOf("QBT_SID_8080=disposable-delete-session")))
                "app/version" -> ok("v5.1.4")
                "torrents/info" -> ok(jobs.filter { "hashes=" !in request.url.query.orEmpty() || it.locator in request.url.query }.joinToString(",", "[", "]") { it.row() })
                "torrents/files" -> {
                    fileReads++
                    val body = jobs.single { "hash=${it.locator}" in request.url.query }.files()
                    onFiles(this)
                    ok(body)
                }
                "torrents/delete" -> {
                    val body = requireNotNull(request.body).toString(Charsets.UTF_8)
                    writes += body
                    jobs.removeAll { "hashes=${it.locator}&" in body }
                    ok("")
                }
                else -> error("Unexpected RPC path $path")
            }
        }
    }

    private fun client(wire: Wire) =
        QBittorrentClient(RemoteCredentials("https://example.invalid/", "fixture", "disposable"), wire)
    private val hybrid = TorrentIdentity("ab".repeat(20), "cd".repeat(32))
    private val pure = TorrentIdentity(null, "ef".repeat(32))

    @Test fun onlyTheReviewedJobIsDeletedOnceAndOnlyWhenNoOtherJobUsesItsFiles() = runBlocking {
        withContext(RemoteWriteOwnerFence { true }) {
            for ((mine, other) in listOf(hybrid to pure, pure to hybrid)) {
                val apart = Wire(Job(mine, "n/a.bin"), Job(other, "n/b.bin"))
                val job = requireNotNull(client(apart).fullJob(mine))
                var journaled = 0
                val done = client(apart).removeFullJobAndFiles(job) { journaled++ }
                assertTrue("$done", done is ClientOperationOutcome.Pending && done.registrationAbsent)
                assertEquals(mine.storedIdentity(), done.hash)
                assertEquals(1, journaled)
                assertEquals(listOf("hashes=${requireNotNull(mine.v2).take(40)}&deleteFiles=true"), apart.writes)
                assertEquals(listOf(other), apart.jobs.map { it.identity })

                val shared = Wire(Job(mine, "n/a.bin"), Job(other, "N/A.bin"))
                val refused = client(shared).removeFullJobAndFiles(requireNotNull(client(shared).fullJob(mine))) { error("No write expected") }
                assertEquals(ClientPayloadOverlap.SHARED, (refused as ClientOperationOutcome.Refused).reason)
                assertTrue(shared.writes.isEmpty())

                val kept = client(shared).removeFullJob(requireNotNull(client(shared).fullJob(mine))) {}
                assertTrue("$kept", kept is ClientOperationOutcome.Verified)
                assertEquals(listOf("hashes=${requireNotNull(mine.v2).take(40)}&deleteFiles=false"), shared.writes)
            }
        }
    }

    @Test fun aReplacedJobOrNeighbourIsNeverDeleted() = runBlocking {
        withContext(RemoteWriteOwnerFence { true }) {
            val replaced = Wire(Job(hybrid, "n/a.bin"))
            val job = requireNotNull(client(replaced).fullJob(hybrid))
            replaced.jobs.single().added++
            assertTrue(client(replaced).removeFullJobAndFiles(job) { error("No write expected") } is ClientOperationOutcome.Refused)
            for (changed in 0..1) {
                val wire = Wire(Job(hybrid, "n/a.bin"), Job(pure, "n/b.bin"))
                val reviewed = requireNotNull(client(wire).fullJob(hybrid))
                wire.onFiles = { if (it.fileReads == 4) it.jobs[changed].added++ }
                val outcome = client(wire).removeFullJobAndFiles(reviewed) { error("No write expected") }
                assertEquals(ClientPayloadOverlap.CHANGED, (outcome as ClientOperationOutcome.Refused).reason)
                assertTrue(wire.writes.isEmpty())
            }
        }
    }

    @Test fun theReviewCountsTheFilesOfExactlyThisRegistration() = runBlocking {
        val wire = Wire(Job(hybrid, "n/a.bin"), Job(pure, "n/a.bin"))
        val client = client(wire)
        val registration = requireNotNull(client.fullJob(hybrid)).registration as QBittorrentReportedIdentity
        val space = requireNotNull(ClientPayloadOverlap.space(QBittorrentRegisteredView(client, registration), registration.locator))
        assertEquals(listOf(1L, 16384L, 16384L), listOf(space.files.toLong(), space.received, space.shared))
        assertEquals(listOf("n/a.bin"), space.users)
        assertTrue(space.complete)
        assertNull(ClientPayloadOverlap.space(client, registration.locator))
    }

    @Test fun thePersonSeesTheFilesAndChoosesTheDeletionItself() {
        val wire = Wire(Job(hybrid, "n/a.bin"), Job(pure, "n/b.bin"))
        compose.setContent { FullIdentityJobRemove("9".repeat(64), "studio", hybrid, { client(wire) }, current = true, onChanged = {}) { true } }
        fun tap(tag: String, shown: String) {
            compose.onNodeWithTag(tag).performClick()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(shown, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        tap(ChunksSemantics.FULL_JOB_REMOVE, "Nothing is deleted from storage")
        tap(FULL_JOB_DELETE_FILES, "1 file, about 16")
        compose.onNodeWithText("This cannot be undone.", substring = true).assertExists()
        assertTrue(wire.writes.isEmpty())
        tap(ChunksSemantics.FULL_JOB_REMOVE_CONFIRM, "could not be independently verified")
        assertEquals(listOf("hashes=${requireNotNull(hybrid.v2).take(40)}&deleteFiles=true"), wire.writes)
        assertEquals(listOf(pure), wire.jobs.map { it.identity })
    }

    @Test fun realQbittorrentDeletesOnlyTheReviewedJobsUnsharedFiles() = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_QB5_$name").orEmpty()
        assumeTrue("Only with the disposable qBittorrent 5", env("URL").isNotEmpty() && env("PAYLOAD_DIR").isNotEmpty())
        val credentials = RemoteCredentials(env("URL"), env("USER"), env("PASS"))
        val client = QBittorrentClient(credentials)
        val profile = RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, credentials.endpoint, credentials.username).value
        val root = File(env("PAYLOAD_DIR"))
        withContext(RemoteWriteOwnerFence { true }) {
            for (v2Only in listOf(true, false)) {
                val name = "chunks-delete-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
                val data = ByteArray(70 * 1024 + 5).also(SecureRandom()::nextBytes)
                // qBittorrent puts the one file of a v2-only definition straight into the save folder.
                val payload = File(root, if (v2Only) "$name.bin" else "$name/$name.bin").apply { parentFile!!.mkdirs(); writeBytes(data) }
                val bystander = File(root, "$name-bystander.bin").apply { writeBytes(data) }
                fun definition(piece: Int) = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
                    listOf(TorrentMetainfoBuilder.Entry(listOf("$name.bin"), data.size.toLong()) { data.inputStream() }),
                    pieceLength = piece, hybrid = !v2Only), v2Only = v2Only).torrent
                val definitions = listOf(16 * 1024, 32 * 1024).map(::definition)
                val (mine, other) = definitions.map { TorrentMetainfoReader.inspectV2(it).identity }
                try {
                    for ((bytes, identity) in definitions.zip(listOf(mine, other))) {
                        val added = client.addFullStopped(identity, bytes) {}
                        assertTrue("$added", added is ClientOperationOutcome.Verified)
                    }
                    val receipts = ProtocolOperationReceiptOwner()
                    val refused = performFullJobRemove(receipts, profile, client, requireNotNull(client.fullJob(mine)), deleteFiles = true) { true }
                    assertEquals(ClientPayloadOverlap.SHARED, (refused as ClientOperationOutcome.Refused).reason)
                    assertTrue(payload.isFile)
                    assertNotNull(client.fullJob(mine))
                    assertTrue(client.removeFullJob(requireNotNull(client.fullJob(other))) {} is ClientOperationOutcome.Verified)
                    assertTrue(payload.isFile)

                    val deleted = performFullJobRemove(receipts, profile, client, requireNotNull(client.fullJob(mine)), deleteFiles = true) { true }
                    assertTrue("$deleted", deleted is ClientOperationOutcome.Pending && deleted.registrationAbsent)
                    for (i in 0 until 40) { if (!payload.exists()) break; Thread.sleep(250) }
                    assertFalse(payload.exists())
                    assertTrue(bystander.readBytes().contentEquals(data))
                    val key = ProtocolOperationReceiptOwner.Key(profile, mine.storedIdentity())
                    val receipt = requireNotNull(receipts.receipt(key))
                    assertEquals(ProtocolOperationKind.FULL_REMOVE_DATA, receipt.ticket.kind)
                    assertEquals(ProtocolReceiptCheck.RELEASED,
                        checkRetainedProtocolReceipt(receipts, receipt, ClientOperations(client)) { true })
                    println("CHUNKS_FULL_DELETE: identity=${if (v2Only) "v2" else "hybrid"} shared_refused=true deleted=true bystander_kept=true")
                } finally {
                    for (identity in listOf(mine, other)) runCatching { client.fullJob(identity)?.let { client.removeFullJob(it) {} } }
                    payload.delete()
                    File(root, name).deleteRecursively()
                    bystander.delete()
                }
            }
        }
    }
}
