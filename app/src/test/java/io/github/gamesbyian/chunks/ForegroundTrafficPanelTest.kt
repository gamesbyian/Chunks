package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.rpc.ClientTrafficTotals
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundTrafficPanelTest {
    @get:Rule val rule = createComposeRule()
    private fun totals(bytes: Long) = ClientTrafficTotals(bytes, 10, ClientTrafficTotals.Scope.SESSION)

    @Test fun onlyConsecutiveComparableCountersGiveAChange() {
        val start = TrafficReading(100, totals(50))
        assertNull(TrafficReading(100, totals(60)).since(start))
        assertNull(TrafficReading(120, totals(49)).since(start))
        assertNull(TrafficReading(120, totals(60).copy(uploadedBytes = 9)).since(start))
        assertNull(TrafficReading(120, totals(60).copy(scope = ClientTrafficTotals.Scope.ALL_TIME)).since(start))
        assertTrue(requireNotNull(TrafficReading(2100, totals(60)).since(start)).contains("2 s"))
    }

    @Test fun explicitMeasurementIsDiscardedOnFailureOrAccountChange() {
        var calls = 0
        val owner = mutableStateOf("one")
        rule.setContent {
            ChunksTheme {
                ForegroundTrafficPanel(owner.value, "rTorrent", { true }) {
                    if (++calls == 2) null else totals(100)
                }
            }
        }
        assertEquals(0, calls)
        rule.onNodeWithText("Measure client traffic").performClick()
        rule.onNodeWithText("Global throttle counters", substring = true).assertExists()
        rule.onNodeWithText("Check traffic again").performClick()
        rule.onNodeWithText("No reliable traffic reading", substring = true).assertExists()
        rule.onNodeWithText("Measure client traffic").performClick()
        rule.onNodeWithText("Check traffic again").assertExists()
        rule.runOnIdle { owner.value = "two" }
        rule.onNodeWithText("Check traffic again").assertDoesNotExist()
        assertEquals(3, calls)
    }
}
