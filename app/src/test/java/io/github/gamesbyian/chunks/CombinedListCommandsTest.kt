package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.combined.CombinedAccess
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CombinedListCommandsTest {
    private fun identity(session: Any) = CombinedAccess(null, emptyList(), emptyList(), true, null, emptyMap(), emptySet(), emptyMap())
        .batchIdentity(session, 0)
    private val latest = mutableStateOf(identity("first sign-in"))
    private val controls = CombinedBatchViewControls()
    private val reviewed = CombinedReviewedView(latest.value, latest, TransferPrivacyPolicyStore.revision,
        TransferPrivacyRuntime.lifecycleRevision, TransferPrivacyRuntime.visibilityRevision)
    private var connected = 0
    private var reloads = 0
    private var whileConnected = {}
    /** Each command opens one connection, which then fails: its report is a line that says so. */
    private val client = CombinedReadOnlyProtocolProfile("a".repeat(64), RemoteBackendKind.QBITTORRENT, "Box", 1,
        operations = { connected++; whileConnected(); error("no reply") }) { error("not read here") }
    private val row = UnifiedTransferObservation(UnifiedTransferKey.of(client.environment, "c".repeat(40)), "n", "n", 1, 0, true,
        null, null, null)

    private fun commands(scope: CoroutineScope) = CombinedListCommands(ApplicationProvider.getApplicationContext(), scope, controls,
        LocalCapacityDialog(), reviewed, CombinedListScope(listOf(EnvironmentTransferSnapshot(client.environment,
            EnvironmentAvailability.LIVE, true, System.currentTimeMillis(), listOf(row))), null, null,
            mapOf(client.environment to "Box"), emptyMap(), emptyMap(), listOf(client), setOf(client.environment),
            CombinedProtocolSources(emptyList(), emptyMap(), { reloads++ }, {})) { true }) { null }

    /** Returns once every command that [use] gave has ended. */
    private fun run(use: (CombinedListCommands) -> Unit) = runBlocking { coroutineScope { use(commands(this)) } }

    @Test fun aSelectionReportsOnceAndIsThenCleared() {
        controls.selected = setOf(row.key)
        whileConnected = { assertTrue(controls.batchRunning) }
        run { it.startOrStopSelected(start = false) }
        assertEquals(1, connected)
        assertEquals(1, reloads)
        assertFalse(controls.batchRunning)
        assertTrue(controls.selected.isEmpty())
        assertTrue(controls.batchResult.isNotEmpty())
    }

    @Test fun anAnswerForAnEarlierSignInIsNotShownToTheNext() {
        run { it.startOrStop(row.key, start = false) }
        assertTrue(controls.quickResults.getValue(row.key).isNotEmpty())
        whileConnected = { latest.value = identity("second sign-in") }
        run { it.startOrStop(row.key, start = false) }
        assertEquals(2, connected)
        assertNull(controls.quickResults[row.key])
        assertEquals("the earlier account is not read again", 1, reloads)
    }

    @Test fun aCommandQueuedBehindAnAccountSwitchIsNeverSent() {
        controls.selected = setOf(row.key)
        run {
            it.startOrStopSelected(start = false)
            latest.value = identity("second sign-in")
        }
        assertEquals(0, connected)
    }

    @Test fun leavingTheAppEndsNewCommandsButNotTheRecordOfOneAlreadySent() {
        assertTrue(reviewed.mayShow())
        TransferPrivacyRuntime.onBackground()
        assertTrue(reviewed.sameOwner())
        assertFalse(reviewed.mayAct())
        assertFalse(reviewed.mayShow())
    }
}
