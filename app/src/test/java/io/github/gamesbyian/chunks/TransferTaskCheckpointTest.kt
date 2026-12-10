package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TransferTaskCheckpointTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val remote = EnvironmentId("b".repeat(64))
    private val localJob = row(EnvironmentSnapshots.LOCAL, "Device copy", 500_000, 15L)
    private val remoteJob = row(remote, "Remote copy", 300_000, 17L)

    @Test fun aCheckpointUsesExactEnvironmentAndKeepsChangedOrUnknownRegistrationsUnsettled() {
        val member = TransferTaskCheckpoint.Member.capture(localJob)
        assertEquals(TransferTaskCheckpoint.Current.Unavailable, member.reconcile(remoteJob))
        assertEquals(TransferTaskCheckpoint.Current.RegistrationUnknown, member.reconcile(localJob.copy(addedAtEpochMillis = null)))
        assertEquals(TransferTaskCheckpoint.Current.RegistrationChanged, member.reconcile(localJob.copy(addedAtEpochMillis = 16L)))
        val fresh = localJob.copy(progressPpm = 1_000_000)
        assertEquals(TransferTaskCheckpoint.Current.Observed(fresh, 1_000_000), member.reconcile(fresh))
        val checking = fresh.copy(checkingExistingData = true)
        assertEquals(TransferTaskCheckpoint.Current.Observed(checking, null), member.reconcile(checking))
    }

    @Test fun taskStoreRequiresTheReviewedVersionAndLeavesIndividualTransferOutcomesAlone() {
        val store = TransferOutcomeStore(context)
        val existing = TransferOutcome.start(1L).withGoal("Keep the independent job outcome", 2L)
        assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED,
            store.save("device-exact", localJob.key.infoHash, null, existing).status)
        val task = TransferTaskCheckpoint(UUID.randomUUID(), "Compare copies", "Read both files", 3, 3,
            listOf(TransferTaskCheckpoint.Member.capture(localJob), TransferTaskCheckpoint.Member.capture(remoteJob)))
        assertFalse(store.saveTasks(emptyList(), listOf(task)) { false })
        assertTrue(store.saveTasks(emptyList(), listOf(task)) { true })
        val reopened = TransferOutcomeStore(context)
        assertEquals(listOf(task), reopened.readTasks())
        assertFalse(reopened.saveTasks(emptyList(), emptyList()) { true })
        assertTrue(reopened.saveTasks(listOf(task), emptyList()) { true })
        assertEquals(existing, reopened.read("device-exact", localJob.key.infoHash).outcome)
    }

    @Test fun selectedTransfersSaveAndResumeOnlyWhileBothExactOwnersAreVisible() {
        val available = mutableStateOf(setOf(EnvironmentSnapshots.LOCAL, remote))
        val connected = mutableStateOf(true)
        val creating = mutableStateOf(true)
        val selected = listOf(localJob, remoteJob).associateBy(UnifiedTransferObservation::key)
        val opened = mutableListOf<UnifiedTransferKey>()
        var recoveries = 0
        rule.setContent {
            ChunksTheme {
                Column {
                    TransferTaskCheckpointControls(creationSelection = selected.keys.takeIf { creating.value },
                        current = { true }, mayShow = { it in available.value },
                        resolve = { key -> selected[key]?.takeIf {
                            key.environment in available.value && (key.environment != remote || connected.value)
                        } },
                        label = { it.value.take(8) }, onOpen = opened::add, onConnections = { recoveries++ })
                }
            }
        }
        rule.onNodeWithText("Save a task for selected transfers").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Task name").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Task name").performTextInput("Compare copies")
        rule.onNodeWithText("Next step").performTextInput("Read both files")
        rule.onNodeWithText("Save task checkpoint").performClick()
        rule.waitUntil(10_000) {
            TransferOutcomeStore(context).readTasks()?.singleOrNull()?.nextStep == "Read both files"
        }
        rule.runOnIdle { creating.value = false }
        rule.onNodeWithText("Task checkpoints").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Continue Compare copies").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Continue Compare copies").performClick()
        rule.onNodeWithText("Next step: Read both files").assertExists()
        rule.onNodeWithText("Open Remote copy on bbbbbbbb").performClick()
        assertEquals(listOf(remoteJob.key), opened)
        rule.runOnIdle { connected.value = false }
        rule.onNodeWithText("Next step: Read both files").assertExists()
        rule.onNodeWithText("Open Remote copy on bbbbbbbb").assertDoesNotExist()
        rule.onNodeWithText("Check task clients in Connections").performClick()
        assertEquals(1, recoveries)
        rule.runOnIdle { available.value = setOf(EnvironmentSnapshots.LOCAL) }
        rule.onNodeWithText("Next step: Read both files").assertDoesNotExist()
        rule.onNodeWithText("Open Remote copy on bbbbbbbb").assertDoesNotExist()
        rule.onNodeWithText("Some task checkpoints need an available, unlocked client.").assertExists()
        rule.onNodeWithText("Open Connections to recover a task").performClick()
        assertEquals(2, recoveries)
        assertEquals(listOf(remoteJob.key), opened)
        assertEquals("Read both files", TransferOutcomeStore(context).readTasks()?.single()?.nextStep)
    }

    private fun row(environment: EnvironmentId, title: String, progress: Int, addedAt: Long) = UnifiedTransferObservation(
        UnifiedTransferKey.of(environment, "a".repeat(40)), title, title, 1000L, progress,
        started = false, downloadBytesPerSecond = null, uploadBytesPerSecond = null, peers = null,
        addedAtEpochMillis = addedAt, metadataPending = false, checkingExistingData = false)
}
