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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardType
import io.github.gamesbyian.chunks.engine.LocalTrackerEditOutcome
import io.github.gamesbyian.chunks.engine.LocalTrackerEditReview
import io.github.gamesbyian.chunks.engine.LocalTrackerEntry
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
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
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    expected: UnifiedTransferObservation? = null,
    owner: DetailCopyOwner? = null
) {
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
    var view by remember(infoHash) { mutableStateOf<List<LocalTrackerEntry>?>(null) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    LaunchedEffect(infoHash, expanded, revision, refresh) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try {
                if (expected == null) engine()?.trackerEntries(infoHash)
                else engine()?.verifiedTrackerList(expected)
            }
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
    // Not saveable: a typed tracker address can hold a private passkey and must not enter saved state.
    val witness = view?.firstOrNull()?.tierReview
    var confirming by remember(infoHash, witness, refresh, revision) { mutableStateOf<String?>(null) }
    var address by remember(infoHash) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val entries = view
        fun edit(port: LocalDetailsPort, value: String, remove: Boolean): LocalTrackerEditOutcome {
            if (expected == null) return if (remove) port.removeTracker(infoHash, value) else port.addTracker(infoHash, value)
            if (entries == null || owner == null || !owner.current() || expected.localIdentityUnresolved ||
                expected.key.environment != EnvironmentSnapshots.LOCAL || expected.key.identity.legacyLocator() != infoHash)
                return LocalTrackerEditOutcome.CHANGED
            val review = LocalTrackerEditReview(expected.key.identity, expected.localRegistration.orEmpty(),
                expected.reportedSaveFolder.orEmpty(), entries.map { it.token }, owner.current)
            return port.editReviewedTracker(review, value, remove)
        }
        if (entries == null || entries.isEmpty()) {
            for (line in localTrackerLines(entries)) Text(line, style = MaterialTheme.typography.bodySmall)
            if (entries != null && expected != null && expected.started == false && owner != null &&
                !expected.localIdentityUnresolved && expected.metadataPending == false && confirming == null) {
                androidx.compose.runtime.key(expected.key, expected.localRegistration, expected.reportedSaveFolder,
                    owner.generation, refresh, revision) {
                    LocalOriginalTrackers(expected, owner, locked, change)
                }
            }
        } else {
            Text(localTrackerLines(entries).first(), style = MaterialTheme.typography.bodySmall)
            if (confirming == null && LocalTrackerTierOrder(infoHash, entries, locked, refresh, revision, change))
                return@Column
            for (entry in entries) {
                Text(localTrackerLine(entry), style = MaterialTheme.typography.bodySmall)
                val name = localTrackerName(entry)
                if (confirming == entry.token) {
                    Text("Remove $name from this transfer? The .torrent file it came from is not changed, and " +
                        "a private torrent's list cannot be changed here.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { confirming = null; change { port -> localTrackerEditFeedback(edit(port, entry.token, true)) } },
                        enabled = !locked,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REMOVE_CONFIRM)
                    ) { Text("Remove tracker") }
                    OutlinedButton(onClick = { confirming = null },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Keep tracker") }
                } else OutlinedButton(
                    onClick = { confirming = entry.token },
                    enabled = !locked,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REMOVE)
                ) { Text("Remove $name…") }
            }
        }
        if (entries != null) {
            OutlinedTextField(
                value = address, onValueChange = { address = it.take(2048) },
                label = { Text("Tracker address to add") }, singleLine = true, enabled = !locked,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ADDRESS))
            OutlinedButton(
                onClick = {
                    val proposed = address
                    change { port ->
                        val outcome = edit(port, proposed, false)
                        if (outcome == LocalTrackerEditOutcome.APPLIED || outcome == LocalTrackerEditOutcome.APPLIED_NOT_SAVED) address = ""
                        localTrackerEditFeedback(outcome)
                    }
                },
                enabled = !locked && address.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ADD)
            ) { Text("Add tracker as a backup") }
        }
        if (expected != null) Text("Requests contact this transfer’s trackers. Counts use up to eight trackers. Each action has a one-minute wait.")
        val any = entries?.isNotEmpty() == true && (expected == null || owner != null)
        fun request(announce: Boolean) {
            val tokens = entries.orEmpty().map { it.token }
            change { port ->
                val result = when {
                    expected == null -> if (announce) port.requestReannounce(infoHash) else port.requestScrape(infoHash)
                    owner == null || !owner.current() -> null
                    else -> port.reviewedTrackerRequest(expected, tokens, announce, owner.current)
                }
                if (result == null) "Request withheld. Check this transfer, tracker list and network conditions."
                else localTrackerFeedback(result, announce)
            }
        }
        OutlinedButton(onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REFRESH)
        ) { Text("Refresh tracker list") }
        OutlinedButton(
            onClick = { request(true) },
            enabled = !locked && any && expected?.started != false,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ANNOUNCE)
        ) { Text("Announce to trackers now") }
        OutlinedButton(
            onClick = { request(false) },
            enabled = !locked && any,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_SCRAPE)
        ) { Text("Ask trackers for swarm counts") }
    }
}

internal fun localTrackerLines(view: List<LocalTrackerEntry>?): List<String> {
    if (view == null) return listOf("Trackers could not be read. The local engine may not be running.")
    if (view.isEmpty()) return listOf("This transfer has no trackers.")
    val explain = "Trackers are shown by address only; the rest of a tracker address can hold a private key and is " +
        "never shown. Changes here apply to this transfer and to a .torrent file or link shared from it; its identity " +
        "does not change."
    return listOf(explain) + view.map(::localTrackerLine)
}

internal fun localTrackerName(entry: LocalTrackerEntry): String =
    if (entry.scheme.isEmpty()) "Tracker with an unreadable address"
    else "${entry.host} (${entry.scheme.uppercase(java.util.Locale.ROOT)})"

internal fun localTrackerLine(entry: LocalTrackerEntry): String {
    val name = localTrackerName(entry)
    val state = when (entry.state) {
        LocalTrackerState.WORKING -> "responding"
        LocalTrackerState.CONTACTING -> "contacting"
        LocalTrackerState.FAILING -> "not responding (${entry.failures} failed ${if (entry.failures == 1) "try" else "tries"})"
        LocalTrackerState.NOT_CONTACTED -> "not announced to now"
    } + if (entry.announceRequested) ", announce requested" else ""
    val counts = listOfNotNull(
        entry.seeders?.let { "$it ${if (it == 1) "seed" else "seeds"}" },
        entry.leechers?.let { "$it downloading" },
        entry.completed?.let { "$it completed" }
    ).takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = ". Tracker reports ")
    val timing = entry.schedule?.let {
        val minimum = it.minimumSeconds?.let { seconds -> " Minimum wait remaining: $seconds s." }.orEmpty()
        " At refresh, the next announce was scheduled in about ${it.nextSeconds} s.$minimum"
    } ?: if (entry.state == LocalTrackerState.WORKING || entry.state == LocalTrackerState.FAILING)
        " Next announce time unconfirmed." else ""
    return "Tier ${entry.tier + 1}: $name, $state${counts.orEmpty()}.$timing"
}

internal fun localTrackerFeedback(outcome: LocalTrackerRequestOutcome, announce: Boolean): String = when (outcome) {
    LocalTrackerRequestOutcome.REQUESTED -> if (announce)
        "Announce requested. Each tracker's own minimum wait still applies, so it can be sent later. Refresh the list to see it."
        else "Swarm counts requested. This does not announce this device. Refresh the list to see any reply."
    LocalTrackerRequestOutcome.STOPPED -> "This transfer is stopped, so it is not announced. Start it first. Nothing was sent."
    LocalTrackerRequestOutcome.NO_TRACKERS -> "This transfer has no trackers. Nothing was sent."
    LocalTrackerRequestOutcome.BACKOFF -> "A tracker is waiting to recover after a failure. Nothing was sent. Refresh after the engine retries."
    LocalTrackerRequestOutcome.TOO_SOON -> "Trackers were asked less than a minute ago. Nothing was sent; try again later."
    LocalTrackerRequestOutcome.UNCONFIRMED -> "The engine did not confirm the request. It may or may not have been sent; nothing was retried."
    LocalTrackerRequestOutcome.NOT_FOUND -> "This transfer is no longer on this device. Nothing was sent."
}

internal fun localTrackerEditFeedback(outcome: LocalTrackerEditOutcome): String = when (outcome) {
    LocalTrackerEditOutcome.APPLIED -> "The tracker list for this transfer is changed and saved."
    LocalTrackerEditOutcome.APPLIED_NOT_SAVED ->
        "The tracker list is changed, but saving it could not be confirmed. It may not be kept after a restart."
    LocalTrackerEditOutcome.PRIVATE -> "A private torrent's trackers belong to its tracker site, and a transfer whose file " +
        "information has not arrived cannot be checked, so its list is not changed here. Nothing was changed."
    LocalTrackerEditOutcome.INVALID -> "That is not a tracker address. Use an http, https or udp address with a host. Nothing was changed."
    LocalTrackerEditOutcome.DUPLICATE -> "That tracker is already listed. Nothing was changed."
    LocalTrackerEditOutcome.LIMIT -> "This transfer already has fifty trackers. Nothing was changed."
    LocalTrackerEditOutcome.UDP_ORDER ->
        "This order needs UDP preference off. Review Tracker announces in Privacy & network. Nothing was changed."
    LocalTrackerEditOutcome.CHANGED -> "The tracker list changed since it was shown. Refresh and review it again. Nothing was changed."
    LocalTrackerEditOutcome.UNCONFIRMED ->
        "The engine did not confirm the change. Refresh before another change; nothing was retried."
    LocalTrackerEditOutcome.NOT_FOUND -> "This transfer is no longer on this device. Nothing was changed."
}

/** True while a concrete order is awaiting review. */
@Composable
internal fun LocalTrackerTierOrder(
    infoHash: String, entries: List<LocalTrackerEntry>, locked: Boolean, refresh: Int, revision: Int,
    change: (block: (LocalDetailsPort) -> String?) -> Unit
): Boolean {
    val witness = entries.firstOrNull()?.tierReview
    var promoting by remember(infoHash, witness, refresh, revision) { mutableStateOf<Int?>(null) }
    val groups = entries.groupBy { it.tier }.toSortedMap()
    val tier = promoting
    val previous = if (tier == null) null else groups.keys.lastOrNull { it < tier }
    if (tier != null && previous != null && witness != null && tier in groups) {
        Text("Review tracker tier order", style = MaterialTheme.typography.titleSmall)
        Text("This changes which servers may be contacted first on Start. Servers in each tier stay together. " +
            "Exports use the new list. The original torrent file stays unchanged.")
        for ((destination, _) in groups) {
            val from = when (destination) {
                tier -> previous
                previous -> tier
                else -> destination
            }
            for (tracker in groups.getValue(from)) {
                Text("Tier ${from + 1} → ${destination + 1} · ${localTrackerName(tracker)}")
            }
        }
        OutlinedButton(onClick = {
            promoting = null
            change { port -> localTrackerEditFeedback(port.promoteTrackerTier(infoHash, witness, tier)) }
        }, enabled = !locked, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Apply tracker tier order")
        }
        OutlinedButton(onClick = { promoting = null }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Keep tracker tier order")
        }
        return true
    }
    if (witness != null && entries.all { it.tierReview == witness }) {
        for (candidate in groups.keys.drop(1)) {
            OutlinedButton(onClick = { promoting = candidate }, enabled = !locked,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Move tier ${candidate + 1} earlier…")
            }
        }
    } else if (groups.size > 1 && witness == null) {
        Text("Reordering needs a manually stopped public transfer with a complete list of up to 50 readable trackers.")
    }
    return false
}

internal fun LocalDetailsPort.verifiedTrackerList(expected: UnifiedTransferObservation): List<LocalTrackerEntry>? =
    readVerifiedSources(expected) { trackerEntries(it) }

internal fun LocalDetailsPort.sourceOwner(expected: UnifiedTransferObservation): io.github.gamesbyian.chunks.engine.LocalTransferStatus? {
    val identity = expected.key.identity
    if (expected.key.environment != EnvironmentSnapshots.LOCAL || expected.localRegistration.isNullOrBlank() ||
        expected.localIdentityUnresolved) return null
    val key = identity.legacyLocator()
    val row = if (identity.v2 == null) status(key) else exactV2Status(identity)
    return row?.takeIf {
        it.metadataKnown && it.infoHash == key && it.verifiedV2Identity == identity.takeIf { id -> id.v2 != null } &&
            !it.identityUnresolved && it.nativeReviewToken == expected.localRegistration &&
            it.savePath == expected.reportedSaveFolder
    }
}

/** Bracket the redacted roster with the same exact Local registration and Place. */
internal fun <T> LocalDetailsPort.readVerifiedSources(expected: UnifiedTransferObservation, read: (String) -> T?): T? {
    val row = sourceOwner(expected) ?: return null
    return read(row.infoHash)?.takeIf { sourceOwner(expected) != null }
}

internal fun LocalDetailsPort.reviewedTrackerRequest(
    expected: UnifiedTransferObservation, tokens: List<String>, announce: Boolean, current: () -> Boolean
): LocalTrackerRequestOutcome? {
    if (!current()) return null
    val row = sourceOwner(expected) ?: return null
    return requestReviewedTrackers(row, tokens, announce, current)
}
