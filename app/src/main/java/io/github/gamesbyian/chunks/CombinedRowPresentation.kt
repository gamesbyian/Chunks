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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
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
            TransferRowField.entries.forEach { field ->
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

@Composable
internal fun CombinedExpertRowFields(row: UnifiedTransferObservation, fields: Set<TransferRowField>) {
    if (fields.isEmpty()) return
    val values = TransferRowField.entries.filter { it in fields }.map { field ->
        val value = when (field) {
            TransferRowField.SIZE_BYTES -> row.sizeBytes?.let { "$it bytes" }
            TransferRowField.CONNECTED_PEERS -> row.peers?.toString()
            TransferRowField.ADDED_DATE -> row.addedAtEpochMillis?.let { DateFormat.getDateInstance().format(Date(it)) }
            TransferRowField.COMPLETED_BYTES -> row.completedPayloadBytes?.let { "$it bytes" }
            TransferRowField.SEED_RATIO -> row.ratioThousandths?.let { java.math.BigDecimal.valueOf(it, 3).toPlainString() }
            TransferRowField.TRACKER_FAILURES -> row.trackers?.failing?.toString()
        }
        field.label() + " · " + (value ?: "Not reported")
    }
    Text(values.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
}

internal fun TransferRowField.label() = when (this) {
    TransferRowField.SIZE_BYTES -> "Exact size"
    TransferRowField.CONNECTED_PEERS -> "Connected peers"
    TransferRowField.ADDED_DATE -> "Added date"
    TransferRowField.COMPLETED_BYTES -> "Completed bytes"
    TransferRowField.SEED_RATIO -> "Seed ratio"
    TransferRowField.TRACKER_FAILURES -> "Failed trackers"
}
