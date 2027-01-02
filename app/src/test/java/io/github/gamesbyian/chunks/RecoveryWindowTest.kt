package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsDisplayed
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

/** The one window in which a moved-file search gets its access, runs and is reopened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
class RecoveryWindowTest {
    // As in the app, effects resume on one thread. The rule's default resumes them wherever the awaited work ended.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @get:Rule val rule = createComposeRule(kotlinx.coroutines.test.StandardTestDispatcher())
    private val pin = "SHA256:" + "A".repeat(43)

    private val hash = "a".repeat(40)

    private val login = RemoteCredentials("https://fixture.example/transmission/rpc", "demo", "fixture")
    private val route = SftpReadRoutes.encode(SftpReadPlace.of("fixture.example:22", "demo", pin, "/data")!!)
    private val store get() = RemotePathRuleStore(androidx.test.core.app.ApplicationProvider.getApplicationContext())

    @org.junit.After fun clean() {
        SftpReadRoutes.visit = ::visitSftpFolder
        SftpReadRoutes.signOut(route)
        store.remove("studio", "/data")
    }

    private val strip = mutableListOf<StripItem?>()

    /** The search window with a stand-in for the File access editor that reports the routes the test names. */
    private fun window(directory: String = "/data/tv", setup: @androidx.compose.runtime.Composable ((String) -> Unit) -> Unit) {
        val client = TransmissionClient(login)
        val transfer = RemoteTransfer(hash, "Public fixture", 10, 0, false, directory)
        val binding = TransmissionRecoveryBinding(client, hash, directory) { ByteArray(0) }
        rule.setContent { ChunksTheme { Surface { Column {
            RecoveryReviewPanel(binding, transfer, remember { RemoteFilesOwner("studio", "Studio", DetailCopyOwner(client) { true }) },
                current = true, acquire = { false }, settle = {}, ownerCurrent = { true }, activity = { strip += it },
                accountMatches = { true }, setup = setup, login = { login })
        } } } }
    }

    private fun until(condition: () -> Boolean) = rule.waitUntil(30_000) {
        // A state write outside a composition is published by Compose's process-wide manager, which an earlier
        // Robolectric test in the same JVM can leave without its looper; publish it here while waiting.
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        condition()
    }
    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun connectForSearch() {
        assertTrue(store.add("studio", RemotePathRule("/data", route, RemotePathRule.Proof("b".repeat(40), 3, 1, 1L))))
        assertTrue(SftpReadRoutes.signIn(route, "secret"))
    }

    @Test fun withoutSearchAccessTheWindowOffersTheSetupAndOnlyAUsableRouteContinuesTheSearchOnce() {
        var visits = 0
        SftpReadRoutes.visit = { _, _, _ -> visits++; null }
        window { connected ->
            androidx.compose.material3.TextButton({ connected("web-folder:elsewhere") }) { androidx.compose.material3.Text("Web ready") }
            androidx.compose.material3.TextButton({ connected(route); connected(route) }) { androidx.compose.material3.Text("SFTP ready") }
        }
        rule.onNodeWithText("Find moved or renamed files…").performClick()
        until { shown("Set up and search") }
        rule.onNodeWithText("Web ready").assertDoesNotExist()
        rule.onNodeWithText("Set up and search").performClick()
        until { shown("Web ready") }
        // Nothing can be searched yet, so nothing offers to, and no activity claims that it is.
        rule.onNodeWithText("Search").assertDoesNotExist()
        connectForSearch()
        rule.onNodeWithText("Web ready").performScrollTo().performClick()
        repeat(10) { Thread.sleep(20); rule.waitForIdle() }
        assertTrue("$strip", strip.filterNotNull().isEmpty())
        rule.onNodeWithText("SFTP ready").performScrollTo().performClick()
        until { strip.lastOrNull()?.running == false }
        assertEquals("${strip.map { it?.running to it?.text }}", 1, strip.filterNotNull().filter { !it.running }.size)
        // The setup had just asked the server itself.
        assertEquals(0, visits)
    }

    @Test fun closingTheWindowWithdrawsTheSearchThatWasWaitingForAccess() {
        var report: ((String) -> Unit)? = null
        window { connected -> report = connected; androidx.compose.material3.Text("Setup") }
        rule.onNodeWithText("Find moved or renamed files…").performClick()
        until { shown("Set up and search") }
        rule.onNodeWithText("Set up and search").performClick()
        until { shown("Setup") }
        connectForSearch()
        rule.onNodeWithTag(ChunksSemantics.MODAL_CLOSE).performClick()
        rule.runOnIdle { report!!(route) }
        repeat(10) { Thread.sleep(20); rule.waitForIdle() }
        assertTrue("$strip", strip.filterNotNull().isEmpty())
    }

    @Test fun aFolderRefusalRemainsActionableEvenWhenTheSignInIsStillValid() {
        connectForSearch()
        SftpReadRoutes.visit = { _, _, _ -> FileAccessRefusal(FileAccessStep.FOLDER, "The folder could not be opened.") }
        window { androidx.compose.material3.Text("Setup") }
        rule.onNodeWithText("Find moved or renamed files…").performClick()
        until { shown("Ready to search your downloads folder.") }
        rule.onNodeWithText("Search").performClick()
        until { shown("Set up and search") }
        rule.onNodeWithText("The folder could not be opened.").assertExists()
        rule.onNodeWithText("Ready to search your downloads folder.").assertDoesNotExist()
        assertTrue(SftpReadRoutes.signedIn(route))
    }

    @Test fun aRefusedSignInEndsTheSearchInThoseWordsAndBringsTheSetupBack() {
        connectForSearch()
        SftpReadRoutes.visit = { _, _, _ -> FileAccessRefusal(FileAccessStep.SIGN_IN, "The password was refused.", signIn = true) }
        window { androidx.compose.material3.Text("Setup") }
        rule.onNodeWithText("Find moved or renamed files…").performClick()
        until { shown("Ready to search your downloads folder.") }
        rule.onNodeWithText("Search").performClick()
        until { strip.lastOrNull()?.running == false }
        // Even a search that ends at once leaves its explanation: no late progress covers it, and nothing clears it.
        repeat(5) { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
        val last = strip.last()!!
        assertEquals("The password was refused.", last.text)
        assertTrue(last.problem && !SftpReadRoutes.signedIn(route))
        until { shown("Set up and search") }
        // The strip leads back to the same window.
        rule.onNodeWithTag(ChunksSemantics.MODAL_CLOSE).performClick()
        rule.onNodeWithText("Setup").assertDoesNotExist()
        assertTrue(last.open!!.usable())
        rule.runOnIdle { last.open!!.run() }
        until { shown("Set up and search") }
    }
}
