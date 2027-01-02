package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import java.io.File
import java.util.Collections
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * From the tap to the reviewed candidate, against a real Transmission and a real OpenSSH account at a SeedHost-shaped
 * address. Run tools/interop/start_recovery_sftp.sh on a disposable machine first; without it this is skipped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
class RecoverySftpSetupInteropTest {
    @get:Rule val rule = createComposeRule()
    private fun env(key: String) = System.getenv("CHUNKS_RECOVERY_SFTP_$key").orEmpty()
    private val pinField = "$REMOTE_PATHS_TAG.sftp.pin"
    private val testButton = "$REMOTE_PATHS_TAG.sftp.test"

    private val client by lazy { TransmissionClient(RemoteCredentials(env("RPC"), env("USER"), env("PASS"))) }
    private val root by lazy { File(env("ROOT")) }
    private val strip: MutableList<StripItem?> = Collections.synchronizedList(mutableListOf())
    @Volatile private var status: String? = null
    @Volatile private var steps: FileAccessAttempt? = null
    private val tag = System.nanoTime().toString()
    private val added = mutableListOf<String>()
    private val made = mutableListOf<File>()

    private class Job(val hash: String, val name: String, val torrent: ByteArray, val size: Long, val folder: File)

    private suspend fun finished(folder: File, name: String): Job {
        val files = linkedMapOf("one.bin" to Random(name.hashCode()).nextBytes(3_000_000), "two.bin" to Random(7).nextBytes(90_001))
        File(folder, name).also { made += it; it.mkdirs() }.let { dir -> files.forEach { (path, bytes) -> File(dir, path).writeBytes(bytes) } }
        val meta = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            files.map { (path, bytes) -> TorrentMetainfoBuilder.Entry(listOf(path), bytes.size.toLong()) { bytes.inputStream() } },
            pieceLength = 16 * 1024))
        client.add(ClientAddRequest(ClientAddSource.TorrentFile(meta.torrent), folder.path, startNow = false))
        added += meta.infoHashV1
        client.recheck(meta.infoHashV1)
        repeat(80) { if (client.torrent(meta.infoHashV1)?.let { it.completedBytes == it.totalBytes } != true) delay(250) }
        assertEquals(client.torrent(meta.infoHashV1)?.totalBytes, client.torrent(meta.infoHashV1)?.completedBytes)
        return Job(meta.infoHashV1, name, meta.torrent, files.values.sumOf { it.size.toLong() }, folder)
    }

    private fun until(what: String, timeout: Long = 40_000, condition: () -> Boolean) = try {
        rule.waitUntil(timeout) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            condition()
        }
    } catch (late: Throwable) { throw AssertionError("$what; status=$status; strip=${strip.map { it?.text to it?.details }}", late) }

    private fun shown(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test fun setupFromTheSearchVerifiesOverSshAndTheSameSearchFindsTheMovedFolder() = journey(wrongPinFirst = false)

    @Test fun aWrongFingerprintSendsNoPasswordAndCanBeCorrected() = journey(wrongPinFirst = true)

    private fun journey(wrongPinFirst: Boolean) {
        assumeTrue(env("RPC").startsWith("http://127.0.0.1:") && env("PIN").startsWith("SHA256:"))
        // The saved client as the provider gives it out; the daemon itself is reached on loopback.
        val saved = RemoteCredentials("https://${env("USER")}.${env("HOST")}/rutorrent", env("USER"), env("PASS"))
        try {
            val (proof, moved) = runBlocking {
                finished(root, "finished-$tag") to finished(File(root, "tv").also { it.mkdirs() }, "Show-$tag")
            }
            val elsewhere = File(root, "sorted-$tag/season").also { made += it.parentFile!!; it.mkdirs() }
            assertTrue(File(moved.folder, moved.name).renameTo(File(elsewhere, moved.name)))
            val directory = moved.folder.path
            val id = "studio-$tag"
            val attempts = mutableListOf<String>()
            rule.setContent { ChunksTheme { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
                val owner = remember { DetailCopyOwner(client) { true } }
                val store = remember { RemotePathRuleStore(ApplicationProvider.getApplicationContext()) }
                val access = remember { FileAccessState() }
                FileAccessRules(access, id, store)
                val binding = remember { TransmissionRecoveryBinding(client, moved.hash, directory) { moved.torrent } }
                RecoveryReviewPanel(binding, remember { RemoteTransfer(moved.hash, moved.name, moved.size, 0, false, directory) },
                    remember { RemoteFilesOwner(id, "Studio", owner) }, current = true, acquire = { false }, settle = {},
                    ownerCurrent = { true }, activity = { strip += it }, accountMatches = { true }, login = { saved }, setup = { connected -> FileAccessEditor(id, "Studio", true, access, store, ::mappedTree, System::currentTimeMillis,
                    rememberRemotePathFolderPicker(), "checked", { directory }, proofs = { allowed ->
                        attempts += allowed
                        FileProofs.Some(FileProof(requireNotNull(client.torrent(proof.hash)), proof.torrent, null))
                    }, login = { saved }, ready = connected, recoveryDirectory = directory) { _, _, _ -> } })
                status = "${access.busy} ${access.status}"
                steps = access.attempt
            } } } }

            rule.onNodeWithText("Find moved or renamed files…").performScrollTo().performClick()
            until("the setup action is visible") { rule.onAllNodesWithText("Set up and search").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("Set up and search").performClick()
            until("the setup is in the same window") { rule.onAllNodesWithText("Advanced manual setup").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("Advanced manual setup").performScrollTo().performClick()
            until("manual identity entry is visible") { shown(pinField) }
            // Nothing has been searched, so nothing says so.
            assertTrue("$strip", strip.filterNotNull().isEmpty())
            val first = strip.toList()
            assertEquals(saved.username, env("USER"))
            rule.onNodeWithText(env("PASS")).assertDoesNotExist()
            rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.password").performScrollTo()
                .performTextInput(env("PASS"))
            if (wrongPinFirst) {
                rule.onNodeWithTag(pinField).performScrollTo().performTextInput("SHA256:" + "A".repeat(43))
                rule.onNodeWithTag(testButton).performScrollTo().performClick()
                until("the wrong fingerprint is refused") { status.orEmpty().startsWith("false Not saved") && shown("$REMOTE_PATHS_TAG.sftp.password") }
                assertEquals(FileAccessAttempt(at = FileAccessStep.SERVER, failed = true), steps)
                assertTrue("$status", "password was not sent" in status.orEmpty())
                // The server is right now, but the password is not.
                rule.onNodeWithTag(pinField).performScrollTo()
                rule.onNodeWithTag(pinField).performTextClearance()
                rule.onNodeWithTag(pinField).performTextInput(env("PIN"))
                rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.password").performScrollTo().performTextInput("not-the-password")
                rule.onNodeWithTag(testButton).performScrollTo().performClick()
                until("the wrong password is refused") { "did not accept this password" in status.orEmpty() && status.orEmpty().startsWith("false") }
                assertEquals(FileAccessAttempt(listOf(FileAccessStep.SERVER), FileAccessStep.SIGN_IN, failed = true), steps)
                assertTrue("$attempts", attempts.isEmpty() && strip.filterNotNull().isEmpty())
                rule.onNodeWithTag(pinField).performScrollTo()
                rule.onNodeWithTag(pinField).performTextClearance()
                rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.password").performScrollTo().performTextInput(env("PASS"))
            }
            rule.onNodeWithTag(pinField).performScrollTo().performTextInput(env("PIN"))
            rule.onNodeWithTag(testButton).performScrollTo().performClick()
            until("the search resumes and finds the folder") { strip.lastOrNull()?.text.orEmpty().startsWith("Found files.") }
            assertEquals(env("ROOT"), attempts.last())
            val told = strip.toList().drop(first.size).flatMap { it?.details.orEmpty() }
            assertTrue("$told", told.any { it.contains(" of 2.9 MiB read") })
            assertEquals(1, strip.count { it?.text.orEmpty().startsWith("Found files.") })
            rule.onNodeWithText(File(elsewhere, moved.name).path, substring = true).performScrollTo()
            // Finding is not repairing.
            assertEquals(directory, runBlocking { client.torrent(moved.hash) }?.downloadDirectory)
            assertFalse(File(moved.folder, moved.name).exists())
        } finally {
            runBlocking { added.forEach { client.remove(it, false) } }
            made.forEach { it.deleteRecursively() }
        }
    }
}
