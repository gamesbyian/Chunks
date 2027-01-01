package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A search is asked for before it starts, and one that cannot begin still ends in words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
class RemoteRecoverySearchDialogTest {
    @get:Rule val rule = createComposeRule()

    @Test fun theDialogStartsNothingAndARefusedSearchStaysReported() {
        val hash = "a".repeat(40)
        val client = TransmissionClient(RemoteCredentials("https://fixture.example/transmission/rpc", "demo", "fixture"))
        val transfer = RemoteTransfer(hash, "Public fixture", 10, 0, false, "/data")
        val published = mutableListOf<StripItem?>()
        // The list this review was opened from is no longer current.
        rule.setContent { ChunksTheme { Surface { Column {
            RecoveryReviewPanel(TransmissionRecoveryBinding(client, hash, "/data") { ByteArray(0) }, transfer,
                RemoteFilesOwner("studio", "Studio", DetailCopyOwner(client) { true }), current = false,
                acquire = { false }, settle = {}, ownerCurrent = { true }, activity = { published += it },
                accountMatches = { true })
        } } } }
        rule.onNodeWithText("Find moved or renamed files…").performClick()
        rule.onNodeWithText("Standard search").assertExists()
        rule.onNodeWithText("Extended search").performClick()
        assertTrue(published.filterNotNull().isEmpty())
        rule.onNodeWithText("Search").performClick()
        rule.waitForIdle()
        val last = published.last()!!
        assertEquals("Refresh the transfer list, then search again.", last.text)
        assertTrue(last.problem && !last.running && last.dismiss != null)
        rule.onNodeWithText("Refresh the transfer list, then search again.").assertExists()
    }
}
