package io.github.gamesbyian.chunks

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CombinedTransferSearchTest {
    @get:Rule val rule = createComposeRule()

    @Test fun progressPollKeepsSettledSearchMembershipAndUpdatesCurrentRows() {
        val environment = EnvironmentId("fixture")
        val rows = (1..130).map { index ->
            val key = UnifiedTransferKey.of(environment, index.toString(16).padStart(40, '0'))
            val name = if (index == 130) "The.Office.S02E04" else "Other $index"
            UnifiedTransferObservation(key, name, name, 1000, 0, true, 0, 0, 0)
        }
        val original = EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1, rows)
        val source = mutableStateOf(original)
        val justPolled = AtomicBoolean()
        val pendingDuringPoll = AtomicBoolean()
        val resultRow = AtomicReference<UnifiedTransferObservation?>()
        rule.setContent {
            val result = rememberCombinedTransferSearch(
                listOf(source.value), UnifiedTransferQuery(search = "offcie S02E04"), emptyMap())
            SideEffect {
                if (justPolled.get() && result == null) pendingDuringPoll.set(true)
                resultRow.set(result?.transfers?.singleOrNull())
            }
        }
        rule.waitUntil(10_000) { resultRow.get()?.key == rows.last().key }

        rule.runOnIdle {
            justPolled.set(true)
            source.value = original.copy(transfers = rows.map { it.copy(progressPpm = 100_000) })
        }
        rule.waitUntil(10_000) { resultRow.get()?.progressPpm == 100_000 }

        assertEquals(rows.last().key, resultRow.get()?.key)
        // The selected-file panel depends on a settled result. A pure progress poll
        // must not take it out of composition and cancel an independent metadata read.
        assertFalse(pendingDuringPoll.get())
    }
}
