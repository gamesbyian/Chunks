package io.github.gamesbyian.chunks

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionResult

internal const val CHANGE_CAUSES_TAG = "chunks.changes.causes"

/**
 * O034: a likely reason for a change that was seen, worked out from the commands recorded for the same exact transfer.
 * It is a guess from their order in time and is always shown as one. Nothing is stored, and no command is repeated.
 */
internal object TransferChangeCauses {
    private const val WINDOW_MS = 60L * 60 * 1000
    private const val SHOWN = 10
    private val RUN = setOf(TransferActionKind.START, TransferActionKind.STOP, TransferActionKind.ADD, TransferActionKind.SMART_SEEDING)
    private val FILES = setOf(TransferActionKind.FILE_PRIORITY, TransferActionKind.RECHECK, TransferActionKind.LOCATION,
        TransferActionKind.MOVE_FILES, TransferActionKind.DELETE_FILES, TransferActionKind.FINISH_IN_ORDER)

    /** [causes] can bring the change about; the newest command of all in [deciding] settles which one did. */
    private class Rule(val causes: Set<TransferActionKind>, val deciding: Set<TransferActionKind> = causes)

    /** Changes that a transfer makes by itself, such as finishing, have no rule and get no line. */
    private val rules = mapOf(
        "Started" to Rule(RUN - TransferActionKind.STOP, RUN),
        "Stopped" to Rule(setOf(TransferActionKind.STOP, TransferActionKind.SMART_SEEDING), RUN),
        "Checking data on disk began" to Rule(setOf(TransferActionKind.RECHECK, TransferActionKind.ADD, TransferActionKind.LOCATION,
            TransferActionKind.START)),
        "No longer complete" to Rule(FILES),
        "Error cleared" to Rule(setOf(TransferActionKind.START, TransferActionKind.RECHECK, TransferActionKind.LOCATION)))

    fun line(change: ObservedChange, commands: List<TransferAction>, time: (Long) -> String): String? {
        val rule = rules[change.text] ?: return null
        val newest = commands.asSequence().filter { it.kind in rule.deciding &&
            it.result != TransferActionResult.REFUSED && it.at <= change.atEpochMillis &&
            change.atEpochMillis - it.at <= WINDOW_MS }.maxByOrNull { it.at }
        val seen = "${change.shown}, seen ${time(change.atEpochMillis)}"
        return if (newest == null || newest.kind !in rule.causes)
            "$seen: no recorded command explains it. The client itself, another app or device may have done it."
        else "$seen: probably “${newest.kind.label}” at ${time(newest.at)}, requested by ${newest.origin.label}."
    }

    /** Newest first, like the changes themselves. */
    fun lines(changes: List<ObservedChange>, commands: List<TransferAction>, time: (Long) -> String = ::outcomeTime): List<String> =
        changes.asReversed().asSequence().mapNotNull { line(it, commands, time) }.take(SHOWN).toList()
}

/** Nothing is shown while commands are not recorded: then a missing command would say nothing. */
@Composable
internal fun TransferChangeCausesList(
    changes: List<ObservedChange>, commands: List<TransferAction>, copyOwner: DetailCopyOwner?
) {
    val lines = remember(changes, commands) { TransferChangeCauses.lines(changes, commands) }
    if (lines.isEmpty()) return
    Text("Likely causes", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text("A guess from the commands this device recorded in the hour before each change. It was not confirmed by the client.",
        style = MaterialTheme.typography.bodySmall)
    SelectableDetailText(copyOwner, lines) {
        androidx.compose.foundation.layout.Column(Modifier.testTag(CHANGE_CAUSES_TAG)) {
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
