package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery

internal object PortableTransferDisplay {
    private const val HEADER = "CHUNKS-TRANSFER-DISPLAY-V1\n"
    const val MAX_CHARS = 512

    fun export(query: UnifiedTransferQuery): String =
        HEADER + CombinedViewPreferences.encode(applyTo(UnifiedTransferQuery(), query))

    fun parse(input: String): UnifiedTransferQuery? {
        if (input.length > MAX_CHARS) return null
        val text = input.trim().replace("\r\n", "\n")
        if (!text.startsWith(HEADER)) return null
        val proposed = CombinedViewPreferences.decode(text.removePrefix(HEADER))
        // Exact round-trip accepts only the published version and strips no unrecognized fields.
        return proposed.takeIf { export(it) == text }
    }

    fun applyTo(current: UnifiedTransferQuery, preview: UnifiedTransferQuery): UnifiedTransferQuery =
        current.copy(sortKey = preview.sortKey, direction = preview.direction,
            groupByEnvironment = preview.groupByEnvironment, groupByStatus = preview.groupByStatus,
            rowPresentation = preview.rowPresentation)
}

@Composable
internal fun PortableTransferDisplayControls(query: UnifiedTransferQuery, onApply: (UnifiedTransferQuery) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<UnifiedTransferQuery?>(null) }
    var outcome by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    OutlinedButton(onClick = {
        open = !open
        exporting = false
        input = ""
        preview = null
        outcome = null
    }, modifier = target) { Text(if (open) "Hide display preferences transfer" else "Transfer display preferences") }
    if (!open) return

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { exporting = !exporting }, modifier = target) {
            Text(if (exporting) "Hide display export" else "Review display export")
        }
        if (exporting) {
            val exact = PortableTransferDisplay.export(query)
            val clipboard = rememberInformationClipboard(exact, sensitive = false) { open && exporting }
            Text("Copy the current sorting, grouping and row display to another device.",
                style = MaterialTheme.typography.bodySmall)
            SelectableInformation(clipboard) {
                Text(exact, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { clipboard.copy(exact) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Copy display preferences")
            }
        }
        OutlinedTextField(value = input, onValueChange = {
            input = it.take(PortableTransferDisplay.MAX_CHARS + 1)
            preview = null
            outcome = null
        }, label = { Text("Display preferences text") }, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = {
            preview = PortableTransferDisplay.parse(input)
            outcome = if (preview == null) "These display preferences could not be read." else null
            input = ""
        }, enabled = input.isNotBlank(), modifier = target) { Text("Review display import") }

        preview?.let { reviewed ->
            Text("Current: " + describeDisplay(query), style = MaterialTheme.typography.bodySmall)
            Text("Proposed: " + describeDisplay(reviewed), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                onApply(PortableTransferDisplay.applyTo(query, reviewed))
                preview = null
                outcome = "Display preferences applied."
            }, modifier = target) { Text("Apply display preferences") }
            TextButton(onClick = { preview = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel display import")
            }
        }
        outcome?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

internal fun describeDisplay(query: UnifiedTransferQuery): String {
    val sort = CombinedSortChoices.first { it.first == query.sortKey }.second
    val ordering = TransferSortOrdering.label(query.sortKey.orderingKind(), query.direction)
    val presentation = query.rowPresentation
    val kind = if (presentation.textOnly) "Text-only rows" else "Rows with artwork"
    val fields = presentation.fields.sortedBy { it.ordinal }.joinToString(", ") { it.label() }
    return listOfNotNull(sort, ordering, combinedGroupingLabel(query), presentation.density.label(),
        kind, fields.takeIf(String::isNotEmpty)).joinToString(" · ")
}
