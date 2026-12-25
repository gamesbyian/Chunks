package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.AdvancedSetting
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ClientCannotTest {
    @get:Rule val rule = createComposeRule()

    @Test fun theListOpensOnRequestAndNamesTheClient() {
        rule.setContent { ClientCannotSection(RemoteBackendKind.ARIA2) }
        rule.onNodeWithText("Ban peers or use a blocklist").assertDoesNotExist()
        rule.onNodeWithText("What aria2 cannot do").assertExists()
        rule.onNodeWithTag(CLIENT_CANNOT_TAG).performClick()
        rule.onNodeWithText("Ban peers or use a blocklist").assertExists()
        rule.onNodeWithTag(CLIENT_CANNOT_TAG).performClick()
        rule.onNodeWithText("Ban peers or use a blocklist").assertDoesNotExist()
    }

    @Test fun everyClientHasAnswersAndNoneDeniesASettingThatChunksOffers() {
        for (kind in RemoteBackendKind.entries) {
            val answers = ClientCannot.of(kind)
            assertTrue("$kind", answers.isNotEmpty())
            assertEquals(answers.size, answers.map { it.what }.toSet().size)
        }
        val offered = Aria2Limit.entries.map { it.key } + AdvancedSetting.rTorrent.map { it.key }
        for (startupOnly in listOf("listen-port", "enable-dht", "disk-cache", "protocol.encryption", "dht.mode"))
            assertFalse(startupOnly, startupOnly in offered)
    }
}
