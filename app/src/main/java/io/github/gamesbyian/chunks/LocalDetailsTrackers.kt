package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.KeyboardType
import io.github.gamesbyian.chunks.engine.LocalTrackerEditOutcome
import io.github.gamesbyian.chunks.engine.LocalTrackerEditReview
import io.github.gamesbyian.chunks.engine.LocalTrackerEntry
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.engine.LocalTrackerRequestOutcome
import io.github.gamesbyian.chunks.engine.LocalTrackerState
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O219 trackers in canonical Local Details: each tracker by scheme and host only (never its path,
 * which can hold a private passkey), how it last answered and its own swarm counts, plus the person's
 * own announce and count requests. Collapsed by default; read off the main thread; requests go through
 * the shared local change fence and keep every tracker's minimum interval.
 */
@Composable
internal fun LocalDetailsTrackers(
    expected: UnifiedTransferObservation,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    owner: DetailCopyOwner?
) {
    val infoHash = expected.key.identity.legacyLocator()
    val startOpen = startsOpen()
    var expanded by rememberSaveable(infoHash) { mutableStateOf(startOpen) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    val view = rememberLocalDetailsRead(infoHash, expected, expanded, refresh) {
        engine()?.verifiedTrackerList(expected)
    }
    PartDisclosure(tr("common.trackers", "Trackers"), expanded, tr("local_details_trackers.tracker_list", "Tracker list…"), tr("local_details_trackers.hide_tracker_list", "Hide tracker list"), ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST) { expanded = !expanded }
    if (!expanded) return
    // Not saveable: a typed tracker address can hold a private passkey and must not enter saved state.
    val witness = view?.firstOrNull()?.tierReview
    var confirming by remember(infoHash, witness, refresh, revision) { mutableStateOf<String?>(null) }
    var address by remember(infoHash) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val entries = view
        fun edit(port: LocalDetailsPort, value: String, remove: Boolean): LocalTrackerEditOutcome {
            if (entries == null || owner == null || !owner.current() || expected.localIdentityUnresolved ||
                expected.key.environment != EnvironmentSnapshots.LOCAL)
                return LocalTrackerEditOutcome.CHANGED
            val review = LocalTrackerEditReview(expected.key.identity, expected.localRegistration.orEmpty(),
                expected.reportedSaveFolder.orEmpty(), entries.map { it.token }, owner.current)
            return port.editReviewedTracker(review, value, remove)
        }
        Text(localTrackerRosterDescription(entries), style = MaterialTheme.typography.bodySmall)
        if (entries == null || entries.isEmpty()) {
            if (entries != null && expected.started == false && owner != null &&
                !expected.localIdentityUnresolved && expected.metadataPending == false && confirming == null) {
                androidx.compose.runtime.key(expected.key, expected.localRegistration, expected.reportedSaveFolder,
                    owner.generation, refresh, revision) {
                    LocalOriginalTrackers(expected, owner, locked, change)
                }
            }
        } else {
            if (confirming == null && LocalTrackerTierOrder(infoHash, entries, locked, refresh, revision, change))
                return@Column
            for (entry in entries) {
                Text(localTrackerLine(entry), style = MaterialTheme.typography.bodySmall)
                val name = localTrackerName(entry)
                if (confirming == entry.token) {
                    Text(tr("local_details_trackers.remove_from_this_transfer_the_torrent_file",
                        "Remove {name} from this transfer? The .torrent file it came from is not changed, and a private torrent's " +
                        "list cannot be changed here.",
                        name), style = MaterialTheme.typography.bodySmall)
                    ResponsiveActionGroup(maxColumns = 2) { cell ->
                        OutlinedButton(
                            onClick = { confirming = null; change { port -> localTrackerEditFeedback(edit(port, entry.token, true)) } },
                            enabled = !locked,
                            modifier = cell.testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REMOVE_CONFIRM)
                        ) { Text(tr("local_details_trackers.remove_tracker", "Remove tracker")) }
                        OutlinedButton(onClick = { confirming = null },
                            modifier = cell) { Text(tr("local_details_trackers.keep_tracker", "Keep tracker")) }
                    }
                } else OutlinedButton(
                    onClick = { confirming = entry.token },
                    enabled = !locked,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REMOVE)
                ) { Text(tr("common.remove_2", "Remove {name}…", name)) }
            }
        }
        if (entries != null) {
            OutlinedTextField(
                value = address, onValueChange = { address = it.take(2048) },
                label = { Text(tr("local_details_trackers.tracker_address_to_add", "Tracker address to add")) }, singleLine = true, enabled = !locked,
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
            ) { Text(tr("local_details_trackers.add_tracker_as_a_backup", "Add tracker as a backup")) }
        }
        Text(tr("local_details_trackers.requests_contact_this_transfers_trackers_counts_use",
            "Requests contact this transfer’s trackers. Counts use up to eight trackers. Each action has a one-minute wait."))
        val any = entries?.isNotEmpty() == true && owner != null
        fun request(announce: Boolean) {
            val tokens = entries.orEmpty().map { it.token }
            change { port ->
                val result = owner?.let { port.reviewedTrackerRequest(expected, tokens, announce, it.current) }
                if (result == null) tr("local_details_trackers.request_withheld_check_this_transfer_tracker_list",
                    "Request withheld. Check this transfer, tracker list and network conditions.")
                else localTrackerFeedback(result, announce)
            }
        }
        ResponsiveActionGroup(maxColumns = 3) { cell ->
            OutlinedButton(onClick = { refresh++ },
                modifier = cell.testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REFRESH)
            ) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_details_trackers.refresh_tracker_list", "Refresh tracker list")) }
            OutlinedButton(
                onClick = { request(true) },
                enabled = !locked && any && expected.started != false,
                modifier = cell.testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ANNOUNCE)
            ) { Text(tr("local_details_trackers.announce_to_trackers_now", "Announce to trackers now")) }
            OutlinedButton(
                onClick = { request(false) },
                enabled = !locked && any,
                modifier = cell.testTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_SCRAPE)
            ) { Text(tr("local_details_trackers.ask_trackers_for_swarm_counts", "Ask trackers for swarm counts")) }
        }
    }
}

private fun localTrackerRosterDescription(view: List<LocalTrackerEntry>?): String = when {
    view == null -> tr("local_details_trackers.trackers_could_not_be_read_the_local",
        "Trackers could not be read. The local engine may not be running.")
    view.isEmpty() -> tr("common.this_transfer_has_no_trackers", "This transfer has no trackers.")
    else -> tr("local_details_trackers.trackers_are_shown_by_address_only_the",
        "Trackers are shown by address only; the rest of a tracker address can hold a private key and is never shown. Changes here " +
        "apply to this transfer and to a .torrent file or link shared from it; its identity does not change.")
}

internal fun localTrackerName(entry: LocalTrackerEntry): String =
    if (entry.scheme.isEmpty()) tr("local_details_trackers.tracker_with_an_unreadable_address", "Tracker with an unreadable address")
    else "${entry.host} (${entry.scheme.uppercase(java.util.Locale.ROOT)})"

internal fun localTrackerLine(entry: LocalTrackerEntry): String {
    val name = localTrackerName(entry)
    val state = when (entry.state) {
        LocalTrackerState.WORKING -> "responding"
        LocalTrackerState.CONTACTING -> "contacting"
        LocalTrackerState.FAILING -> tr("common.not_responding_failed_try",
            "not responding ({failures} failed {failures, plural, one {try} other {tries}})",
            entry.failures)
        LocalTrackerState.NOT_CONTACTED -> tr("common.not_announced_to_now", "not announced to now")
    } + if (entry.announceRequested) tr("local_details_trackers.announce_requested", ", announce requested") else ""
    val counts = listOfNotNull(
        entry.seeders?.let { "$it ${if (it == 1) "seed" else "seeds"}" },
        entry.leechers?.let { tr("local_details_trackers.downloading", "{value} downloading", it) },
        entry.completed?.let { tr("local_details_trackers.completed", "{value} completed", it) }
    ).takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = tr("local_details_trackers.tracker_reports", ". Tracker reports "))
    val timing = entry.schedule?.let {
        val minimum = it.minimumSeconds?.let { seconds -> tr("local_details_trackers.minimum_wait_remaining_s",
            " Minimum wait remaining: {seconds} s.",
            seconds) }.orEmpty()
        tr("local_details_trackers.at_refresh_the_next_announce_was_scheduled",
            " At refresh, the next announce was scheduled in about {nextSeconds} s.{minimum}",
            it.nextSeconds, minimum)
    } ?: if (entry.state == LocalTrackerState.WORKING || entry.state == LocalTrackerState.FAILING)
        tr("local_details_trackers.next_announce_time_unconfirmed", " Next announce time unconfirmed.") else ""
    return tr("local_details_trackers.tier",
        "Tier {tier}: {name}, {state}{counts}.{timing}",
        entry.tier + 1, name, state, counts.orEmpty(), timing)
}

internal fun localTrackerFeedback(outcome: LocalTrackerRequestOutcome, announce: Boolean): String = when (outcome) {
    LocalTrackerRequestOutcome.REQUESTED -> if (announce)
        tr("local_details_trackers.announce_requested_each_trackers_own_minimum_wait",
            "Announce requested. Each tracker's own minimum wait still applies, so it can be sent later. Refresh the list to see it.")
        else tr("local_details_trackers.swarm_counts_requested_this_does_not_announce",
            "Swarm counts requested. This does not announce this device. Refresh the list to see any reply.")
    LocalTrackerRequestOutcome.STOPPED -> tr("local_details_trackers.this_transfer_is_stopped_so_it_is",
        "This transfer is stopped, so it is not announced. Start it first. Nothing was sent.")
    LocalTrackerRequestOutcome.NO_TRACKERS -> tr("local_details_trackers.this_transfer_has_no_trackers_nothing_was",
        "This transfer has no trackers. Nothing was sent.")
    LocalTrackerRequestOutcome.BACKOFF -> tr("local_details_trackers.a_tracker_is_waiting_to_recover_after",
        "A tracker is waiting to recover after a failure. Nothing was sent. Refresh after the engine retries.")
    LocalTrackerRequestOutcome.TOO_SOON -> tr("local_details_trackers.trackers_were_asked_less_than_a_minute",
        "Trackers were asked less than a minute ago. Nothing was sent; try again later.")
    LocalTrackerRequestOutcome.UNCONFIRMED -> tr("local_details_trackers.the_engine_did_not_confirm_the_request",
        "The engine did not confirm the request. It may or may not have been sent; nothing was retried.")
    LocalTrackerRequestOutcome.NOT_FOUND -> tr("local_details_trackers.this_transfer_is_no_longer_on_this",
        "This transfer is no longer on this device. Nothing was sent.")
}

internal fun localTrackerEditFeedback(outcome: LocalTrackerEditOutcome): String = when (outcome) {
    LocalTrackerEditOutcome.APPLIED -> tr("local_details_trackers.the_tracker_list_for_this_transfer_is",
        "The tracker list for this transfer is changed and saved.")
    LocalTrackerEditOutcome.APPLIED_NOT_SAVED ->
        tr("local_details_trackers.the_tracker_list_is_changed_but_saving",
            "The tracker list is changed, but saving it could not be confirmed. It may not be kept after a restart.")
    LocalTrackerEditOutcome.PRIVATE -> tr("local_details_trackers.a_private_torrents_trackers_belong_to_its",
        "A private torrent's trackers belong to its tracker site, and a transfer whose file information has not arrived cannot be " +
        "checked, so its list is not changed here. Nothing was changed.")
    LocalTrackerEditOutcome.INVALID -> tr("local_details_trackers.that_is_not_a_tracker_address_use",
        "That is not a tracker address. Use an http, https or udp address with a host. Nothing was changed.")
    LocalTrackerEditOutcome.DUPLICATE -> tr("local_details_trackers.that_tracker_is_already_listed_nothing_was",
        "That tracker is already listed. Nothing was changed.")
    LocalTrackerEditOutcome.LIMIT -> tr("local_details_trackers.this_transfer_already_has_fifty_trackers_nothing",
        "This transfer already has fifty trackers. Nothing was changed.")
    LocalTrackerEditOutcome.UDP_ORDER ->
        tr("local_details_trackers.this_order_needs_udp_preference_off_review",
            "This order needs UDP preference off. Review Tracker announces in Privacy & network. Nothing was changed.")
    LocalTrackerEditOutcome.CHANGED -> tr("local_details_trackers.the_tracker_list_changed_since_it_was",
        "The tracker list changed since it was shown. Refresh and review it again. Nothing was changed.")
    LocalTrackerEditOutcome.UNCONFIRMED ->
        tr("common.the_engine_did_not_confirm_the_change",
            "The engine did not confirm the change. Refresh before another change; nothing was retried.")
    LocalTrackerEditOutcome.NOT_FOUND -> tr("common.this_transfer_is_no_longer_on_this_2",
        "This transfer is no longer on this device. Nothing was changed.")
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
        Text(tr("local_details_trackers.review_tracker_tier_order", "Review tracker tier order"), style = MaterialTheme.typography.titleSmall)
        Text(tr("local_details_trackers.this_changes_which_servers_may_be_contacted",
            "This changes which servers may be contacted first on Start. Servers in each tier stay together. Exports use the new " +
            "list. The original torrent file stays unchanged."))
        for ((destination, _) in groups) {
            val from = when (destination) {
                tier -> previous
                previous -> tier
                else -> destination
            }
            for (tracker in groups.getValue(from)) {
                Text(tr("local_details_trackers.tier_2",
                    "Tier {from} → {destination} · {localTrackerName}",
                    from + 1, destination + 1, localTrackerName(tracker)))
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = {
                promoting = null
                change { port -> localTrackerEditFeedback(port.promoteTrackerTier(infoHash, witness, tier)) }
            }, enabled = !locked, modifier = place) {
                Text(tr("local_details_trackers.apply_tracker_tier_order", "Apply tracker tier order"))
            }
            OutlinedButton(onClick = { promoting = null }, modifier = place) {
                Text(tr("local_details_trackers.keep_tracker_tier_order", "Keep tracker tier order"))
            }
        }
        return true
    }
    if (witness != null && entries.all { it.tierReview == witness }) {
        for (candidate in groups.keys.drop(1)) {
            OutlinedButton(onClick = { promoting = candidate }, enabled = !locked,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("local_details_trackers.move_tier_earlier", "Move tier {candidate} earlier…", candidate + 1))
            }
        }
    } else if (groups.size > 1 && witness == null) {
        Text(tr("local_details_trackers.reordering_needs_a_manually_stopped_public_transfer",
            "Reordering needs a manually stopped public transfer with a complete list of up to 50 readable trackers."))
    }
    return false
}

internal fun LocalDetailsPort.verifiedTrackerList(expected: UnifiedTransferObservation): List<LocalTrackerEntry>? =
    readVerifiedSources(expected) { trackerEntries(it) }

internal fun LocalDetailsPort.reviewedTrackerRequest(
    expected: UnifiedTransferObservation, tokens: List<String>, announce: Boolean, current: () -> Boolean
): LocalTrackerRequestOutcome? {
    if (!current()) return null
    val row = sourceOwner(expected) ?: return null
    return requestReviewedTrackers(row, tokens, announce, current)
}
