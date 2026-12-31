package io.github.gamesbyian.chunks

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.TransferMove.Direction
import io.github.gamesbyian.chunks.model.TransferMove.Observation
import io.github.gamesbyian.chunks.model.TransferMove.Stage
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real installed Compose control. No RPC, payload writer or source Remove is injected. */
@RunWith(AndroidJUnit4::class)
class OrphanMoveRecoveryPanelInstrumentedTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val store get() = TransferMoveStore(context)
    private val hash = "ae".repeat(20)
    private val scopeA = "https://a.example/RPC2\u0000account-a"
    private val scopeB = "https://b.example/RPC2\u0000account-b"
    private fun move(alias: String) = TransferMove.start(
        Direction.LOCAL_TO_SERVER, hash, "Orphan episode",
        TransferMoveStore.scopeDigest(alias), "seed.example", sourceReviewToken = "native:123"
    ).copy(stage = Stage.SOURCE_REMOVAL_UNCERTAIN)

    @After fun cleanup() {
        // Delete only these test-created exact records. Never clear all journals.
        listOf(scopeA, scopeB).forEach { alias ->
            store.get(Direction.LOCAL_TO_SERVER, hash, TransferMoveStore.scopeDigest(alias))
                ?.let { store.remove(it) }
        }
    }

    private fun checkButton() = rule.onNodeWithText("Check original job (read-only)")

    private fun waitForJournal() {
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Check original job (read-only)").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Composable
    private fun RecoveryPanel(
        direction: Direction,
        serverAliasScope: String,
        visibleSourceHashes: List<String>,
        enabled: Boolean,
        observeSource: suspend (String) -> Observation,
        onChanged: () -> Unit
    ) {
        val digest = TransferMoveStore.scopeDigest(serverAliasScope)
        val journal = remember { store }
        val records = rememberMoveJournal(journal, direction, digest)
        OrphanMoveRecoveryPanel(journal, direction, digest, records, visibleSourceHashes, enabled, observeSource, onChanged)
    }

    @Test fun noTorrentMutationAndTwoIndependentAbsenceReadsBeforeJournalCleanup() {
        val a = move(scopeA)
        val b = move(scopeB)
        assertTrue(store.save(a))
        assertTrue(store.save(b))
        val reads = AtomicInteger()
        val changed = mutableIntStateOf(0)
        rule.setContent {
            MaterialTheme {
                RecoveryPanel(
                    direction = Direction.LOCAL_TO_SERVER, serverAliasScope = scopeA,
                    visibleSourceHashes = emptyList(), enabled = true,
                    observeSource = { reads.incrementAndGet(); Observation.Absent },
                    onChanged = { changed.intValue++ }
                )
            }
        }
        waitForJournal()
        rule.onNodeWithText("Clear only this Move reminder").assertDoesNotExist()
        assertEquals(a, store.get(Direction.LOCAL_TO_SERVER, hash, a.serverScopeDigest))
        checkButton().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Clear only this Move reminder").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, reads.get())
        assertEquals(a, store.get(Direction.LOCAL_TO_SERVER, hash, a.serverScopeDigest))
        rule.onNodeWithText("Clear only this Move reminder").performClick()
        rule.waitUntil(10_000) {
            store.get(Direction.LOCAL_TO_SERVER, hash, a.serverScopeDigest) == null
        }
        assertEquals("Only the two explicit independent observations are allowed", 2, reads.get())
        assertEquals(b, store.get(Direction.LOCAL_TO_SERVER, hash, b.serverScopeDigest))
        // Storage commit precedes the Compose onChanged callback; waiting for
        // durable absence alone races the UI dispatcher after withContext(IO).
        // Require the UI to observe exactly one completion as a separate gate.
        rule.waitUntil(10_000) { changed.intValue == 1 }
        assertEquals(1, changed.intValue)
        // There is no Remove, Add or Stop/Start handler in this UI.
    }

    @Test fun reappearingOriginalJobPreventsJournalCleanupAndKeepsBothAccounts() {
        val a = move(scopeA)
        val b = move(scopeB)
        assertTrue(store.save(a))
        assertTrue(store.save(b))
        val reads = AtomicInteger()
        rule.setContent {
            MaterialTheme {
                RecoveryPanel(
                    direction = Direction.LOCAL_TO_SERVER, serverAliasScope = scopeA,
                    visibleSourceHashes = emptyList(), enabled = true,
                    observeSource = { if (reads.incrementAndGet() == 1) Observation.Absent
                        else Observation.Present },
                    onChanged = { error("A reappearing source cannot retire a journal") }
                )
            }
        }
        waitForJournal()
        checkButton().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Clear only this Move reminder").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Clear only this Move reminder").performClick()
        rule.waitUntil(10_000) { reads.get() == 2 }
        assertEquals(a, store.get(Direction.LOCAL_TO_SERVER, hash, a.serverScopeDigest))
        assertEquals(b, store.get(Direction.LOCAL_TO_SERVER, hash, b.serverScopeDigest))
    }

    @Test fun changingAccountInvalidatesPriorAbsenceConfirmationEvenForSameHash() {
        val a = move(scopeA)
        val b = move(scopeB)
        assertTrue(store.save(a))
        assertTrue(store.save(b))
        val active = mutableStateOf(scopeA)
        rule.setContent {
            MaterialTheme {
                RecoveryPanel(
                    direction = Direction.LOCAL_TO_SERVER, serverAliasScope = active.value,
                    visibleSourceHashes = emptyList(), enabled = true,
                    observeSource = { Observation.Absent }, onChanged = {}
                )
            }
        }
        waitForJournal()
        checkButton().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Clear only this Move reminder").fetchSemanticsNodes().isNotEmpty()
        }
        rule.runOnUiThread { active.value = scopeB }
        rule.waitForIdle()
        rule.onNodeWithText("Clear only this Move reminder").assertDoesNotExist()
        assertEquals(a, store.get(Direction.LOCAL_TO_SERVER, hash, a.serverScopeDigest))
        assertEquals(b, store.get(Direction.LOCAL_TO_SERVER, hash, b.serverScopeDigest))
    }

    @Test fun lateSecondReadCannotClearAfterAccountChange() {
        val a = move(scopeA)
        val b = move(scopeB)
        assertTrue(store.save(a))
        assertTrue(store.save(b))
        val active = mutableStateOf(scopeA)
        val reads = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        rule.setContent {
            MaterialTheme {
                RecoveryPanel(Direction.LOCAL_TO_SERVER, active.value, emptyList(), true,
                    observeSource = {
                        if (reads.incrementAndGet() == 2) withContext(NonCancellable) {
                            release.await()
                            returned.complete(Unit)
                        }
                        Observation.Absent
                    },
                    onChanged = { error("A late read cannot retire a different review") })
            }
        }
        try {
            waitForJournal()
            checkButton().performClick()
            rule.waitUntil(10_000) {
                rule.onAllNodesWithText("Clear only this Move reminder").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Clear only this Move reminder").performClick()
            rule.waitUntil(10_000) { reads.get() == 2 }
            rule.runOnUiThread { active.value = scopeB }
            waitForJournal()
            rule.onNodeWithText("Clear only this Move reminder").assertDoesNotExist()
        } finally {
            release.complete(Unit)
        }
        rule.waitUntil(10_000) { returned.isCompleted }
        assertEquals(a, store.get(Direction.LOCAL_TO_SERVER, hash, a.serverScopeDigest))
        assertEquals(b, store.get(Direction.LOCAL_TO_SERVER, hash, b.serverScopeDigest))
    }
}
