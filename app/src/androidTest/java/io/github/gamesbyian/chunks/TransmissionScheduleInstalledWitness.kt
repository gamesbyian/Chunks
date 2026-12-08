package io.github.gamesbyian.chunks

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import io.github.gamesbyian.chunks.rpc.NativeSchedule
import io.github.gamesbyian.chunks.rpc.ScheduleField
import io.github.gamesbyian.chunks.rpc.ScheduleTarget
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Exercises the open exact-client Connections settings with an independent disposable daemon read. */
internal fun verifyInstalledTransmissionScheduleDays(rule: ComposeTestRule, witness: TransmissionClient) {
    val original = runBlocking { requireNotNull(witness.nativeSchedule()) }
    val inventory = runBlocking { witness.torrents().map { it.hash }.toSet() }
    val weekdays = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
    val usual = NativeSchedule.Days.Specific(listOf(2, 4))
    val days = if (original.days == usual) NativeSchedule.Days.Specific(listOf(1, 3)) else usual
    val expected = original.copy(days = days)
    val priorDays = when (val value = original.days) {
        NativeSchedule.Days.EveryDay -> (1..7).toSet()
        NativeSchedule.Days.Weekdays -> (1..5).toSet()
        NativeSchedule.Days.Weekends -> setOf(6, 7)
        is NativeSchedule.Days.Specific -> value.isoDays.toSet()
    }
    fun activate(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and isEnabled())
    activate("Change days")
    weekdays.forEachIndexed { index, name ->
        val day = index + 1
        val previouslySelected = day in priorDays
        val initial = hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.Selected, previouslySelected)
        rule.waitUntil(5_000) { rule.onAllNodes(initial).fetchSemanticsNodes().size == 1 }
        if (previouslySelected != (day in days.isoDays)) activate(name)
    }
    activate("Review days")
    assertEquals("Choosing and reviewing days sent no write", original, runBlocking { witness.nativeSchedule() })
    try {
        activate("Apply change")
        rule.waitUntil(30_000) {
            rule.onAllNodes(hasText("Changed: the client now reports the new speed schedule setting."))
                .fetchSemanticsNodes().size == 1
        }
        assertEquals("Only the daemon's selected day set changed", expected, runBlocking { witness.nativeSchedule() })
    } finally {
        runBlocking {
            val observed = requireNotNull(witness.nativeSchedule())
            if (observed == expected) {
                val restored = ClientScheduleEditor(witness).apply(observed, ScheduleField.DAYS, ScheduleTarget.Days(original.days))
                assertTrue(restored is SettingEditOutcome.Verified)
            }
            assertEquals("The disposable daemon's original schedule was restored", original, witness.nativeSchedule())
            assertEquals("The schedule edit preserved unrelated jobs", inventory, witness.torrents().map { it.hash }.toSet())
        }
    }
}
