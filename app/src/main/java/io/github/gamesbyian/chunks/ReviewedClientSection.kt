package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome

/** What one client's section reads, shows and changes. [F] is the setting being edited, [T] its reviewed value. */
internal class ReviewedClientSetting<S : Any, F : Any, T : Any>(
    val title: String,
    /** What the values are called in a sentence, such as "schedule". */
    val noun: String,
    /** Null when this client does not have the setting at all; a failure throws. */
    val read: suspend () -> S?,
    val apply: suspend (S, F, T) -> SettingEditOutcome<Any>,
    val status: (S) -> String,
    val values: @Composable (S, current: () -> Boolean) -> Unit,
    val actions: @Composable (S, edit: (F) -> Unit) -> Unit,
    val editor: @Composable (S, F, cancel: () -> Unit, apply: (T) -> Unit) -> Unit
)

/** Reads a client's setting, and applies one reviewed change under the guard every native setting uses. */
@Composable
internal fun <S : Any, F : Any, T : Any> ReviewedClientSection(owner: Any, setting: ReviewedClientSetting<S, F, T>,
                                                              ownerCurrent: () -> Boolean) {
    var editing by remember(owner) { mutableStateOf<F?>(null) }
    var applying by remember(owner) { mutableStateOf(false) }
    var result by remember(owner) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(owner, ownerCurrent)
    val read = rememberReviewedSettingRead(guard, resetReview = { editing = null }, load = setting.read)
    // An absent setting and an unreadable reply have different presentation.
    if (!read.loading && read.absent && result == null) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(setting.title, style = MaterialTheme.typography.titleMedium)
        val current = read.current
        Text(when {
            applying -> "Changing this client's ${setting.noun}…"
            read.loading -> "Reading this client's ${setting.noun}…"
            current == null -> "Could not confirm this client's ${setting.noun}."
            else -> setting.status(current)
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (current != null) setting.values(current) {
            read.current === current && !read.loading && !applying
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        if (current != null && !read.loading && !applying) {
            val field = editing
            if (field == null) setting.actions(current) { result = null; editing = it }
            else setting.editor(current, field, { editing = null }) { target ->
                guard.start(scope, read.witness, stillReviewed = { editing == field && read.current === current && !read.loading },
                    begin = { applying = true }, edit = { setting.apply(current, field, target) },
                    settle = { outcome ->
                        result = reviewedClientResult(outcome, setting.noun)
                        editing = null
                        read.refresh()
                    },
                    release = { applying = false })
            }
        }
        OutlinedButton(onClick = read::refresh, enabled = !read.loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh ${setting.noun}") }
    }
}

private fun reviewedClientResult(outcome: SettingEditOutcome<*>, noun: String): String = when (outcome) {
    is SettingEditOutcome.Verified -> "Changed: the client now reports the new $noun."
    is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that $noun."
    is SettingEditOutcome.ChangedSinceReview -> "No change sent: the $noun changed since you reviewed it. Check it again."
    is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
    is SettingEditOutcome.Pending -> "The client accepted the request but does not yet report it. Check before trying again."
    is SettingEditOutcome.Uncertain -> "Not confirmed: the client may have changed its $noun. Check it before trying again."
}
