package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsDisplayed
import com.github.takahirom.roborazzi.captureRoboImage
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

/** What the search window looks like while it still needs access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class RecoveryWindowLooksTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "a".repeat(40)
    private val store get() = RemotePathRuleStore(androidx.test.core.app.ApplicationProvider.getApplicationContext())
    private val strip = mutableListOf<StripItem?>()

    private fun until(condition: () -> Boolean) = rule.waitUntil(30_000) {
        // A state write outside a composition is published by Compose's process-wide manager, which an earlier
        // Robolectric test in the same JVM can leave without its looper; publish it here while waiting.
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        condition()
    }
    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    /** The ordinary, narrow and large-text looks of the setup, with the real File access editor for a documented provider. */
    private fun look(name: String, text: Float, saved: Boolean) {
        val seedhost = RemoteCredentials("https://alice.ds1.seedhost.eu/rutorrent/plugins/httprpc/action.php", "alice", "client-secret")
        val client = TransmissionClient(seedhost)
        val directory = "/home2/alice/downloads/tv"
        val queriedUsualFolder = java.util.concurrent.atomic.AtomicBoolean()
        val access = FileAccessState()
        val binding = TransmissionRecoveryBinding(client, hash, directory) { ByteArray(0) }
        val transfer = RemoteTransfer(hash, "Public fixture", 10, 0, false, directory)
        if (saved) access.attempt = FileAccessAttempt(listOf(FileAccessStep.SERVER), FileAccessStep.SIGN_IN, failed = true)
        if (saved) access.status = "ds1.seedhost.eu:22 did not accept this password for alice."
        // The system's text size, which a dialog's own window follows too.
        org.robolectric.RuntimeEnvironment.setFontScale(text)
        rule.setContent { ChunksTheme { Surface { Column {
            RecoveryReviewPanel(binding, transfer,
                remember { RemoteFilesOwner("studio", "Studio", DetailCopyOwner(client) { true }) }, current = true,
                acquire = { false }, settle = {}, ownerCurrent = { true }, activity = { strip += it }, accountMatches = { true },
                login = { seedhost }, setup = { connected ->
                    val store = remember { store }
                    FileAccessRules(access, "studio", store)
                    FileAccessEditor("studio", "Studio", true, access, store, ::mappedTree, System::currentTimeMillis,
                        rememberRemotePathFolderPicker(), "checked", { queriedUsualFolder.set(true); directory },
                        proofs = { FileProofs.None("none") },
                        login = { seedhost }, ready = connected, recoveryDirectory = directory) { _, _, _ -> }
                })
        } } } }
        rule.onNodeWithText("Find moved or renamed files…").performClick()
        until { shown("Set up and search") }
        rule.onNodeWithText("Set up and search").assertIsDisplayed().performClick()
        until { shown("Contact SeedHost support") }
        assertTrue("Recovery already knows the selected folder", !queriedUsualFolder.get())
        rule.onNodeWithText("client-secret").assertDoesNotExist()
        rule.onNodeWithText("SHA256", substring = true).assertDoesNotExist()
        for (part in listOf("Confirm this is your server", "Contact SeedHost support", "Advanced manual setup")) {
            rule.onAllNodesWithText(part, substring = true)[0].performScrollTo().assertIsDisplayed()
            rule.onNodeWithTag(ChunksSemantics.MODAL).captureRoboImage("build/chunks-visual/recovery-$name-${part.take(4)}.png")
        }
    }

    @Test fun theSetupIsReadableOnAPhone() = look("phone", 1f, saved = false)

    @Test @Config(sdk = [35], qualifiers = "w320dp-h568dp")
    fun theSetupIsReachableOnANarrowScreenWithLargeText() = look("narrow", 1.8f, saved = true)
}
