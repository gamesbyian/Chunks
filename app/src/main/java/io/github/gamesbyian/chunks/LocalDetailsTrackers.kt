package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTrackerEntry
import io.github.gamesbyian.chunks.engine.LocalTrackerRequestOutcome
import io.github.gamesbyian.chunks.engine.LocalTrackerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * O219 trackers in canonical Local Details: each tracker by scheme and host only (never its path,
 * which can hold a private passkey), how it last answered and its own swarm counts, plus the person's
 * own announce and count requests. Collapsed by default; read off the main thread; requests go through
 * the shared local change fence and keep every tracker's minimum interval.
 */
@Composable
internal fun LocalDetailsTrackers(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit
) {
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
    var view by remember(infoHash) { mutableStateOf<List<LocalTrackerEntry>?>(null) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    LaunchedEffect(infoHash, expanded, revision, refresh) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try { engine()?.trackerEntries(infoHash) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide tracker list" else "Tracker list…")
    }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in localTrackerLines(view)) Text(line, style = MaterialTheme.typography.bodySmall)
        val any = view?.isNotEmpty() == true
        OutlinedButton(onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REFRESH)
        ) { Text("Refresh tracker list") }
        OutlinedButton(
            onClick = { change { port -> localTrackerFeedback(port.requestReannounce(infoHash), announce = true) } },
            enabled = !locked && any,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ANNOUNCE)
        ) { Text("Announce to trackers now") }
        OutlinedButton(
            onClick = { change { port -> localTrackerFeedback(port.requestScrape(infoHash), announce = false) } },
            enabled = !locked && any,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_SCRAPE)
        ) { Text("Ask trackers for swarm counts") }
    }
}

internal fun localTrackerLines(view: List<LocalTrackerEntry>?): List<String> {
    if (view == null) return listOf("Trackers could not be read. The local engine may not be running.")
    if (view.isEmpty()) return listOf("This transfer has no trackers.")
    val explain = "Trackers are shown by address only; the rest of a tracker address can hold a private key and is never shown."
    return listOf(explain) + view.map(::localTrackerLine)
}

internal fun localTrackerLine(entry: LocalTrackerEntry): String {
    val name = if (entry.scheme.isEmpty()) "Tracker with an unreadable address"
        else "${entry.host} (${entry.scheme.uppercase(java.util.Locale.ROOT)})"
    val state = when (entry.state) {
        LocalTrackerState.WORKING -> "responding"
        LocalTrackerState.CONTACTING -> "contacting"
        LocalTrackerState.FAILING -> "not responding (${entry.failures} failed ${if (entry.failures == 1) "try" else "tries"})"
        LocalTrackerState.NOT_CONTACTED -> "not announced to now"
    } + if (entry.announceRequested) ", announce requested and waiting for the tracker's minimum interval" else ""
    val counts = listOfNotNull(
        entry.seeders?.let { "$it ${if (it == 1) "seed" else "seeds"}" },
        entry.leechers?.let { "$it downloading" },
        entry.completed?.let { "$it completed" }
    ).takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = ". Tracker reports ")
    return "Tier ${entry.tier + 1}: $name, $state${counts.orEmpty()}."
}

internal fun localTrackerFeedback(outcome: LocalTrackerRequestOutcome, announce: Boolean): String = when (outcome) {
    LocalTrackerRequestOutcome.REQUESTED -> if (announce)
        "Announce requested. Each tracker's own minimum wait still applies, so it can be sent later. Refresh the list to see it."
        else "Swarm counts requested. This does not announce this device. Refresh the list to see any reply."
    LocalTrackerRequestOutcome.STOPPED -> "This transfer is stopped, so it is not announced. Start it first. Nothing was sent."
    LocalTrackerRequestOutcome.NO_TRACKERS -> "This transfer has no trackers. Nothing was sent."
    LocalTrackerRequestOutcome.TOO_SOON -> "Trackers were asked less than a minute ago. Nothing was sent; try again later."
    LocalTrackerRequestOutcome.UNCONFIRMED -> "The engine did not confirm the request. It may or may not have been sent; nothing was retried."
    LocalTrackerRequestOutcome.NOT_FOUND -> "This transfer is no longer on this device. Nothing was sent."
}
