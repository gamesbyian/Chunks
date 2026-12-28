package io.github.gamesbyian.chunks.visual

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.*
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Connections is a short list of clients; each client's subjects and each service has a place of its own. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w392dp-h800dp-xhdpi")
class ConnectionsDirectoryRenderTest {
    @get:Rule val rule = createComposeRule()

    private fun rtorrent(n: Int, name: String) = RememberedRemoteProfileRoster.Profile(
        RememberedRemoteProfileRoster.identityOf("https://box$n.test/RPC2", "reader"), name,
        RemoteCredentials("https://box$n.test/RPC2", "reader", "example-only"))

    private val protocolId = RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, "https://attic.test/", "reader", null).value
    private val protocol = RememberedRemoteProtocolProfiles.Profile(protocolId, RemoteBackendKind.QBITTORRENT, "Attic server",
        RemoteCredentials("https://attic.test/", "reader", "example-only"), null, 1)

    private fun show(theme: AppTheme, scale: Float = 1f, connected: Boolean = true, many: Int = 0) {
        val saved = listOf(rtorrent(1, "Seedbox"), rtorrent(2, "Studio")) + List(many) { rtorrent(it + 3, "Box ${it + 3}") }
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                ChunksTheme(theme) { Surface(color = ChunksColors.Background) {
                    ConnectionScreen(endpoint = "", username = "", secret = io.github.gamesbyian.chunks.SecretDraft(), error = null, loading = false,
                        rememberLogin = true, savedLoginPresent = true, savedProfiles = saved, credentialNotice = null,
                        connectedSessionName = if (connected) "Seedbox" else null, connectedProfileId = saved[0].id,
                        onRememberLogin = {}, onForgetLogin = {}, onSelectProfile = {}, onRenameProfile = { _, _ -> false },
                        onForgetProfile = {}, onLocalZipReview = {}, onInspectSnapshot = {}, onLocalEngine = {},
                        onEndpoint = {}, onUsername = {}, onConnect = {},
                        enableAdditionalProtocols = true, readOnlySavedProfiles = listOf(protocol))
                } }
            }
        }
        rule.waitForIdle()
    }
    private fun shoot(name: String) = rule.onRoot().captureRoboImage("build/chunks-visual/directory-$name.png")
    private fun reach(tag: String) = rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))

    @Test fun listsClientsUnderTheirHeadingAndServicesUnderTheirs() {
        show(AppTheme.DARK)
        shoot("dark")
        rule.onNodeWithText("Torrent clients").assertIsDisplayed()
        val add = rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).getUnclippedBoundsInRoot().bottom
        val heading = rule.onNodeWithText("Torrent clients").getUnclippedBoundsInRoot()
        assertTrue("the heading sits between Add and the clients", heading.top >= add &&
            heading.bottom <= rule.onNodeWithText("Seedbox").getUnclippedBoundsInRoot().top)
        for (tool in ConnectionTool.available(true)) {
            reach(tool.tag)
            rule.onNodeWithTag(tool.tag).assertHeightIsAtLeast(48.dp).performClick()
            rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).assertDoesNotExist()
            rule.onNodeWithText("Torrent clients").assertDoesNotExist()
            shoot("tool-${tool.name.lowercase()}")
            rule.onNodeWithText("Connections").performClick()
        }
        rule.onNodeWithText("Torrent clients").assertIsDisplayed()
    }

    @Test fun light() { show(AppTheme.LIGHT); shoot("light") }
    @Test @Config(qualifiers = "w320dp-h700dp-xhdpi") fun narrowLargeText() { show(AppTheme.DARK, 2f); shoot("large") }

    /** Scrolled clients never show above the pinned button, and it hides nothing it does not cover fully. */
    @Test fun thePinnedAddButtonStaysAtTheVeryTop() {
        show(AppTheme.DARK, many = 9)
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Box 9"))
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).assertIsDisplayed().assertTopPositionInRootIsEqualTo(6.dp)
        shoot("scrolled")
    }

    @Test fun aClientsSettingsOpenOneSubjectAtATime() {
        show(AppTheme.DARK)
        rule.onNodeWithTag("connection-settings-" + rtorrent(1, "Seedbox").id).performClick()
        rule.onNodeWithText("Client settings").assertIsDisplayed()
        shoot("settings")
        reach("client.section.Background checks")
        rule.onNodeWithText("Background checks").performClick()
        rule.onNodeWithText("When downloads finish").performScrollTo().performClick()
        rule.onNodeWithText("About background checks").assertDoesNotExist()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("About completion rules")).fetchSemanticsNodes().isNotEmpty() }
        shoot("settings-open")
    }

    @Test fun anotherKindOfClientHasTheSameSubjects() {
        show(AppTheme.LIGHT, connected = false)
        reach("protocol-profile-manage-$protocolId")
        rule.onNodeWithTag("protocol-profile-manage-$protocolId").performClick()
        shoot("settings-qbittorrent")
        for (subject in listOf("Background checks", "When downloads finish"))
            rule.onNodeWithText(subject).performScrollTo().assertIsDisplayed()
    }
}
