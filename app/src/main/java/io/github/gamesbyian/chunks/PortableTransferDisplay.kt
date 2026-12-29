package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.TransferRowDensity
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
        val proposed = CombinedViewPreferences.decode(text.removePrefix(HEADER), TransferRowDensity.STANDARD)
        // Exact round-trip accepts only the published forms and strips no unrecognized fields.
        return proposed.takeIf { export(it) == text || exportWithoutStandardSize(it) == text }
    }

    /** What earlier versions wrote: no card size when it was Standard, and no display at all when it was plain. */
    private fun exportWithoutStandardSize(query: UnifiedTransferQuery): String? {
        if (query.rowPresentation.density != TransferRowDensity.STANDARD) return null
        val text = export(query).removeSuffix(";" + TransferRowDensity.STANDARD.name)
        return if (query.rowPresentation.textOnly || query.rowPresentation.fields.isNotEmpty()) text else text.removeSuffix(";0;")
    }

    fun applyTo(current: UnifiedTransferQuery, preview: UnifiedTransferQuery): UnifiedTransferQuery =
        current.copy(sortKey = preview.sortKey, direction = preview.direction,
            groupByEnvironment = preview.groupByEnvironment, groupByStatus = preview.groupByStatus,
            rowPresentation = preview.rowPresentation)
}

/** No identity crosses devices. Only an explicit, available subset may replace the current view. */
internal data class PortableViewScope(val local: Boolean, val remotes: Int, val filter: UnifiedTransferFilter,
                                      val display: UnifiedTransferQuery) {
    fun encode() = "CHUNKS-VIEW-V1\n${if (local) 1 else 0},$remotes,${filter.name}\n" +
        PortableTransferDisplay.export(display)

    fun remap(current: UnifiedTransferQuery, selected: Set<EnvironmentId>,
              available: (EnvironmentViewScope) -> Boolean): UnifiedTransferQuery? {
        if (selected.size != remotes || EnvironmentSnapshots.LOCAL in selected) return null
        val ids = if (local) selected + EnvironmentSnapshots.LOCAL else selected.toSet()
        val scope = EnvironmentViewScope.Only(ids)
        if (ids.isEmpty() || !available(scope)) return null
        return PortableTransferDisplay.applyTo(current, display).copy(scope = scope, filter = filter)
    }

    companion object {
        fun from(query: UnifiedTransferQuery): PortableViewScope? {
            val ids = (query.scope as? EnvironmentViewScope.Only)?.ids ?: return null
            if (ids.isEmpty() || ids.size > 64) return null
            return PortableViewScope(EnvironmentSnapshots.LOCAL in ids, ids.count { it != EnvironmentSnapshots.LOCAL },
                query.filter, PortableTransferDisplay.applyTo(UnifiedTransferQuery(), query))
        }

        fun parse(input: String): PortableViewScope? {
            if (input.length > PortableTransferDisplay.MAX_CHARS) return null
            val text = input.trim().replace("\r\n", "\n")
            val parts = text.split('\n', limit = 3)
            if (parts.size != 3 || parts[0] != "CHUNKS-VIEW-V1") return null
            val fields = parts[1].split(',')
            if (fields.size != 3) return null
            val count = fields[1].toIntOrNull()?.takeIf { it in 0..64 } ?: return null
            val local = fields[0] == "1"
            if (count + (if (local) 1 else 0) !in 1..64) return null
            val filter = UnifiedTransferFilter.entries.singleOrNull { it.name == fields[2] } ?: return null
            return PortableViewScope(local, count, filter, PortableTransferDisplay.parse(parts[2]) ?: return null)
                .takeIf { it.encode() == text }
        }
    }
}

@Composable
private fun RemapTransferView(template: PortableViewScope, current: UnifiedTransferQuery,
                              labels: Map<EnvironmentId, String>, available: (EnvironmentViewScope) -> Boolean,
                              apply: (UnifiedTransferQuery) -> Unit) {
    var chosen by remember(template, labels, current) { mutableStateOf(emptySet<EnvironmentId>()) }
    val local = EnvironmentSnapshots.LOCAL
    Text("Proposed client filter · ${template.filter.label()} · Local ${if (template.local) "included" else "excluded"}")
    Text("Choose ${template.remotes} remote accounts here. Selected ${chosen.size}. The current search stays in place.")
    if (template.remotes > 0) labels.forEach { (id, label) ->
        if (id != local && available(EnvironmentViewScope.Only(setOf(id)))) {
            val picked = id in chosen
            androidx.compose.material3.FilterChip(selected = picked,
                enabled = picked || chosen.size < template.remotes,
                onClick = { chosen = if (picked) chosen - id else chosen + id },
                label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
    if (chosen.isNotEmpty()) TextButton(onClick = { chosen = emptySet() },
        modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear account selection") }
    val ready = template.remap(current, chosen, available)
    if (ready == null) Text("Every required client must be available and selected before applying this view.")
    else Text("Show only " + (ready.scope as EnvironmentViewScope.Only).ids.joinToString(" · ") { labels.getValue(it) })
    OutlinedButton(enabled = ready != null, onClick = {
        template.remap(current, chosen, available)?.let(apply)
    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Apply view to selected clients") }
}

@Composable
internal fun PortableTransferDisplayControls(query: UnifiedTransferQuery,
    labels: Map<EnvironmentId, String> = emptyMap(), available: (EnvironmentViewScope) -> Boolean = { false },
    onApply: (UnifiedTransferQuery) -> Unit) {
    var exporting by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var scoped by remember { mutableStateOf<PortableViewScope?>(null) }
    var preview by remember { mutableStateOf<UnifiedTransferQuery?>(null) }
    var outcome by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Another device", style = MaterialTheme.typography.labelLarge)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { exporting = !exporting; importing = false }, modifier = place) {
                Text(if (exporting) "Hide copy" else "Copy from here")
            }
            OutlinedButton(onClick = {
                importing = !importing
                exporting = false
                input = ""
                preview = null
                outcome = null
            }, modifier = place) { Text(if (importing) "Hide paste" else "Paste to here") }
        }
        if (exporting) {
            val template = PortableViewScope.from(query)?.takeIf { available(query.scope) }
            var includeScope by remember(template) { mutableStateOf(false) }
            if (template != null) {
                OutlinedButton(onClick = { includeScope = !includeScope }, modifier = target) {
                    Text(if (includeScope) "Exclude client scope and filter" else "Include client scope and filter")
                }
                if (includeScope) Text("Includes the filter, Local selection and remote count only. Choose accounts again on import.")
            } else Text("Choose an available client subset to include its scope and filter.")
            val exact = if (includeScope && template != null) template.encode() else PortableTransferDisplay.export(query)
            val clipboard = rememberInformationClipboard(exact, sensitive = includeScope) {
                exporting && (!includeScope || available(query.scope))
            }
            Text("Copy the current sorting, grouping and row display to another device.",
                style = MaterialTheme.typography.bodySmall)
            SelectableInformation(clipboard) {
                Text(exact, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { clipboard.copy(exact) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Copy display preferences")
            }
        }
        if (importing) OutlinedTextField(value = input, onValueChange = {
            input = it.take(PortableTransferDisplay.MAX_CHARS + 1)
            preview = null
            outcome = null
        }, label = { Text("Display preferences text") }, modifier = Modifier.fillMaxWidth())
        if (importing) OutlinedButton(onClick = {
            scoped = PortableViewScope.parse(input)
            preview = scoped?.display ?: PortableTransferDisplay.parse(input)
            outcome = if (preview == null) "These display preferences could not be read." else null
            input = ""
        }, enabled = input.isNotBlank(), modifier = target) { Text("Review display import") }

        preview?.let { reviewed ->
            Text("Current: " + describeDisplay(query), style = MaterialTheme.typography.bodySmall)
            Text("Proposed: " + describeDisplay(reviewed), style = MaterialTheme.typography.bodySmall)
            val mapping = scoped
            if (mapping != null) RemapTransferView(mapping, query, labels, { scope ->
                scope is EnvironmentViewScope.Only && labels.keys.containsAll(scope.ids) && available(scope)
            }) {
                onApply(it)
                preview = null
                outcome = "Clients, filter and display are ready to apply."
            } else OutlinedButton(onClick = {
                onApply(PortableTransferDisplay.applyTo(query, reviewed))
                preview = null
                outcome = "Display preferences are ready to apply."
            }, modifier = target) { Text("Use display preferences") }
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
    val kind = if (presentation.textOnly) "Text only" else "With artwork"
    val fields = presentation.fields.sortedBy { it.ordinal }.joinToString(", ") { it.label() }
    return listOfNotNull(sort, ordering, combinedGroupingLabel(query), presentation.density.label() + " cards",
        kind, fields.takeIf(String::isNotEmpty)).joinToString(" · ")
}
