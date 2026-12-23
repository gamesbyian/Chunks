package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LocalFolderDeliveryPanelTest {
    @get:Rule val compose = createComposeRule()
    private val hash = "a".repeat(40)
    private val app get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun clean() = LocalFolderDeliveries.restart()
    @After fun forget() { LocalFolderDeliveries.forget(app, hash); LocalFolderDeliveries.restart() }

    private fun row(progress: Int) = LocalTransferStatus(infoHash = hash, name = "Show", state = LocalTransferState.DOWNLOADING,
        stopped = false, progressPpm = progress, wantedBytes = 10, doneBytes = 5, payloadDownloadedBytes = 0,
        payloadUploadedBytes = 0, peers = 0, metadataKnown = true,
        savePath = "/tmp", error = null, addedAtEpochMillis = 7, nativeReviewToken = "token")

    private fun type(tag: String, value: String) =
        compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.$tag").performScrollTo().performTextReplacement(value)

    @Test fun aRuleNeedsAnExactServerAndPasswordAndCanBeEnded() {
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LocalFolderDeliveryPanel(row(500_000)) } }
        compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.open").performClick()
        val confirm = compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.confirm")
        type("server", "nas.example:2222")
        type("user", "me")
        type("root", "/srv/media")
        type("password", "secret")
        confirm.assertIsNotEnabled()
        type("pin", "SHA256:" + "A".repeat(43))
        type("folder", "../out")
        confirm.assertIsNotEnabled()
        type("folder", "Show")
        confirm.performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { LocalFolderDeliveries.rules[hash] != null }
        compose.onNodeWithText("Waiting for the download to finish").assertExists()
        assertEquals("Show", LocalFolderDeliveries.rules[hash]?.folder)
        compose.onNodeWithText("End this delivery").performScrollTo().performClick()
        compose.waitUntil(5_000) { LocalFolderDeliveries.rules.isEmpty() }
        assertTrue(java.io.File(app.noBackupFilesDir, "folder-deliveries").listFiles().orEmpty().isEmpty())
    }
}
