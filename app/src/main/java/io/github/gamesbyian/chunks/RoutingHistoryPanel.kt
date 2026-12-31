package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientOperations
import java.util.Date
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun RoutingHistoryPanel(history: RoutingHistory, other: ProtocolMoveTarget, source: ClientOperations,
                                 hash: String, reverse: Boolean, enabled: Boolean, current: () -> Boolean) {
    RoutingHistoryPanel(history, other.label, reverse, enabled, current) { entry ->
        val otherClient = other.createOperations().client
        val from = if (reverse) otherClient else source.client
        val to = if (reverse) source.client else otherClient
        RoutingHistory.inspect(hash, current, { from.torrent(hash) }, { to.torrent(hash) }, entry.evidence)
    }
}

/** [inspect] reads both clients for this pair without changing either. */
@Composable
internal fun RoutingHistoryPanel(history: RoutingHistory, otherLabel: String, reverse: Boolean, enabled: Boolean,
                                 current: () -> Boolean,
                                 inspect: suspend (RoutingHistory.Entry) -> RoutingHistory.Check?) {
    val revision = RoutingHistory.revision.collectAsState().value
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var review by remember(history, revision) { mutableStateOf<RoutingHistory.Review?>(null) }
    LaunchedEffect(history, revision) {
        review = withContext(Dispatchers.IO) { history.review() }
        failed = false
    }
    val records = review ?: return
    if (failed || records.unreadable) Text(tr("routing_history_panel.could_not_verify_both_job_records_no",
        "Could not verify both job records. No command was repeated."))
    val entry = records.latest ?: return
    val direction = if (reverse) tr("routing_history_panel.from", "from") else tr("routing_history_panel.to", "to")
    val action = when (entry.match) {
        RoutingHistory.Match.SUGGESTED -> tr("routing_history_panel.accepted_suggestion", "Accepted suggestion")
        RoutingHistory.Match.OVERRIDE -> tr("routing_history_panel.chose_another_client", "Chose another client")
        RoutingHistory.Match.MANUAL -> tr("routing_history_panel.manual_choice", "Manual choice")
        RoutingHistory.Match.AUTOMATIC -> tr("routing_history_panel.automatic_stopped_copy", "Automatic stopped copy")
    }
    val result = when (entry.copy) {
        RoutingHistory.Copy.REQUESTED -> tr("routing_history_panel.request_recorded_result_unknown", "Request recorded, result unknown")
        RoutingHistory.Copy.VERIFIED -> tr("routing_history_panel.job_copy_confirmed", "Job copy confirmed")
        RoutingHistory.Copy.REFUSED -> tr("routing_history_panel.copy_refused", "Copy refused")
        RoutingHistory.Copy.UNCONFIRMED -> tr("routing_history_panel.copy_unconfirmed", "Copy unconfirmed")
    }
    Text(tr("routing_history_panel.last_copy",
        "Last copy {direction} {otherLabel} · {date}\n{action} · {result}",
        direction, otherLabel, Date(entry.at), action, result))
    records.earlierAutomatic?.takeIf { it.id != entry.id }?.let { previous ->
        Text(tr("routing_history_panel.earlier_automatic_copy_further_automatic_copies_blocked",
            "Earlier automatic copy · {date} · further automatic copies blocked for this job and account pair.",
            Date(previous.at)))
    }
    entry.evidence?.let { proof ->
        val kind = io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion.kindLabel(proof.kind)
        Text(tr("routing_history_panel.metadata_match_confidence",
            "Metadata match · {kind} · {confidence}% confidence",
            kind, proof.confidence))
        Text(tr("routing_history_panel.policy_revision_rule_reference_folder_reference",
            "Policy revision {revision} · rule reference {ruleDigest} · folder reference {placeDigest}",
            proof.revision, proof.ruleDigest.take(12), proof.placeDigest.take(12)))
    }
    fun mayShowNames() = revision == RoutingHistory.revision.value && current()
    if (entry.pendingNames.isNotEmpty() && mayShowNames()) {
        key(entry.id, revision, io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision) {
            var show by remember { mutableStateOf(false) }
            OutlinedButton({ show = !show && mayShowNames() }, enabled = enabled) {
                Text(if (show) tr("routing_history_panel.hide_preferred_filenames", "Hide preferred filenames") else tr("routing_history_panel.review_pending_filenames",
                    "Review {pendingNamesCount} pending filenames",
                    entry.pendingNames.size))
            }
            if (show && mayShowNames()) {
                Text(tr("routing_history_panel.local_preferences_at_copy_time_no_rename",
                    "Local preferences at copy time. No rename applied. Review destination files separately."))
                entry.pendingNames.forEach { Text(tr("routing_history_panel.file",
                    "File {index} · {original} → {desired}",
                    it.index + 1, it.original, it.desired)) }
                OutlinedButton({
                    if (!running && current()) {
                        running = true
                        scope.launch {
                            try {
                                if (withContext(Dispatchers.IO) { history.forgetNames(entry, current) }) show = false
                                else failed = true
                            } finally { running = false }
                        }
                    }
                }, enabled = enabled && !running) { Text(tr("routing_history_panel.forget_these_preferred_names_only",
                    "Forget these preferred names only")) }
            }
        }
    }
    entry.art?.let { Text(it.routingResult()) }
    entry.alias?.let { carry ->
        Text(when (carry) {
            TransferAliasStore.MoveAliasCarry.COPIED -> tr("routing_history_panel.display_name_copied", "Display name copied")
            TransferAliasStore.MoveAliasCarry.SOURCE_UNSET -> tr("routing_history_panel.no_display_name_on_the_source",
                "No display name on the source")
            TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET -> tr("routing_history_panel.existing_destination_display_name_kept",
                "Existing destination display name kept")
            TransferAliasStore.MoveAliasCarry.FAILED -> tr("routing_history_panel.display_name_copy_unconfirmed",
                "Display name copy unconfirmed")
        })
    }
    if (entry.seen != RoutingHistory.Seen.UNCHECKED) {
        val state = when (entry.seen) {
            RoutingHistory.Seen.BOTH -> tr("routing_history_panel.both_clients_reported_this_job", "Both clients reported this job")
            RoutingHistory.Seen.SOURCE_ONLY -> tr("routing_history_panel.only_the_original_client_reported_this_job",
                "Only the original client reported this job")
            RoutingHistory.Seen.TARGET_ONLY -> tr("routing_history_panel.only_the_destination_reported_this_job",
                "Only the destination reported this job")
            else -> tr("routing_history_panel.neither_client_reported_this_job", "Neither client reported this job")
        }
        entry.check?.let { check ->
            check.source?.let { Text(tr("routing_history_panel.original_job", "Original job · {name}", it.name.lowercase())) }
            check.destination?.let { Text(tr("routing_history_panel.destination_job", "Destination job · {name}", it.name.lowercase())) }
            if (entry.evidence != null) Text(when (check.directory) {
                RoutingHistory.Directory.UNKNOWN -> tr("routing_history_panel.destination_folder_unconfirmed",
                    "Destination folder unconfirmed")
                RoutingHistory.Directory.SAME -> tr("routing_history_panel.reported_destination_folder_matches_the_approved_path",
                    "Reported destination folder matches the approved path")
                RoutingHistory.Directory.DIFFERENT -> tr("routing_history_panel.reported_destination_path_differs_review_it_in",
                    "Reported destination path differs. Review it in Details.")
            })
        }
        Text(tr("routing_history_panel.separate_reads_cannot_prove_a_move_or",
            "{state} · {date}. Separate reads cannot prove a move or where files are stored.",
            state, Date(entry.checkedAt)))
    }
    OutlinedButton(enabled = enabled && !running, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (!running && current()) {
            running = true
            scope.launch {
                try {
                    val state = inspect(entry)
                    failed = state == null || !current() || !withContext(Dispatchers.IO) {
                        current() && history.update(entry, state)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    failed = true
                } finally {
                    running = false
                }
            }
        }
    }) { Text(tr("routing_history_panel.check_both_clients_without_retrying", "Check both clients without retrying")) }
}

internal fun CarriedArt.routingResult() = when (this) {
    CarriedArt.MATCH -> tr("routing_history_panel.chosen_title_and_identity_copied", "Chosen title and identity copied.")
    CarriedArt.MATCH_WITH_IMPORT -> tr("routing_history_panel.chosen_title_and_identity_copied_imported_image",
        "Chosen title and identity copied. Imported image linked.")
    CarriedArt.IMPORT -> tr("routing_history_panel.imported_image_linked", "Imported image linked.")
    CarriedArt.CATEGORY -> tr("routing_history_panel.category_tile_copied", "Category tile copied.")
    CarriedArt.ALREADY_SET -> tr("routing_history_panel.destination_artwork_settings_kept", "Destination artwork settings kept.")
    CarriedArt.UNCONFIRMED -> tr("routing_history_panel.artwork_or_identification_copy_unconfirmed",
        "Artwork or identification copy unconfirmed.")
    CarriedArt.NONE -> tr("routing_history_panel.no_portable_artwork_or_identification_on_the",
        "No portable artwork or identification on the source.")
}
