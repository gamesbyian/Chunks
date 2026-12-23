package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MultiJobTasksPanelTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val hash = "ab".repeat(20)
    private val local = EnvironmentSnapshots.LOCAL

    @Before @After fun clean() {
        File(app.noBackupFilesDir, "multi-job-tasks").delete()
        TransferActionStore.shared(app).run { clear(); setEnabled(true) }
    }

    private fun tap(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test fun aRequiredDeliveryIsMetByItsOwnConfirmationAndNotByATick() {
        val key = UnifiedTransferKey.of(local, hash)
        MultiJobStore(app.noBackupFilesDir).save(emptyList(),
            listOf(MultiJobTask("Film night", "Deliver it", listOf(TaskJob(key, TaskJob.ownerOf("scope"))))))
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MultiJobTasksPanel(emptySet(), emptyList(), emptyMap(), mapOf(local to "scope"), mapOf(local to "Local"), { true }) {}
            }
        }
        tap("Saved tasks and next steps")
        tap("Film night")
        tap("Choose required results for job 1…")
        tap("Files delivered to your server")
        compose.waitUntil(5_000) { MultiJobStore(app.noBackupFilesDir).read().single().jobs.single().requirement }
        compose.onNodeWithText("Mark goal done myself").performScrollTo().assertIsNotEnabled()
        val record = "Record new receipts across all pages"
        TransferActionLog.finished(local.value, hash, TransferActionKind.DELIVER, TransferActionResult.UNCERTAIN)
        compose.waitForIdle()
        compose.onNodeWithText(record).performScrollTo().assertIsNotEnabled()
        TransferActionLog.finished(local.value, hash, TransferActionKind.DELIVER, TransferActionResult.VERIFIED)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(record) and androidx.compose.ui.test.isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        tap(record)
        compose.waitUntil(5_000) { MultiJobStore(app.noBackupFilesDir).read().single().ready }
        compose.onNodeWithText("Mark goal done myself").performScrollTo().assertIsEnabled()
        assertTrue(!MultiJobStore(app.noBackupFilesDir).read().single().marked)
    }
}
