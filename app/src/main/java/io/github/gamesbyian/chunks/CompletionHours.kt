package io.github.gamesbyian.chunks

import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import java.time.LocalTime

/** UTC wall-clock minutes at observation. The interval includes its start and excludes its end. */
internal data class CompletionHours(val start: LocalTime, val end: LocalTime) {
    init {
        require(start != end && listOf(start, end).all { it.second == 0 && it.nano == 0 })
    }

    fun includes(time: LocalTime) = if (start < end) time >= start && time < end else time >= start || time < end
    override fun toString() = "$start-$end"

    companion object {
        private val minute = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
        fun time(text: String): LocalTime? = text.takeIf(minute::matches)?.let { LocalTime.parse(it) }
        fun parse(text: String): CompletionHours? {
            if (text.length != 11 || text[5] != '-') return null
            val from = time(text.take(5)) ?: return null
            val until = time(text.takeLast(5)) ?: return null
            return if (from == until) null else CompletionHours(from, until)
        }
    }
}

@Composable
internal fun CompletionHoursField(text: String, enabled: Boolean, edit: (String) -> Unit) {
    OutlinedTextField(text, { edit(it.take(12)) }, singleLine = true, enabled = enabled,
        isError = text.isNotEmpty() && CompletionHours.parse(text) == null,
        label = { Text("Time observed in UTC (optional)") },
        supportingText = { Text("For example, 22:00-06:00 includes 22:00 and ends before 06:00 UTC. " +
            "Use different start and end times. The rule checks once when observed and never waits for the next window.") })
}
