package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.*
import java.time.DayOfWeek
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class WeeklyTransferReviewTest {
    private val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    private val local = EnvironmentSnapshots.LOCAL
    private val rule = WeeklyTransferReview(UUID.randomUUID(), DayOfWeek.MONDAY, false, 1)
    private val now = 4 * WeeklyTransferReview.DAY + 1000L
    private val stopped = UnifiedTransferObservation(UnifiedTransferKey.of(local, "a".repeat(40)),
        "Example", "Example", 5, 0, false, null, null, null)
    private val snapshot = EnvironmentTransferSnapshot(local, EnvironmentAvailability.LIVE, true, now, listOf(stopped))

    @Test fun sameDayFreshLocalOnlyAndNoMissedWeekReplay() {
        assertEquals(1, rule.matches(snapshot, now))
        assertNull(rule.copy(minimum = 2).matches(snapshot, now))
        assertNull(rule.copy(attention = true).matches(snapshot, now))
        assertEquals(1, rule.copy(attention = true).matches(snapshot.copy(transfers = listOf(stopped.copy(hasError = true))), now))
        assertNull(rule.matches(snapshot.copy(transfers = listOf(stopped.copy(started = null))), now))
        assertNull(rule.matches(snapshot.copy(inventoryComplete = false), now))
        assertNull(rule.matches(snapshot.copy(availability = EnvironmentAvailability.STALE), now))
        assertNull(rule.matches(snapshot.copy(observedAtEpochMillis = now - 2000), now))
        assertNull(rule.matches(snapshot, now + 16000))
        val tomorrow = now + WeeklyTransferReview.DAY
        assertNull(rule.matches(snapshot.copy(observedAtEpochMillis = tomorrow), tomorrow))
    }

    @Test fun persistedDismissalDoesNotClaimAnotherWeekOrOverwriteRevocation() {
        val store = WeeklyTransferReview
        assertTrue(store.change(context, null, rule) { true })
        assertEquals(rule, store.read(context))
        val handled = rule.copy(handled = 4)
        assertFalse(store.change(context, rule, handled) { false })
        assertTrue(store.change(context, rule, handled) { true })
        val restored = requireNotNull(store.read(context))
        assertNull(restored.matches(snapshot, now))
        val next = now + 7 * WeeklyTransferReview.DAY
        assertEquals(1, restored.matches(snapshot.copy(observedAtEpochMillis = next), next))
        assertTrue(store.change(context, handled, null) { true })
        assertFalse(store.change(context, handled, handled.copy(handled = 11)) { true })
        assertNull(store.read(context))
    }
}
