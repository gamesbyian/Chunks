package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** What one client's section reads, shows and changes. [F] is the setting being edited, [T] its reviewed value. */
internal class ReviewedClientSetting<S : Any, F : Any, T : Any>(
    val title: String,
    /** What the values are called in a sentence, such as "schedule". */
    val noun: String,
    /** Null when this client does not have the setting at all; a failure throws. */
    val read: suspend () -> S?,
    val apply: suspend (S, F, T) -> SettingEditOutcome<S>,
    val status: (S) -> String,
    val values: @Composable (S, current: () -> Boolean) -> Unit,
    val actions: @Composable (S, edit: (F) -> Unit) -> Unit,
    val editor: @Composable (S, F, cancel: () -> Unit, apply: (T) -> Unit) -> Unit
)

/** Reads a client's setting, and applies one reviewed change under the guard every native setting uses. */
@Composable
internal fun <S : Any, F : Any, T : Any> ReviewedClientSection(owner: Any, setting: ReviewedClientSetting<S, F, T>,
                                                              ownerCurrent: () -> Boolean) {
    var refresh by remember(owner) { mutableIntStateOf(0) }
    var loading by remember(owner) { mutableStateOf(true) }
    var state by remember(owner) { mutableStateOf<S?>(null) }
    var absent by remember(owner) { mutableStateOf(false) }
    var editing by remember(owner) { mutableStateOf<F?>(null) }
    var applying by remember(owner) { mutableStateOf(false) }
    var result by remember(owner) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(owner, ownerCurrent)
    var authority by remember(owner) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    LaunchedEffect(owner, refresh) {
        loading = true
        state = null
        absent = false
        editing = null
        authority = null
        try {
            val witness = guard.capture()
            withTimeoutOrNull(45_000) {
                val read = setting.read()
                absent = read == null
                state = read
            }
            authority = witness
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            state = null // The reply may contain private account information.
        } finally {
            loading = false
        }
    }
    // A client without this setting shows nothing beyond the read itself.
    if (!loading && absent && result == null) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(setting.title, style = MaterialTheme.typography.titleMedium)
        val current = state?.takeIf { authority?.current() == true }
        Text(when {
            applying -> "Changing this client's ${setting.noun}…"
            loading -> "Reading this client's ${setting.noun}…"
            current == null -> "Could not confirm this client's ${setting.noun}."
            else -> setting.status(current)
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (current != null) setting.values(current) {
            authority?.current() == true && state === current && !loading && !applying
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        if (current != null && !loading && !applying) {
            val field = editing
            if (field == null) setting.actions(current) { result = null; editing = it }
            else setting.editor(current, field, { editing = null }) { target ->
                guard.start(scope, authority, stillReviewed = { editing == field && state === current && !loading },
                    begin = { applying = true }, edit = { setting.apply(current, field, target) },
                    settle = { outcome ->
                        result = reviewedClientResult(outcome, setting.noun)
                        editing = null
                        refresh++
                    },
                    release = { applying = false })
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh ${setting.noun}") }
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
