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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CombinedRowPresentationControls(
    presentation: TransferRowPresentation,
    onChange: (TransferRowPresentation) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Transfer row display", style = MaterialTheme.typography.labelLarge)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val touchTarget = Modifier.heightIn(min = 48.dp)
            FilterChip(
                selected = presentation.textOnly,
                onClick = { onChange(presentation.copy(textOnly = !presentation.textOnly)) },
                label = { Text("Text-only rows") },
                modifier = touchTarget
            )
            rowFieldChoices.forEach { field ->
                val shown = field in presentation.fields
                FilterChip(
                    selected = shown,
                    onClick = {
                        val fields = if (shown) presentation.fields - field else presentation.fields + field
                        onChange(presentation.copy(fields = fields))
                    },
                    label = { Text(field.label()) },
                    modifier = touchTarget
                )
            }
        }
        Text("Row spacing", style = MaterialTheme.typography.labelLarge)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            TransferRowDensity.entries.forEach { density ->
                FilterChip(
                    selected = presentation.density == density,
                    onClick = { if (presentation.density != density) onChange(presentation.copy(density = density)) },
                    label = { Text(density.label()) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}

internal fun TransferRowDensity.label() = when (this) {
    TransferRowDensity.COMPACT -> "Compact rows"
    TransferRowDensity.STANDARD -> "Standard rows"
    TransferRowDensity.ROOMY -> "Roomy rows"
}

/** What a card can show besides its everyday facts. An expanded card always shows the added date, so it is no choice here. */
internal val rowFieldChoices = TransferRowField.entries - TransferRowField.ADDED_DATE

@Composable
internal fun CombinedExpertRowFields(row: UnifiedTransferObservation, fields: Set<TransferRowField>) {
    if (fields.none { it in rowFieldChoices }) return
    val values = rowFieldChoices.filter { it in fields }.map { field ->
        field.label() + " · " + (field.reported(row) ?: "Not reported")
    }
    Text(values.joinToString("\n"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues {
        if (TransferRowField.FINISHED_DATE in fields) time("Finished", row.finishedAtEpochMillis)
        if (TransferRowField.LAST_ACTIVE in fields) time("Last activity", row.lastActiveAtEpochMillis)
        if (TransferRowField.AVAILABILITY in fields) ratio("Available copies", row.swarm?.availabilityThousandths?.toLong())
    })
}

/** The value as this row's own client reported it, or null when it did not. */
internal fun TransferRowField.reported(row: UnifiedTransferObservation): String? = when (this) {
    TransferRowField.SIZE_BYTES -> row.sizeBytes?.let { "$it bytes" }
    TransferRowField.CONNECTED_PEERS -> row.peers?.toString()
    TransferRowField.ADDED_DATE -> row.addedAtEpochMillis?.let { DateFormat.getDateInstance().format(Date(it)) }
    TransferRowField.REMAINING_BYTES -> row.remainingWantedBytes?.let { "$it bytes" }
    TransferRowField.CONNECTED_SEEDS -> row.swarm?.connectedSeeds?.toString()
    TransferRowField.SWARM_SEEDS -> row.swarm?.trackerReportedSeeds?.toString()
    TransferRowField.SWARM_LEECHERS -> row.swarm?.trackerReportedLeechers?.toString()
    TransferRowField.AVAILABILITY -> row.swarm?.availabilityThousandths?.let {
        String.format(java.util.Locale.US, "%.2f", it / 1_000.0)
    }
    TransferRowField.TRACKERS -> row.trackers?.let {
        "${it.working} working, ${it.updating} updating, ${it.failing} failing, ${it.notContacted} not contacted"
    }
    TransferRowField.SAVE_FOLDER -> row.reportedSaveFolder
    // An unresolved local magnet has only a local locator, which is not an info hash.
    TransferRowField.INFO_HASH -> if (row.localIdentityUnresolved) null
        else row.key.identity.v1 ?: row.key.identity.v2 ?: row.key.infoHash
    TransferRowField.FINISHED_DATE -> row.finishedAtEpochMillis?.let { DateFormat.getDateInstance().format(Date(it)) }
    TransferRowField.UPLOADED_BYTES -> row.uploadedBytes?.let { "$it bytes" }
    TransferRowField.LAST_ACTIVE -> row.lastActiveAtEpochMillis?.let {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
    TransferRowField.QUEUE_PLACE -> row.clientQueuePlace?.toString()
    TransferRowField.CLIENT_LABELS -> row.clientLabels?.let { it.joinToString(", ").ifEmpty { "None" } }
}

internal fun TransferRowField.label() = when (this) {
    TransferRowField.SIZE_BYTES -> "Exact size"
    TransferRowField.CONNECTED_PEERS -> "Connected peers"
    TransferRowField.ADDED_DATE -> "Added date"
    TransferRowField.REMAINING_BYTES -> "Remaining bytes"
    TransferRowField.CONNECTED_SEEDS -> "Connected seeds"
    TransferRowField.SWARM_SEEDS -> "Tracker-reported seeds"
    TransferRowField.SWARM_LEECHERS -> "Tracker-reported leechers"
    TransferRowField.AVAILABILITY -> "Available copies"
    TransferRowField.TRACKERS -> "Tracker status"
    TransferRowField.SAVE_FOLDER -> "Save folder"
    TransferRowField.INFO_HASH -> "Info hash"
    TransferRowField.CLIENT_LABELS -> "Client labels"
    TransferRowField.FINISHED_DATE -> "Finished date"
    TransferRowField.UPLOADED_BYTES -> "Uploaded bytes"
    TransferRowField.LAST_ACTIVE -> "Last activity"
    TransferRowField.QUEUE_PLACE -> "Place in the client's queue"
}

internal fun UnifiedTransferFilter.label() = when (this) {
    UnifiedTransferFilter.ALL -> "All transfers"
    UnifiedTransferFilter.STARTED -> "Started"
    UnifiedTransferFilter.STOPPED -> "Stopped"
    UnifiedTransferFilter.COMPLETE -> "Complete"
    UnifiedTransferFilter.TRANSFERRING -> "Transferring"
    UnifiedTransferFilter.ATTENTION -> "Needs attention"
    UnifiedTransferFilter.BELOW_FULL -> "Below 100%"
    UnifiedTransferFilter.TRACKER_ERROR -> "Tracker error"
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
    rowFieldChoices.filter { it in query.rowPresentation.fields }
        .forEach { field -> wanted[field.label()] = { field.reported(it) != null } }
    return sources.filter { it.transfers.isNotEmpty() }.mapNotNull { source ->
        val missing = wanted.filterValues { reports -> source.transfers.none(reports) }.keys
        if (missing.isEmpty()) null else (labels[source.environment] ?: "Client") + ": " + missing.joinToString(", ")
    }
}

@Composable
internal fun UnreportedFactsNote(sources: List<EnvironmentTransferSnapshot>, labels: Map<EnvironmentId, String>,
    query: UnifiedTransferQuery) {
    val lines = remember(sources, labels, query) { unreportedFacts(sources, labels, query) }
    if (lines.isNotEmpty()) Text("Not reported by\n" + lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
}
