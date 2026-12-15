package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import org.junit.Assert.*
import org.junit.Test

class UnconfirmedSettingTest {
    @Test fun comparesFreshReadsWithoutAttributingTheChange() {
        for (result in listOf(null, SettingEditOutcome.Pending(5, "pending"), SettingEditOutcome.Uncertain("lost"))) {
            val check = requireNotNull(UnconfirmedSetting.after(result, "slots", 3, 5))
            fun report(value: Long?) = check.describe(check.field, { "$it slots" }, value)
            assertTrue("unavailable" in report(null))
            assertTrue("matches the previous" in report(3))
            assertTrue("matches the request" in report(5))
            assertTrue("remains unconfirmed" in report(5))
            assertTrue("Current 7 slots" in report(7))
            assertTrue("differs from both" in report(7))
        }
    }

    @Test fun noComparisonWhenVerifiedOrNotSent() {
        for (result in listOf(SettingEditOutcome.Verified(5), SettingEditOutcome.Unchanged(5),
            SettingEditOutcome.ChangedSinceReview(7), SettingEditOutcome.Refused("blocked"))) {
            assertNull(UnconfirmedSetting.after(result, "slots", 3, 5))
        }
    }
}
