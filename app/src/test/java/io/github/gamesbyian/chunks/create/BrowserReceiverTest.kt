package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.ChunksTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserReceiverTest {
    @get:Rule val rule = createComposeRule()

    @Test fun pausingRevokesTheCurrentReceiverApprovalWithoutErasingTheAddress() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val bytes = ByteArray(40_000)
        val request = TorrentMetainfoBuilder.Request("fixture.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("fixture.bin"), bytes.size.toLong()) { bytes.inputStream() }))
        val plan = requireNotNull(BrowserSeederExport.prepare(TorrentMetainfoBuilder.build(request), request))
        val page = "https://fixture.example/"
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        BrowserReceiver(plan) { true }
                    }
                }
            }
        }
        rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        rule.onNodeWithText("Set up a browser receiver link").performClick()
        rule.onNodeWithText("Browser peer address").performScrollTo().performTextInput(page)
        val trust = rule.onNodeWithText("I trust $page for this definition")
        trust.performScrollTo().performClick()
        rule.onNodeWithText("Copy browser setup link").assertExists()

        rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }

        trust.assertExists()
        rule.onNodeWithText(page).assertExists()
        rule.onNodeWithText("Copy browser setup link").assertDoesNotExist()
    }
}
