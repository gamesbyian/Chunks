package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A local transfer's exported .torrent only primes the server Add review. */
@RunWith(AndroidJUnit4::class)
class ServerHandoffReviewInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val torrent = ("d8:announce32:https://tracker.example/announce4:info" +
        "d6:lengthi5e4:name14:local-file.txt12:piece lengthi16384e" +
        "6:pieces20:01234567890123456789ee").toByteArray()

    @Test fun localDocumentIsDisclosedConsumedOnceAndNeverSubmittedAutomatically() {
        var pending by mutableStateOf<ByteArray?>(torrent)
        var consumed = 0
        var mutations = 0
        // This fixture models one connected client. Recreating it during the
        // consumed-source recomposition represents a different unscoped client
        // and deliberately resets the fallback review's authority.
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:1/RPC2", "", ""))
        rule.setContent {
            MaterialTheme {
                VerifiedAddScreen(
                    remote,
                    magnet = "", destination = "/home/dev/chunks-public-test",
                    onMagnet = {}, onDestination = {}, onBack = {}, onComplete = {},
                    onMutationStarted = { mutations++; true }, onMutationSettled = {},
                    initialTorrent = pending,
                    claimInitialTorrent = {
                        consumed++
                        pending = null
                        true
                    }
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("local-file.txt", substring = true).assertExists()
        // The private-tracker disclosure sits with the other details of the reviewed document.
        rule.onNodeWithText("Additional options").performScrollTo().performClick()
        rule.onNodeWithText("This .torrent was prepared on this device", substring = true).assertExists()
        rule.onNodeWithText("may contain private passkeys", substring = true).assertExists()
        assertEquals(1, consumed)
        assertEquals("Prefilling the review must not start any server mutation", 0, mutations)
    }
}
