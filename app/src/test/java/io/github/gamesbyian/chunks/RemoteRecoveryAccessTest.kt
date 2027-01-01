package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a moved-file search does when it has no usable SFTP access: the setup it offers and what happens after it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
class RemoteRecoveryAccessTest {
    @get:Rule val rule = createComposeRule()

    private val seedhost = RemoteCredentials("https://alice.ds1.seedhost.eu/rutorrent/plugins/httprpc/action.php",
        "alice", "client-secret")
    private val pin = "SHA256:" + "A".repeat(43)

    @Test fun theSftpRouteIsTheHighestDocumentedFolderAndOnlyDocumentedSignInsAreShared() {
        val route = SeedboxFileAccess.recoveryRoute(seedhost, "/home2/alice/downloads/tv/Show")!!
        assertEquals("/home2/alice/downloads", route.root)
        assertEquals("ds1.seedhost.eu:22", route.sftp.server)
        assertEquals("alice", route.sftp.user)
        assertTrue(route.sharesClientSignIn)
        val ultra = SeedboxFileAccess.recoveryRoute(
            RemoteCredentials("https://alice.host.usbx.me/RPC2", "alice", "x"), "/home/alice/downloads/rtorrent")!!
        assertEquals("/home/alice/downloads", ultra.root)
        assertTrue(!ultra.sharesClientSignIn)
        assertNull(SeedboxFileAccess.recoveryRoute(seedhost, "/srv/elsewhere/downloads"))
        assertNull(SeedboxFileAccess.recoveryRoute(
            RemoteCredentials("https://box.example/RPC2", "alice", "x"), "/home2/alice/downloads"))
    }

    @Test fun theSavedSignInIsOfferedWithoutBeingShownAndOnlyForTheDocumentedServerAndAccount() {
        val tested = mutableListOf<String>()
        val route = SeedboxFileAccess.recoveryRoute(seedhost, "/home2/alice/downloads")!!
        rule.setContent { ChunksTheme { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
            SftpReadSetup(route.root, true, null, suggested = route.sftp, opened = true,
                savedSignIn = { seedhost.password }) { _, password -> tested += password }
        } } } }
        val reuse = "Uses this client's saved sign-in for alice. Chunks does not show it."
        rule.onNodeWithText(reuse).assertExists()
        rule.onNodeWithText("client-secret").assertDoesNotExist()
        rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.password").assertDoesNotExist()
        // Another server is not the one the sign-in is documented for.
        rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.server").performScrollTo().performTextReplacement("other.example:22")
        rule.onNodeWithText(reuse).assertDoesNotExist()
        rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.server").performTextReplacement(route.sftp.server)
        rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.pin").performScrollTo().performTextInput(pin)
        rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.test").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf("client-secret"), tested) }
        // Refused or not, a second attempt asks for the password.
        rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp.password").assertExists()
        SftpReadRoutes.signOut(SftpReadRoutes.encode(SftpReadPlace.of(route.sftp.server, "alice", pin, route.root)!!))
    }

    private val hash = "a".repeat(40)

    @Test fun aSearchWithoutAccessRunsAgainOnceWhenAccessIsReadyAndNotOtherwise() {
        val client = TransmissionClient(RemoteCredentials("https://fixture.example/transmission/rpc", "demo", "fixture"))
        val transfer = RemoteTransfer(hash, "Public fixture", 10, 0, false, "/data")
        val finished = mutableListOf<String>()
        val strip = mutableListOf<StripItem?>()
        val needed = mutableListOf<Boolean>()
        val binding = TransmissionRecoveryBinding(client, hash, "/data") { ByteArray(0) }
        rule.setContent { ChunksTheme { Surface { Column {
            // Access reports itself ready from a click, as the File access editor does.
            var ready by remember { mutableIntStateOf(0) }
            androidx.compose.material3.TextButton(onClick = { ready++ }) { androidx.compose.material3.Text("Access ready") }
            RecoveryReviewPanel(binding, transfer,
                RemoteFilesOwner("studio", "Studio", DetailCopyOwner(client) { true }), current = true,
                acquire = { false }, settle = {}, ownerCurrent = { true },
                activity = { item -> strip += item; if (item != null && !item.running) finished += item.text },
                accountMatches = { true }, accessNeeded = { needed += it }, accessReady = ready,
                login = { RemoteCredentials("https://fixture.example/transmission/rpc", "demo", "fixture") })
        } } } }
        rule.onNodeWithText("Find moved or renamed files…").performClick()
        rule.onNodeWithText("Search").performClick()
        rule.waitUntil(30_000) { finished.size == 1 }
        rule.runOnIdle { assertEquals(true, needed.last()) }
        // Even a search that ends at once leaves its explanation: no late progress covers it, and nothing clears it.
        repeat(5) { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
        assertEquals(finished.last(), strip.last()?.text)
        rule.waitForIdle()
        assertEquals(1, finished.size)
        rule.onNodeWithText("Access ready").performClick()
        // A state write outside a composition is published by Compose's process-wide manager, which an earlier
        // Robolectric test in the same JVM can leave without its looper; publish it here while waiting.
        rule.waitUntil(30_000) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            finished.size == 2
        }
        rule.waitForIdle()
        assertEquals(2, finished.size)
        assertTrue(finished.all { it.startsWith("Set up a verified SFTP download folder") })
    }

    @Test fun theFolderToAllowNarrowsOnlyDownToTheTransfersParent() {
        assertEquals(listOf("/home2/alice/downloads", "/home2/alice/downloads/tv"),
            SeedboxFileAccess.recoveryRoute(seedhost, "/home2/alice/downloads/tv/Show")!!.roots)
        assertEquals(listOf("/home2/alice/downloads"),
            SeedboxFileAccess.recoveryRoute(seedhost, "/home2/alice/downloads")!!.roots)
    }

    @Test fun listingFoldersReportsHonestCounts() = runBlocking {
        fun node(id: String, folder: Boolean) = MappedTree.Node(id, id.substringAfterLast('/'), folder, if (folder) null else 1L, id, null)
        val tree = object : MappedTree {
            override fun root() = node("/r", true)
            override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit) =
                if (folder.id == "/r") MappedTree.Listing(listOf(node("/r/a", true), node("/r/x", false)), 2, false)
                else MappedTree.Listing(listOf(node(folder.id + "/y", false)), 1, false)
            override fun open(file: MappedTree.Node, offset: Long, length: Long) = error("not read")
        }
        val said = mutableListOf<String>()
        assertEquals(2, RecoveryDirectoryScan(tree, "/r", { true }) { said += it }.members().size)
        assertEquals("Looking through folders · folders read: 1, entries seen: 2", said.first())
    }
}
