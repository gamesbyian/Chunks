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
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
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
        assertTrue(!route.sharesClientSignIn)
        val ultra = SeedboxFileAccess.recoveryRoute(
            RemoteCredentials("https://alice.host.usbx.me/RPC2", "alice", "x"), "/home/alice/downloads/rtorrent")!!
        assertEquals("/home/alice/downloads", ultra.root)
        assertTrue(!ultra.sharesClientSignIn)
        assertNull(SeedboxFileAccess.recoveryRoute(seedhost, "/srv/elsewhere/downloads"))
        assertNull(SeedboxFileAccess.recoveryRoute(
            RemoteCredentials("https://box.example/RPC2", "alice", "x"), "/home2/alice/downloads"))
    }

    @Test fun anExistingPinIsReusedOnlyForTheExactServerPortAndAccount() {
        val suggested = SeedboxFileAccess.recoveryRoute(seedhost, "/home2/alice/downloads")!!.sftp
        val root = "/home2/alice/downloads"
        fun verified(server: String, user: String, fingerprint: String = pin): RemotePathRule {
            val otherRoot = "/home2/alice/archive"
            return RemotePathRule(otherRoot, SftpReadRoutes.encode(SftpReadPlace.of(server, user, fingerprint, otherRoot)!!),
                RemotePathRule.Proof("a".repeat(40), 3, 1, 1L))
        }
        val exact = verified(suggested.server, suggested.user)
        assertEquals(root, savedSftpIdentity(listOf(exact), suggested, root)?.root)
        assertEquals(pin, savedSftpIdentity(listOf(exact), suggested, root)?.pin)
        assertNull(savedSftpIdentity(listOf(verified("elsewhere.example:22", suggested.user)), suggested, root))
        assertNull(savedSftpIdentity(listOf(verified("ds1.seedhost.eu:2222", suggested.user)), suggested, root))
        assertNull(savedSftpIdentity(listOf(verified(suggested.server, "other")), suggested, root))
        assertNull(savedSftpIdentity(listOf(exact, verified(suggested.server, suggested.user, "SHA256:" + "B".repeat(43))),
            suggested, root))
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

    private val login = RemoteCredentials("https://fixture.example/transmission/rpc", "demo", "fixture")
    private val route = SftpReadRoutes.encode(SftpReadPlace.of("fixture.example:22", "demo", pin, "/data")!!)

    @Test fun anSshFailureIsSaidOnlyAsFarAsItWasObserved() {
        val place = SftpReadPlace.of("fixture.example:22", "demo", pin, "/data")!!
        fun why(step: FileAccessStep, failure: Exception) = fileAccessRefusal(step, place, failure)
        val otherKey = why(FileAccessStep.SERVER, net.schmizz.sshj.transport.TransportException(
            net.schmizz.sshj.common.DisconnectReason.HOST_KEY_NOT_VERIFIABLE, "x"))
        assertTrue(otherKey.why, otherKey.step == FileAccessStep.SERVER && "password was not sent" in otherKey.why && !otherKey.signIn)
        val refused = why(FileAccessStep.SIGN_IN, net.schmizz.sshj.userauth.UserAuthException("Exhausted available authentication methods"))
        assertTrue(refused.why, refused.signIn && "did not accept this password" in refused.why)
        val lost = why(FileAccessStep.SIGN_IN, java.net.SocketException("Connection reset"))
        assertTrue(lost.why, !lost.signIn && "not known whether the password is right" in lost.why)
        val silent = why(FileAccessStep.SERVER, java.net.SocketTimeoutException("timeout"))
        assertTrue(silent.why, !silent.signIn && "could not be reached" in silent.why)
        val folder = why(FileAccessStep.FOLDER, net.schmizz.sshj.sftp.SFTPException(net.schmizz.sshj.sftp.Response.StatusCode.NO_SUCH_FILE, "x"))
        assertTrue(folder.why, folder.step == FileAccessStep.FOLDER && "password was accepted" in folder.why)
    }

    @Test fun aSearchReadsOnlyByThisClientsOwnServerAndAccount() {
        assertTrue(recoveryRouteFits(login, "/data", route, "/data/tv"))
        assertTrue(!recoveryRouteFits(login, "/data", route, "/other"))
        val other = SftpReadRoutes.encode(SftpReadPlace.of("fixture.example:22", "someone", pin, "/data")!!)
        assertTrue(!recoveryRouteFits(login, "/data", other, "/data/tv"))
        assertTrue(!recoveryRouteFits(login, "/data", "web-folder:x", "/data/tv"))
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
