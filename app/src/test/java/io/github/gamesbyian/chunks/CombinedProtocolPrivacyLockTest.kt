package io.github.gamesbyian.chunks

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.NewRemoteReadOnlyCapabilities
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Typed-client privacy lock parity at the screen: combined Transfers narrowed to one typed client
 * is that client's own view and sits behind its gate (invariant control
 * `combined-typed-client-view-ungated`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CombinedProtocolPrivacyLockTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val id = "be".repeat(32)
    private val hash = "12".repeat(20)
    private val profile = CombinedReadOnlyProtocolProfile(id, RemoteBackendKind.DELUGE, "Garage box", 1L) {
        val now = System.currentTimeMillis()
        CombinedReadOnlyProtocolReceipt(RemoteBackendKind.DELUGE,
            EnvironmentTransferSnapshot(EnvironmentId(id), EnvironmentAvailability.LIVE, true, now,
                listOf(UnifiedTransferObservation(UnifiedTransferKey.of(EnvironmentId(id), hash),
                    "SecretTitle", "SecretTitle", 100L, 500_000, started = true,
                    downloadBytesPerSecond = 0L, uploadBytesPerSecond = 0L, peers = null))),
            NewRemoteReadOnlyCapabilities.forBackend(RemoteBackendKind.DELUGE, EnvironmentId(id), now))
    }
    private val scope = requireNotNull(CombinedReadOnlyProtocolAdmission.privacyScope(profile))

    private fun policy(mode: TransferLockMode) {
        assertTrue(TransferPrivacyPolicyStore(context).setMode(scope, mode, true))
        assertTrue(TransferPrivacyRuntime.session.configure(scope, mode, true))
    }

    @After fun cleanup() = policy(TransferLockMode.NEVER)

    private fun showOwnView() = rule.setContent {
        ChunksTheme {
            CombinedTransfersScreen(server = null, savedProfiles = emptyList(), onOpenLocal = {},
                onOpenServer = null, onBack = {}, protocolProfiles = listOf(profile),
                scopeFocusRequest = id)
        }
    }

    @Test fun aLockedTypedClientsOwnViewShowsTheLockAndNeverItsJobs() {
        policy(TransferLockMode.ONCE_PER_PROCESS)
        showOwnView()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Deluge client locked").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("SecretTitle", substring = true).assertDoesNotExist()
    }

    @Test fun anUnprotectedTypedClientsOwnViewOffersItsPrivacyControls() {
        showOwnView()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Privacy & authentication").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Deluge client locked").assertDoesNotExist()
        // Positive control for the locked case: the same job really is read and shown.
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("SecretTitle", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun savedSettingsNeedFreshExactInventoryAndDiscardRetiredReads() {
        val reads = AtomicInteger()
        val late = CompletableDeferred<Unit>()
        val account = profile.copy(inspect = {
            when (reads.incrementAndGet()) {
                1 -> profile.inspect().copy(backend = RemoteBackendKind.TRANSMISSION)
                2 -> { late.await(); profile.inspect() }
                else -> profile.inspect()
            }
        })
        rule.setContent {
            if (savedSettingsReady(account)) Text("Exact settings opened")
        }
        fun waitFor(label: String) = rule.waitUntil(5_000) {
            rule.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val action = "Reconnect for settings"
        try {
            rule.waitForIdle()
            assertTrue(reads.get() == 0)
            rule.onNodeWithText(action).performClick()
            waitFor("Could not verify this saved client")
            rule.onNodeWithText("Exact settings opened").assertDoesNotExist()
            rule.onNodeWithText(action).performClick()
            rule.waitUntil(5_000) { reads.get() == 2 }
            rule.runOnIdle { TransferPrivacyRuntime.onForeground() }
            waitFor(action)
            late.complete(Unit)
            rule.onNodeWithText("Exact settings opened").assertDoesNotExist()
            rule.onNodeWithText(action).performClick()
            waitFor("Exact settings opened")
            rule.onNodeWithText("SecretTitle", substring = true).assertDoesNotExist()
            rule.runOnIdle { TransferPrivacyRuntime.onForeground() }
            waitFor(action)
            rule.onNodeWithText("Exact settings opened").assertDoesNotExist()
            assertTrue(reads.get() == 3)
        } finally {
            late.complete(Unit)
        }
    }

    @Test fun foregroundingRetiresAnInFlightReadWithoutBlockingTheNextManualRead() {
        val readCount = AtomicInteger()
        val oldRead = CompletableDeferred<Unit>()
        val client = profile.copy(inspect = {
            if (readCount.incrementAndGet() == 1) oldRead.await()
            profile.inspect()
        })
        rule.setContent {
            val inventory = rememberCombinedProtocolSources(listOf(client), setOf(client.environment),
                System.currentTimeMillis(), RemoteInventoryRefresh.MANUAL)
            Button(onClick = { inventory.reload(client.environment) }) { Text("Refresh exact client") }
            if (inventory.listings[client.environment]?.loading == true) Text("Reading inventory")
            if (inventory.sources.single().availability == EnvironmentAvailability.LIVE) Text("Verified inventory")
        }
        try {
            rule.onNodeWithText("Refresh exact client").performClick()
            rule.waitUntil(5_000) { readCount.get() == 1 }
            rule.onNodeWithText("Reading inventory").assertExists()
            rule.runOnIdle { TransferPrivacyRuntime.onForeground() }
            rule.waitUntil(5_000) { rule.onAllNodesWithText("Reading inventory").fetchSemanticsNodes().isEmpty() }
            oldRead.complete(Unit)
            rule.onNodeWithText("Verified inventory").assertDoesNotExist()
            rule.onNodeWithText("Refresh exact client").performClick()
            rule.waitUntil(5_000) { readCount.get() == 2 }
            rule.waitUntil(5_000) { rule.onAllNodesWithText("Verified inventory").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            oldRead.complete(Unit)
        }
    }

    private fun unlock() {
        // An unlocked protected scope is shown only on a device with a secure screen lock.
        org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))
            .setIsDeviceSecure(true)
        val session = TransferPrivacyRuntime.session
        val ticket = requireNotNull(session.beginUnlock(scope))
        assertTrue(session.finishUnlock(ticket, deviceAuthenticated = true))
    }

    @Test fun lockNowHidesTheClientsRowsAtOnceNotOnTheNextTick() {
        policy(TransferLockMode.ONCE_PER_PROCESS)
        unlock()
        showOwnView()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("SecretTitle", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        // Freeze time: the screen's own 10 s tick must not be what hides the rows.
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Lock now").performClick()
        repeat(3) { rule.mainClock.advanceTimeByFrame() }
        rule.onNodeWithText("SecretTitle", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Deluge client locked").assertExists()
    }

    @Test fun leavingTheClientsOwnViewRelocksEveryEntryButStayingDoesNot() {
        policy(TransferLockMode.EVERY_ENTRY)
        unlock()
        val shown = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                if (shown.value) CombinedTransfersScreen(server = null, savedProfiles = emptyList(),
                    onOpenLocal = {}, onOpenServer = null, onBack = {},
                    protocolProfiles = listOf(profile), scopeFocusRequest = id)
            }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("SecretTitle", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue("still unlocked while the view is open", TransferPrivacyRuntime.session.mayView(scope))
        rule.runOnIdle { shown.value = false }
        rule.waitForIdle()
        assertFalse("leaving the view relocks EVERY_ENTRY", TransferPrivacyRuntime.session.mayView(scope))
    }
}
