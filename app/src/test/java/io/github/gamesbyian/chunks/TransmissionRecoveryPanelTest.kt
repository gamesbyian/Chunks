package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi", fontScale = 2f)
class TransmissionRecoveryPanelTest {
    @get:Rule val rule = createComposeRule()

    @Test fun selectionKeepsSeparateReviewWhenFirstTransferBecomesIneligible() {
        val first = RemoteTransfer("a".repeat(40), "First transfer", 10, 0, false, "/first")
        val second = RemoteTransfer("b".repeat(40), "Second transfer", 20, 0, false, "/second")
        val rows = mutableStateOf(listOf(first, second))
        val selection = rows.value.map { UnifiedTransferKey.of(EnvironmentId("studio"), it.hash) }.toSet()
        rule.setContent {
            ChunksTheme { Surface {
                SelectedRecoveryReview("transmission", rows.value, selection, true, null) { row, eligible ->
                    Text("${row.name} · ${if (eligible) "eligible" else "unavailable"}")
                }
            } }
        }
        rule.onNodeWithText("Find moved files for selected transfers…").performClick()
        rule.onNodeWithText("First transfer · eligible").assertExists()
        rule.runOnIdle { rows.value = listOf(second) }
        rule.onNodeWithText("First transfer · unavailable").assertExists()
        rule.onNodeWithText("Next transfer").performClick()
        rule.onNodeWithText("Second transfer · eligible").assertExists()
    }

    @Test fun originalDefinitionAndFileAccessAreAvailableInStorageAtLargeText() {
        val client = TransmissionClient(RemoteCredentials("https://fixture.example/transmission/rpc", "demo", "fixture"))
        val owner = DetailCopyOwner(client) { true }
        rule.setContent { ChunksTheme { Surface {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TransmissionRecoveryPanel(client, "a".repeat(40), "studio", "Transmission", "/data",
                    true, owner, { false }, {}, { true }, null, {}, { false }, {})
            }
        } } }
        rule.onNodeWithText("Find moved or renamed files…").assertIsEnabled()
        rule.onRoot().captureRoboImage("build/chunks-visual/transmission-recovery-360-200pct.png")
        rule.onNodeWithText("File access…").performClick()
        rule.onNodeWithText("Choose a completed transfer’s .torrent").assertIsEnabled()
    }
}
