package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.awaitAppShell
import androidx.compose.ui.test.onNodeWithTag
import io.github.gamesbyian.chunks.ChunksSemantics
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.media.ChunksMedia
import io.github.gamesbyian.chunks.media.MediaPrivacySettings
import org.junit.Before
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A typed local magnet draft survives a visit to All environments.
 * Nothing is added: the draft is only text in process memory.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class LocalAddDraftContinuityTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private lateinit var previousMediaSettings: MediaPrivacySettings

    @Before fun establishOfferedArtworkFixture() {
        rule.awaitAppShell()
        // This test requires the Add control to be offered. Prior tests may
        // have turned collection/display off in persistent preferences.
        val media = ChunksMedia.get(rule.activity)
        previousMediaSettings = media.loadSettings()
        media.updateSettings(previousMediaSettings.copy(
            showArtwork = true, downloadArtwork = true))
    }

    @After fun restoreArtworkFixture() {
        ChunksMedia.get(rule.activity).updateSettings(previousMediaSettings)
    }

    private fun openArtworkChoice() {
        // The control reads local disk settings asynchronously. Keep the real
        // visibility gate and wait for actual UI rather than clicking early.
        io.github.gamesbyian.chunks.AddFormActions.options(rule)
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Artwork & metadata").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Artwork & metadata").performScrollTo().performClick()
    }

    @Test fun artworkOptOutSurvivesAllEnvironmentsRoundTripWithoutAdding() {
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD)
            .performScrollTo().performTextInput("magnet:?xt=urn:btih:" + "b".repeat(40))
        openArtworkChoice()
        val choice = "Automatically identify and fetch artwork & metadata"
        rule.onNodeWithText(choice).performScrollTo().performClick().assertIsOff()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        // The app-owned disclosure stays open. Clicking its heading again
        // would close it and hide an otherwise unchanged opt-out.
        io.github.gamesbyian.chunks.AddFormActions.options(rule)
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText(choice).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText(choice).performScrollTo().assertIsOff()
    }

    @Test fun magnetDraftSurvivesAllEnvironmentsRoundTrip() {
        val draft = "magnet:?xt=urn:btih:" + "a".repeat(40) + "&dn=draft"
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD)
            .performScrollTo().performTextInput(draft)
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("draft").assertExists()
    }
}
