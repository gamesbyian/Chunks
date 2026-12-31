package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.text.DateFormat
import java.util.Date
import io.github.gamesbyian.chunks.l10n.tr

internal fun TransferRowDensity.label() = when (this) {
    TransferRowDensity.COMPACT -> tr("combined_row_presentation.compact", "Compact")
    TransferRowDensity.STANDARD -> tr("common.standard", "Standard")
    TransferRowDensity.ROOMY -> tr("combined_row_presentation.roomy", "Roomy")
}

@Composable
internal fun CombinedExpertRowFields(row: UnifiedTransferObservation, fields: Set<TransferRowField>) {
    if (fields.isEmpty()) return
    val values = TransferRowField.entries.filter { it in fields }.map { field ->
        field.label() + " · " + (field.reported(row) ?: tr("common.not_reported_2", "Not reported"))
    }
    Text(values.joinToString("\n"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues {
        if (TransferRowField.ADDED_DATE in fields) time(tr("common.added", "Added"), row.addedAtEpochMillis)
        if (TransferRowField.FINISHED_DATE in fields) time(tr("common.finished", "Finished"), row.finishedAtEpochMillis)
        if (TransferRowField.LAST_ACTIVE in fields) time(tr("combined_row_presentation.last_activity", "Last activity"), row.lastActiveAtEpochMillis)
        if (TransferRowField.AVAILABILITY in fields) ratio(tr("combined_row_presentation.available_copies", "Available copies"), row.swarm?.availabilityThousandths?.toLong())
    })
}

/** The value as this row's own client reported it, or null when it did not. */
internal fun TransferRowField.reported(row: UnifiedTransferObservation): String? = when (this) {
    TransferRowField.SIZE_BYTES -> row.sizeBytes?.let { tr("common.bytes", "{value} bytes", it) }
    TransferRowField.CONNECTED_PEERS -> row.peers?.toString()
    TransferRowField.ADDED_DATE -> row.addedAtEpochMillis?.let { DateFormat.getDateInstance().format(Date(it)) }
    TransferRowField.REMAINING_BYTES -> row.remainingWantedBytes?.let { tr("common.bytes", "{value} bytes", it) }
    TransferRowField.CONNECTED_SEEDS -> row.swarm?.connectedSeeds?.toString()
    TransferRowField.SWARM_SEEDS -> row.swarm?.trackerReportedSeeds?.toString()
    TransferRowField.SWARM_LEECHERS -> row.swarm?.trackerReportedLeechers?.toString()
    TransferRowField.AVAILABILITY -> row.swarm?.availabilityThousandths?.let {
        String.format(java.util.Locale.US, "%.2f", it / 1_000.0)
    }
    TransferRowField.TRACKERS -> row.trackers?.let {
        tr("combined_row_presentation.working_updating_failing_not_contacted",
            "{working} working, {updating} updating, {failing} failing, {notContacted} not contacted",
            it.working, it.updating, it.failing, it.notContacted)
    }
    TransferRowField.SAVE_FOLDER -> row.reportedSaveFolder
    // An unresolved local magnet has only a local locator, which is not an info hash.
    TransferRowField.INFO_HASH -> if (row.localIdentityUnresolved) null
        else row.key.identity.v1 ?: row.key.identity.v2 ?: row.key.infoHash
    TransferRowField.FINISHED_DATE -> row.finishedAtEpochMillis?.let { DateFormat.getDateInstance().format(Date(it)) }
    TransferRowField.UPLOADED_BYTES -> row.uploadedBytes?.let { tr("common.bytes", "{value} bytes", it) }
    TransferRowField.LAST_ACTIVE -> row.lastActiveAtEpochMillis?.let {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
    TransferRowField.QUEUE_PLACE -> row.clientQueuePlace?.toString()
    TransferRowField.CLIENT_LABELS -> row.clientLabels?.let { it.joinToString(", ").ifEmpty { tr("common.none", "None") } }
}

internal fun TransferRowField.label() = when (this) {
    TransferRowField.SIZE_BYTES -> tr("combined_row_presentation.exact_size", "Exact size")
    TransferRowField.CONNECTED_PEERS -> tr("common.connected_peers", "Connected peers")
    TransferRowField.ADDED_DATE -> tr("combined_row_presentation.added_date", "Added date")
    TransferRowField.REMAINING_BYTES -> tr("combined_row_presentation.remaining_bytes", "Remaining bytes")
    TransferRowField.CONNECTED_SEEDS -> tr("combined_row_presentation.connected_seeds", "Connected seeds")
    TransferRowField.SWARM_SEEDS -> tr("combined_row_presentation.tracker_reported_seeds", "Tracker-reported seeds")
    TransferRowField.SWARM_LEECHERS -> tr("combined_row_presentation.tracker_reported_leechers", "Tracker-reported leechers")
    TransferRowField.AVAILABILITY -> tr("combined_row_presentation.available_copies", "Available copies")
    TransferRowField.TRACKERS -> tr("combined_row_presentation.tracker_status", "Tracker status")
    TransferRowField.SAVE_FOLDER -> tr("combined_row_presentation.save_folder", "Save folder")
    TransferRowField.INFO_HASH -> tr("combined_row_presentation.info_hash", "Info hash")
    TransferRowField.CLIENT_LABELS -> tr("common.client_labels", "Client labels")
    TransferRowField.FINISHED_DATE -> tr("combined_row_presentation.finished_date", "Finished date")
    TransferRowField.UPLOADED_BYTES -> tr("combined_row_presentation.uploaded_bytes", "Uploaded bytes")
    TransferRowField.LAST_ACTIVE -> tr("combined_row_presentation.last_activity", "Last activity")
    TransferRowField.QUEUE_PLACE -> tr("combined_row_presentation.place_in_the_clients_queue", "Place in the client's queue")
}

internal fun UnifiedTransferFilter.label() = when (this) {
    UnifiedTransferFilter.ALL -> tr("combined_row_presentation.all_transfers", "All transfers")
    UnifiedTransferFilter.STARTED -> tr("common.started", "Started")
    UnifiedTransferFilter.STOPPED -> tr("common.stopped_2", "Stopped")
    UnifiedTransferFilter.COMPLETE -> tr("common.complete", "Complete")
    UnifiedTransferFilter.TRANSFERRING -> tr("combined_row_presentation.transferring", "Transferring")
    UnifiedTransferFilter.ATTENTION -> tr("common.needs_attention", "Needs attention")
    UnifiedTransferFilter.BELOW_FULL -> tr("combined_row_presentation.below_100", "Below 100%")
    UnifiedTransferFilter.TRACKER_ERROR -> tr("common.tracker_error", "Tracker error")
}

/**
 * Which clients, going by the lists they last sent, report none of a chosen value. Their rows sort last,
 * show "Not reported" and cannot match that filter. A client with an empty list says nothing either way.
 */
internal fun unreportedFacts(sources: List<EnvironmentTransferSnapshot>, labels: Map<EnvironmentId, String>,
    query: UnifiedTransferQuery): List<String> {
    val wanted = linkedMapOf<String, (UnifiedTransferObservation) -> Boolean>()
    val sort = CombinedSortChoices.first { it.first == query.sortKey }.second
    if (query.sortKey != UnifiedSortKey.NAME) wanted[sort] = { UnifiedTransferCatalog.sortValue(it, query.sortKey) != null }
    if (query.filter == UnifiedTransferFilter.TRACKER_ERROR) wanted[TransferRowField.TRACKERS.label()] = { it.trackers != null }
    TransferRowField.entries.filter { it in query.rowPresentation.fields }
        .forEach { field -> wanted[field.label()] = { field.reported(it) != null } }
    return sources.filter { it.transfers.isNotEmpty() }.mapNotNull { source ->
        val missing = wanted.filterValues { reports -> source.transfers.none(reports) }.keys
        if (missing.isEmpty()) null else (labels[source.environment] ?: tr("common.client", "Client")) + ": " + missing.joinToString(", ")
    }
}

@Composable
internal fun UnreportedFactsNote(sources: List<EnvironmentTransferSnapshot>, labels: Map<EnvironmentId, String>,
    query: UnifiedTransferQuery) {
    val lines = remember(sources, labels, query) { unreportedFacts(sources, labels, query) }
    if (lines.isNotEmpty()) Text(tr("combined_row_presentation.not_reported_by", "Not reported by\n{lines}", lines.joinToString("\n")), style = MaterialTheme.typography.bodySmall)
}
