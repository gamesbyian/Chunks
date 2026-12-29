package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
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
