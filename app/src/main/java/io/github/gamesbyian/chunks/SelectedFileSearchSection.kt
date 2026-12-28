package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** User-initiated search of observed file metadata only. Never persists queries or file paths. */
@Composable
internal fun SelectedFileSearchSection(
    targets: List<SelectedFileSearch.Target>,
    viewWitness: Any,
    viewCurrent: () -> Boolean,
    priorityRun: SelectedFilePriorityRun? = null,
    onPriority: (List<SelectedFileSearch.Match>, ClientFilePriority) -> Unit = { _, _ -> },
    onOpen: (UnifiedTransferKey) -> Unit
) {
    // A selection/session/visibility change disposes the coroutine and all private results.
    key(viewWitness, targets.map { it.key }) {
        ScopedSelectedFileSearch(targets, viewCurrent, priorityRun, onPriority, onOpen)
    }
}

@Composable
private fun ScopedSelectedFileSearch(
    targets: List<SelectedFileSearch.Target>,
    viewCurrent: () -> Boolean,
    priorityRun: SelectedFilePriorityRun?,
    onPriority: (List<SelectedFileSearch.Match>, ClientFilePriority) -> Unit,
    onOpen: (UnifiedTransferKey) -> Unit
) {
    if (targets.isEmpty()) return
    val latestView = rememberUpdatedState(viewCurrent)
    val latestTargets = rememberUpdatedState(targets)
    val coroutine = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var includeDefinitions by remember { mutableStateOf(false) }
    var showFilters by remember { mutableStateOf(false) }
    var filters by remember { mutableStateOf(SelectedFileSearch.Filters()) }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<SelectedFileSearch.Result?>(null) }
    var page by remember { mutableIntStateOf(0) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                expanded = !expanded
                if (!expanded) {
                    job?.cancel()
                    result = null
                    status = null
                    query = ""
                    includeDefinitions = false
                    showFilters = false
                    filters = SelectedFileSearch.Filters()
                }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (expanded) "Close file search" else "Find files across selected transfers")
            }
            if (!expanded) return@Column
            Text("Search file names and relative paths", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text("${targets.size} selected transfers. Reads torrent metadata only; matching a file does not prove its bytes exist or can be opened.",
                style = MaterialTheme.typography.bodySmall)
            if (targets.size > SelectedFileSearch.MAX_TRANSFERS) {
                Text("Select at most ${SelectedFileSearch.MAX_TRANSFERS} transfers for one search.")
                return@Column
            }
            OutlinedTextField(value = query, onValueChange = {
                if (it.length <= SelectedFileSearch.MAX_QUERY_LENGTH && it.none(Char::isISOControl)) {
                    query = it
                    result = null
                    status = null
                }
            }, enabled = !running, label = { Text("File name or path") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("selected-file-search-query"))
            OutlinedButton(enabled = !running, onClick = { showFilters = !showFilters },
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(when {
                    showFilters -> "Hide file filters"
                    filters.active -> "Edit active file filters"
                    else -> "Filter files"
                })
            }
            if (showFilters) FileSearchFilters(filters, targets, !running) {
                if (filters.owner != it.owner) includeDefinitions = false
                filters = it
                result = null
                status = null
            }
            if (!showFilters && filters.active) {
                val summary = listOfNotNull(
                    filters.extension.takeIf { it.isNotEmpty() }?.let { ".$it" },
                    filters.minimum.takeIf { it.isNotEmpty() }?.let { "at least $it bytes" },
                    filters.maximum.takeIf { it.isNotEmpty() }?.let { "up to $it bytes" },
                    filters.priority?.label(),
                    filters.progress?.label,
                    if (filters.acrossJobs) "Same file name and size in multiple transfers" else null,
                    filters.owner?.let { key ->
                        val index = targets.indexOfFirst { it.key == key }
                        targets.getOrNull(index)?.let { "only ${index + 1} · ${it.clientLabel} · ${it.transferName}" }
                    }
                )
                Text(summary.joinToString(" · "))
            }
            if (!filters.valid) Text("Enter an extension without a dot and a valid range of whole bytes.",
                color = MaterialTheme.colorScheme.error)
            if (targets.any { it.requiresDefinition && it.read != null && (filters.owner == null || it.key == filters.owner) }) {
                Text("For v2 and hybrid jobs, paused downloads on qBittorrent 4.6.3 and stopped transfers on 5.1.0, 5.1.2, 5.1.4 and 5.3.1 need two private .torrent reads to confirm the files. Chunks does not save the definitions. Other jobs can be searched separately.")
                OutlinedButton(onClick = {
                    includeDefinitions = !includeDefinitions
                    result = null
                    status = null
                }, enabled = !running, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                    stateDescription = if (includeDefinitions) "Included" else "Excluded"
                }) {
                    Text(if (includeDefinitions) "Exclude qBittorrent definitions" else "Include qBittorrent definitions in this search")
                }
            }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(enabled = !running && filters.valid && (query.isNotBlank() || filters.active),
                    onClick = {
                        if (running) return@OutlinedButton
                        val chosen = latestTargets.value.toList()
                        val submitted = query
                        val submittedFilters = filters
                        val consent = includeDefinitions
                        includeDefinitions = false
                        result = null
                        page = 0
                        status = "Reading selected transfers…"
                        running = true
                        job = coroutine.launch {
                            try {
                                val outcome = SelectedFileSearch.scan(submitted, chosen, filters = submittedFilters,
                                    includeDefinitions = consent, viewCurrent = { latestView.value() },
                                    progress = { done, total -> status = "Read $done of $total selected transfers." })
                                when (outcome) {
                                    is SelectedFileSearch.Outcome.Observed -> {
                                        if (latestView.value()) {
                                            result = outcome.result
                                            status = null
                                        }
                                    }
                                    SelectedFileSearch.Outcome.Revoked ->
                                        status = "Search stopped because the selected client or view changed."
                                    SelectedFileSearch.Outcome.InvalidRequest -> status = "Check the search and selection."
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } finally {
                                running = false
                            }
                        }
                    }, modifier = place) {
                    Text(if (running) "Searching…" else "Search selected files")
                }
                if (running) OutlinedButton(onClick = {
                    job?.cancel()
                    result = null
                    status = "Search cancelled."
                }, modifier = place) { Text("Cancel file search") }
            }
            status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }

            // Keep even completed results scoped to the current admitted owner, not merely the
            // previously successful transport response. No navigation on a revoked key.
            val current = result?.takeIf { latestView.value() }
            if (current != null) {
                Text("${current.matches.size} matches in observed file metadata.",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (current.matches.isNotEmpty()) {
                    Text("${current.matchedBytes} bytes across matched files. Repeated files count separately.")
                    if (current.unknownProgress < current.matches.size)
                        Text("${current.reportedRemaining} bytes remaining in files with reported progress.")
                    if (current.unknownProgress > 0)
                        Text("Files without reported progress · ${current.unknownProgress}")
                }
                if (current.hasCoverageGap) Text("Some selected transfers were not fully searched.",
                    color = MaterialTheme.colorScheme.error)
                Text("Coverage is limited to reported metadata; completeness is not independently verified.",
                    style = MaterialTheme.typography.bodySmall)
                val labels = targets.associateBy { it.key }
                current.sources.filter { it.coverage != SelectedFileSearch.Coverage.OBSERVED }.forEach { source ->
                    val label = labels[source.key] ?: return@forEach
                    Text("${label.clientLabel}: ${label.transferName}: ${coverageLabel(source.coverage)}",
                        style = MaterialTheme.typography.bodySmall)
                }
                val only = targets.singleOrNull()
                only?.routeRow?.let { row ->
                    FileRoutingReview(current, row, only.routeLabels) {
                        result === current && latestView.value() && only.authorized()
                    }
                }
                val writable = remember(targets) { targets.filter { it.writer != null }.map { it.key }.toSet() }
                val picks = remember(current.identity) { SelectedFilePicks(current.matches) }
                val choosable = priorityRun != null && current.matches.any { it.key in writable }
                if (choosable) SelectedFilePriorityReview(picks, writable, priorityRun?.running == true,
                    current = { result === current && latestView.value() }, onApply = onPriority)
                var order by remember(current.identity) { mutableStateOf(SelectedFileSearch.Order.SOURCE) }
                if (current.matches.size > 1) FileResultOrder(order, query.isNotBlank()) {
                    order = it
                    page = 0
                }
                val ordered = key(current.identity, order) {
                    androidx.compose.runtime.produceState<List<SelectedFileSearch.Match>?>(null) {
                        value = current.ordered(order)
                    }
                }.value
                if (ordered == null) {
                    Text("Ordering files…")
                    return@Column
                }
                val displayedOrder = order
                val displayedPage = page
                key(current.identity, displayedOrder, page) {
                    var selecting by remember { mutableStateOf(false) }
                    val start = page * SelectedFileSearch.PAGE_SIZE
                    val matches = ordered.subList(start, minOf(start + SelectedFileSearch.PAGE_SIZE, ordered.size))
                    if (matches.isNotEmpty()) {
                        BackHandler(enabled = selecting) { selecting = false }
                        OutlinedButton(
                            onClick = { selecting = !selecting },
                            modifier = Modifier.heightIn(min = 48.dp).semantics {
                                stateDescription = if (selecting) "Selecting file result text" else "File results"
                            }
                        ) { Text(if (selecting) "Done selecting text" else "Select text") }
                    }
                    if (selecting && matches.size > 1) {
                        val owners = remember(matches) { matches.map { it.key }.distinct() }
                        val paths = rememberInformationClipboard(matches, sensitive = true) {
                            selecting && result === current && page == displayedPage && order == displayedOrder &&
                                latestView.value() && owners.all { owner ->
                                    latestTargets.value.singleOrNull { it.key == owner }?.authorized?.invoke() == true
                                }
                        }
                        Text("One full path per line in the displayed order. The system clipboard may sync to other devices.")
                        OutlinedButton({ paths.copy(matches.joinToString("\n") { it.path }) },
                            Modifier.heightIn(min = 48.dp)) { Text("Copy ${matches.size} paths on this page") }
                    }
                    matches.forEach { match ->
                        val stillCurrent = {
                            result === current && page == displayedPage && order == displayedOrder && latestView.value() && latestTargets.value.any {
                                it.key == match.key && it.authorized()
                            }
                        }
                        if (choosable && !selecting) FileSearchPick(picks, match, priorityRun?.running != true)
                        FileSearchMatchRow(match, selecting, stillCurrent, { selecting }) {
                            if (!selecting && stillCurrent()) onOpen(match.key)
                        }
                    }
                }
                if (current.pageCount > 1) {
                    Text("Page ${page + 1} of ${current.pageCount}")
                    // Long localized labels must stay intact at narrow widths and large text.
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val cell = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton(onClick = { if (result === current && page == displayedPage && page > 0) page-- }, enabled = page > 0, modifier = place) {
                                Text("Previous files")
                            }
                            OutlinedButton(onClick = { if (result === current && page == displayedPage && page + 1 < current.pageCount) page++ }, enabled = page + 1 < current.pageCount, modifier = place) {
                                Text("Next files")
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun coverageLabel(coverage: SelectedFileSearch.Coverage): String = when (coverage) {
    SelectedFileSearch.Coverage.OBSERVED -> "Reported files searched"
    SelectedFileSearch.Coverage.METADATA_PENDING -> "Torrent metadata pending"
    SelectedFileSearch.Coverage.EMPTY_OR_UNKNOWN -> "No file list confirmed"
    SelectedFileSearch.Coverage.UNAVAILABLE -> "File list unavailable"
    SelectedFileSearch.Coverage.LIMITED -> "Search limit reached"
    SelectedFileSearch.Coverage.INVALID -> "Ambiguous or invalid file metadata"
}

@Composable
private fun FileSearchPick(picks: SelectedFilePicks, match: SelectedFileSearch.Match, enabled: Boolean) {
    val chosen = (match.key to match.index) in picks.chosen
    androidx.compose.material3.FilterChip(chosen, { picks.toggle(match) },
        { Text(if (chosen) "Chosen" else "Choose file") }, enabled = enabled)
}

@Composable
private fun FileSearchMatchRow(
    match: SelectedFileSearch.Match,
    selecting: Boolean,
    authorized: () -> Boolean,
    selectionActive: () -> Boolean,
    onOpen: () -> Unit
) {
    val clipboard = rememberInformationClipboard(match, sensitive = true, authorized = authorized)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (selecting) {
            val selectionClipboard = rememberInformationClipboard(match, sensitive = true) {
                selectionActive() && authorized()
            }
            SelectableInformation(selectionClipboard) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { FileSearchMatchFacts(match) }
            }
        } else {
            FileSearchMatchFacts(match)
        }
        OutlinedButton(
            onClick = { clipboard.copy(match.path) },
            modifier = Modifier.heightIn(min = 48.dp)
        ) { Text("Copy full file path") }
        if (!selecting) {
            OutlinedButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Open transfer details")
            }
        }
    }
}

@Composable
private fun FileSearchMatchFacts(match: SelectedFileSearch.Match) {
    Text(match.path, style = MaterialTheme.typography.bodyMedium)
    Text("${match.clientLabel} · ${match.transferName}", style = MaterialTheme.typography.bodySmall)
    Text("File index ${match.index} · ${match.sizeBytes} bytes · completed: " +
        (match.completedBytes?.let { "$it bytes" } ?: "unknown"), style = MaterialTheme.typography.bodySmall)
    Text("Reported priority · ${match.priority.label()}", style = MaterialTheme.typography.bodySmall)
    Text("Observed " + DateFormat.getDateTimeInstance().format(Date(match.observedAtMillis)),
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { time("Observed", match.observedAtMillis) })
}

@Composable
private fun FileSearchFilters(
    filters: SelectedFileSearch.Filters,
    targets: List<SelectedFileSearch.Target>,
    enabled: Boolean,
    change: (SelectedFileSearch.Filters) -> Unit
) {
    val full = Modifier.fillMaxWidth()
    val control = full.heightIn(min = 48.dp)
    Text("Leave fields empty for no limit. You can search using filters alone.")
    OutlinedTextField(filters.extension, {
        if (it.length <= 64 && it.none(Char::isISOControl)) change(filters.copy(extension = it))
    }, full.testTag("file-filter-extension"), enabled = enabled, label = { Text("Extension without dot") }, singleLine = true)
    OutlinedTextField(filters.minimum, {
        if (it.length <= 19 && it.none(Char::isISOControl)) change(filters.copy(minimum = it))
    }, full, enabled = enabled, label = { Text("Minimum bytes") }, singleLine = true)
    OutlinedTextField(filters.maximum, {
        if (it.length <= 19 && it.none(Char::isISOControl)) change(filters.copy(maximum = it))
    }, full, enabled = enabled, label = { Text("Maximum bytes") }, singleLine = true)
    var progress by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ progress = true }, control, enabled = enabled) {
            Text("Reported progress · " + (filters.progress?.label ?: "Any"))
        }
        DropdownMenu(progress, { progress = false }) {
            for (value in listOf<SelectedFileSearch.Progress?>(null) + SelectedFileSearch.Progress.entries) {
                DropdownMenuItem(text = { Text(value?.label ?: "Any progress") }, onClick = {
                    progress = false
                    change(filters.copy(progress = value))
                })
            }
        }
    }
    var priorities by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ priorities = true }, control, enabled = enabled) {
            Text("Priority · " + (filters.priority?.label() ?: "Any"))
        }
        DropdownMenu(priorities, { priorities = false }) {
            for (value in listOf<ClientFilePriority?>(null) + ClientFilePriority.entries) {
                DropdownMenuItem(text = { Text(value?.label() ?: "Any priority") }, onClick = {
                    priorities = false
                    change(filters.copy(priority = value))
                })
            }
        }
    }
    var owners by remember { mutableStateOf(false) }
    fun label(index: Int) = if (index < 0) "All selected transfers" else targets[index].let {
        "${index + 1} · ${it.clientLabel} · ${it.transferName}"
    }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ owners = true }, control, enabled = enabled) {
            Text("Transfer · " + label(targets.indexOfFirst { it.key == filters.owner }))
        }
        DropdownMenu(owners, { owners = false }) {
            for (index in -1 until targets.size) {
                DropdownMenuItem(text = { Text(label(index)) }, onClick = {
                    owners = false
                    change(filters.copy(owner = targets.getOrNull(index)?.key, acrossJobs = filters.acrossJobs && index == -1))
                })
            }
        }
    }
    if (targets.size > 1 && filters.owner == null) {
        androidx.compose.material3.FilterChip(filters.acrossJobs,
            { change(filters.copy(acrossJobs = !filters.acrossJobs)) },
            { Text("Same name and size in multiple transfers") }, enabled = enabled)
        if (filters.acrossJobs) Text("Compare exact file names including case, ignoring folders. Only matches passing all filters count. Equal names and sizes cannot prove identical content or shared storage.")
    }
    OutlinedButton({ change(SelectedFileSearch.Filters()) }, control, enabled = enabled && filters.active) {
        Text("Clear file filters")
    }
}

@Composable
private fun FileResultOrder(order: SelectedFileSearch.Order, hasQuery: Boolean, choose: (SelectedFileSearch.Order) -> Unit) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ open = true }, Modifier.heightIn(min = 48.dp)) { Text("Sort files · ${order.label}") }
        DropdownMenu(open, { open = false }) {
            SelectedFileSearch.Order.entries.forEach { option ->
                if (hasQuery || option != SelectedFileSearch.Order.RELEVANCE) {
                    DropdownMenuItem(text = { Text(option.label) }, onClick = {
                        choose(option)
                        open = false
                    })
                }
            }
        }
    }
    if (order == SelectedFileSearch.Order.REMAINING) Text("Files without reported progress appear last.")
}
