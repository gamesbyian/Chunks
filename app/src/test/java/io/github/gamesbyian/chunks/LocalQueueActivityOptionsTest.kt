package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.engine.LocalTransferState
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.util.concurrent.atomic.AtomicReference
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class LocalQueueActivityOptionsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun showsAutomaticJobsOnlyDuringReviewAndClearsOnPrivacyChange() {
        val policy = TransferPrivacyPolicyStore(ApplicationProvider.getApplicationContext())
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val automatic = LocalQueueActivity.Job(LocalTransferState.SEEDING, true, true, false,
            "generation", "Private job", "a".repeat(40))
        val snapshot = LocalQueueActivity(5, 0, -1, 1, false, false, listOf(automatic))
        val line = requireNotNull(snapshot.managedImpact()).single()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalQueueActivityOptions(read = { snapshot })
                }
            }
        }
        rule.onNodeWithText("Check queue activity").performClick()
        val change = "Change active seed limit"
        rule.waitUntil(5_000) { rule.onAllNodesWithText(change).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(line).assertDoesNotExist()
        rule.onNodeWithText(change).performScrollTo().performClick()
        rule.onNodeWithText("Review unlimited").performScrollTo().performClick()
        rule.onNodeWithText(line).performScrollTo().assertExists()
        rule.onNodeWithText("Copy queue limit review").assertExists()
        try {
            check(policy.setMode(scope, TransferLockMode.EVERY_ENTRY, false))
            rule.onNodeWithText(line).assertDoesNotExist()
            rule.onNodeWithText("Apply change").assertDoesNotExist()
            rule.onNodeWithText("Copy queue limit review").assertDoesNotExist()
        } finally {
            check(policy.setMode(scope, TransferLockMode.NEVER, true))
        }
    }

    @Test fun staleCountsAndCopyDisappearWhenTheFullRosterCannotBeRead() {
        val snapshot = AtomicReference<LocalQueueActivity?>(LocalQueueActivity(5, 0, -1, 1, false, false,
            listOf(
                LocalQueueActivity.Job(LocalTransferState.SEEDING, true, true, false),
                LocalQueueActivity.Job(LocalTransferState.DOWNLOADING, true, false, false),
                LocalQueueActivity.Job(LocalTransferState.DOWNLOADING_METADATA, false, false, false),
                LocalQueueActivity.Job(LocalTransferState.DOWNLOADING, false, false, true)
            )))
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalQueueActivityOptions(read = snapshot::get)
                }
            }
        }
        val check = rule.onNodeWithText("Check queue activity")
        check.assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy queue activity").fetchSemanticsNodes().isNotEmpty() }
        for (row in listOf("Downloads · 5", "Seeds · no automatic slots", "Overall · unlimited",
                "Checking · 1", "Downloading · 0", "Fetching metadata · 1", "Seeding · 0",
                "Paused under automatic management · 1", "Paused outside automatic management · 1",
                "Native errors across all groups · 1")) {
            rule.onNodeWithText(row).performScrollTo().assertExists()
        }
        snapshot.set(null)
        rule.onNodeWithText("Refresh queue limits").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Could not confirm queue limits for this client.").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Downloads · 5").assertDoesNotExist()
        rule.onNodeWithText("Copy queue activity").assertDoesNotExist()
    }
}
