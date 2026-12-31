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
import io.github.gamesbyian.chunks.l10n.tr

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
                Text(if (expanded) tr("selected_file_search_section.close_file_search", "Close file search") else tr("selected_file_search_section.find_files_across_selected_transfers",
                    "Find files across selected transfers"))
            }
            if (!expanded) return@Column
            Text(tr("selected_file_search_section.search_file_names_and_relative_paths", "Search file names and relative paths"), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text(tr("selected_file_search_section.selected_transfers_reads_torrent_metadata_only_matching",
                "{targetsCount} selected transfers. Reads torrent metadata only; matching a file does not prove its bytes exist or " +
                "can be opened.",
                targets.size),
                style = MaterialTheme.typography.bodySmall)
            if (targets.size > SelectedFileSearch.MAX_TRANSFERS) {
                Text(tr("selected_file_search_section.select_at_most_transfers_for_one_search",
                    "Select at most {maxTRANSFERS} transfers for one search.",
                    SelectedFileSearch.MAX_TRANSFERS))
                return@Column
            }
            OutlinedTextField(value = query, onValueChange = {
                if (it.length <= SelectedFileSearch.MAX_QUERY_LENGTH && it.none(Char::isISOControl)) {
                    query = it
                    result = null
                    status = null
                }
            }, enabled = !running, label = { Text(tr("selected_file_search_section.file_name_or_path", "File name or path")) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("selected-file-search-query"))
            OutlinedButton(enabled = !running, onClick = { showFilters = !showFilters },
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(when {
                    showFilters -> tr("selected_file_search_section.hide_file_filters", "Hide file filters")
                    filters.active -> tr("selected_file_search_section.edit_active_file_filters", "Edit active file filters")
                    else -> tr("selected_file_search_section.filter_files", "Filter files")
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
                    filters.minimum.takeIf { it.isNotEmpty() }?.let { tr("selected_file_search_section.at_least_bytes",
                        "at least {value} bytes",
                        it) },
                    filters.maximum.takeIf { it.isNotEmpty() }?.let { tr("selected_file_search_section.up_to_bytes",
                        "up to {value} bytes",
                        it) },
                    filters.priority?.label(),
                    filters.progress?.label,
                    if (filters.acrossJobs) tr("selected_file_search_section.same_file_name_and_size_in_multiple",
                        "Same file name and size in multiple transfers") else null,
                    filters.owner?.let { key ->
                        val index = targets.indexOfFirst { it.key == key }
                        targets.getOrNull(index)?.let { "only ${index + 1} · ${it.clientLabel} · ${it.transferName}" }
                    }
                )
                Text(summary.joinToString(" · "))
            }
            if (!filters.valid) Text(tr("selected_file_search_section.enter_an_extension_without_a_dot_and",
                "Enter an extension without a dot and a valid range of whole bytes."),
                color = MaterialTheme.colorScheme.error)
            if (targets.any { it.requiresDefinition && it.read != null && (filters.owner == null || it.key == filters.owner) }) {
                Text(tr("selected_file_search_section.for_v2_and_hybrid_jobs_paused_downloads",
                    "For v2 and hybrid jobs, paused downloads on qBittorrent 4.6.3 and stopped transfers on 5.1.0, 5.1.2, 5.1.4 and " +
                    "5.3.1 need two private .torrent reads to confirm the files. Chunks does not save the definitions. Other jobs can " +
                    "be searched separately."))
                OutlinedButton(onClick = {
                    includeDefinitions = !includeDefinitions
                    result = null
                    status = null
                }, enabled = !running, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                    stateDescription = if (includeDefinitions) tr("selected_file_search_section.included", "Included") else tr("selected_file_search_section.excluded", "Excluded")
                }) {
                    Text(if (includeDefinitions) tr("selected_file_search_section.exclude_qbittorrent_definitions",
                        "Exclude qBittorrent definitions") else tr("selected_file_search_section.include_qbittorrent_definitions_in_this_search",
                        "Include qBittorrent definitions in this search"))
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
                        status = tr("selected_file_search_section.reading_selected_transfers", "Reading selected transfers…")
                        running = true
                        job = coroutine.launch {
                            try {
                                val outcome = SelectedFileSearch.scan(submitted, chosen, filters = submittedFilters,
                                    includeDefinitions = consent, viewCurrent = { latestView.value() },
                                    progress = { done, total -> status = tr("selected_file_search_section.read_of_selected_transfers",
                                        "Read {done} of {total} selected transfers.",
                                        done, total) })
                                when (outcome) {
                                    is SelectedFileSearch.Outcome.Observed -> {
                                        if (latestView.value()) {
                                            result = outcome.result
                                            status = null
                                        }
                                    }
                                    SelectedFileSearch.Outcome.Revoked ->
                                        status = tr("selected_file_search_section.search_stopped_because_the_selected_client_or",
                                            "Search stopped because the selected client or view changed.")
                                    SelectedFileSearch.Outcome.InvalidRequest -> status = tr("selected_file_search_section.check_the_search_and_selection",
                                        "Check the search and selection.")
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } finally {
                                running = false
                            }
                        }
                    }, modifier = place) {
                    Text(if (running) tr("selected_file_search_section.searching", "Searching…") else tr("selected_file_search_section.search_selected_files", "Search selected files"))
                }
                if (running) OutlinedButton(onClick = {
                    job?.cancel()
                    result = null
                    status = tr("common.search_cancelled", "Search cancelled.")
                }, modifier = place) { Text(tr("common.cancel_file_search", "Cancel file search")) }
            }
            status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }

            // Keep even completed results scoped to the current admitted owner, not merely the
            // previously successful transport response. No navigation on a revoked key.
            val current = result?.takeIf { latestView.value() }
            if (current != null) {
                Text(tr("selected_file_search_section.matches_in_observed_file_metadata",
                    "{matchesCount} matches in observed file metadata.",
                    current.matches.size),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (current.matches.isNotEmpty()) {
                    Text(tr("selected_file_search_section.bytes_across_matched_files_repeated_files_count",
                        "{matchedBytes} bytes across matched files. Repeated files count separately.",
                        current.matchedBytes))
                    if (current.unknownProgress < current.matches.size)
                        Text(tr("selected_file_search_section.bytes_remaining_in_files_with_reported_progress",
                            "{reportedRemaining} bytes remaining in files with reported progress.",
                            current.reportedRemaining))
                    if (current.unknownProgress > 0)
                        Text(tr("selected_file_search_section.files_without_reported_progress",
                            "Files without reported progress · {unknownProgress}",
                            current.unknownProgress))
                }
                if (current.hasCoverageGap) Text(tr("selected_file_search_section.some_selected_transfers_were_not_fully_searched",
                    "Some selected transfers were not fully searched."),
                    color = MaterialTheme.colorScheme.error)
                Text(tr("selected_file_search_section.coverage_is_limited_to_reported_metadata_completeness",
                    "Coverage is limited to reported metadata; completeness is not independently verified."),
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
                    Text(tr("selected_file_search_section.ordering_files", "Ordering files…"))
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
                                stateDescription = if (selecting) tr("selected_file_search_section.selecting_file_result_text",
                                    "Selecting file result text") else tr("selected_file_search_section.file_results",
                                    "File results")
                            }
                        ) { Text(if (selecting) tr("common.done_selecting_text", "Done selecting text") else tr("common.select_text", "Select text")) }
                    }
                    if (selecting && matches.size > 1) {
                        val owners = remember(matches) { matches.map { it.key }.distinct() }
                        val paths = rememberInformationClipboard(matches, sensitive = true) {
                            selecting && result === current && page == displayedPage && order == displayedOrder &&
                                latestView.value() && owners.all { owner ->
                                    latestTargets.value.singleOrNull { it.key == owner }?.authorized?.invoke() == true
                                }
                        }
                        Text(tr("selected_file_search_section.one_full_path_per_line_in_the",
                            "One full path per line in the displayed order. The system clipboard may sync to other devices."))
                        OutlinedButton({ paths.copy(matches.joinToString("\n") { it.path }) },
                            Modifier.heightIn(min = 48.dp)) { Text(tr("selected_file_search_section.copy_paths_on_this_page",
                                "Copy {matchesCount} paths on this page",
                                matches.size)) }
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
                    Text(tr("selected_file_search_section.page_of", "Page {page} of {pageCount}", page + 1, current.pageCount))
                    // Long localized labels must stay intact at narrow widths and large text.
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val cell = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton(onClick = { if (result === current && page == displayedPage && page > 0) page-- }, enabled = page > 0, modifier = place) {
                                Text(tr("common.previous_files", "Previous files"))
                            }
                            OutlinedButton(onClick = { if (result === current && page == displayedPage && page + 1 < current.pageCount) page++ }, enabled = page + 1 < current.pageCount, modifier = place) {
                                Text(tr("common.next_files", "Next files"))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun coverageLabel(coverage: SelectedFileSearch.Coverage): String = when (coverage) {
    SelectedFileSearch.Coverage.OBSERVED -> tr("selected_file_search_section.reported_files_searched", "Reported files searched")
    SelectedFileSearch.Coverage.METADATA_PENDING -> tr("selected_file_search_section.torrent_metadata_pending", "Torrent metadata pending")
    SelectedFileSearch.Coverage.EMPTY_OR_UNKNOWN -> tr("selected_file_search_section.no_file_list_confirmed", "No file list confirmed")
    SelectedFileSearch.Coverage.UNAVAILABLE -> tr("selected_file_search_section.file_list_unavailable", "File list unavailable")
    SelectedFileSearch.Coverage.LIMITED -> tr("selected_file_search_section.search_limit_reached", "Search limit reached")
    SelectedFileSearch.Coverage.INVALID -> tr("selected_file_search_section.ambiguous_or_invalid_file_metadata",
        "Ambiguous or invalid file metadata")
}

@Composable
private fun FileSearchPick(picks: SelectedFilePicks, match: SelectedFileSearch.Match, enabled: Boolean) {
    val chosen = (match.key to match.index) in picks.chosen
    androidx.compose.material3.FilterChip(chosen, { picks.toggle(match) },
        { Text(if (chosen) tr("selected_file_search_section.chosen", "Chosen") else tr("selected_file_search_section.choose_file", "Choose file")) }, enabled = enabled)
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
        ) { Text(tr("common.copy_full_file_path", "Copy full file path")) }
        if (!selecting) {
            OutlinedButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("selected_file_search_section.open_transfer_details", "Open transfer details"))
            }
        }
    }
}

@Composable
private fun FileSearchMatchFacts(match: SelectedFileSearch.Match) {
    Text(match.path, style = MaterialTheme.typography.bodyMedium)
    Text("${match.clientLabel} · ${match.transferName}", style = MaterialTheme.typography.bodySmall)
    Text(tr("selected_file_search_section.file_index_bytes_completed",
        "File index {index} · {sizeBytes} bytes · completed: {completedBytes}",
        match.index, match.sizeBytes, (match.completedBytes?.let { tr("common.bytes", "{value} bytes", it) } ?: tr("common.unknown", "unknown"))), style = MaterialTheme.typography.bodySmall)
    Text(tr("selected_file_search_section.reported_priority", "Reported priority · {priorityLabel}", match.priority.label()), style = MaterialTheme.typography.bodySmall)
    Text(tr("selected_file_search_section.observed",
        "Observed {getDateTimeInstanceFormat}",
        DateFormat.getDateTimeInstance().format(Date(match.observedAtMillis))),
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { time(tr("common.observed", "Observed"), match.observedAtMillis) })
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
    Text(tr("selected_file_search_section.leave_fields_empty_for_no_limit_you",
        "Leave fields empty for no limit. You can search using filters alone."))
    OutlinedTextField(filters.extension, {
        if (it.length <= 64 && it.none(Char::isISOControl)) change(filters.copy(extension = it))
    }, full.testTag("file-filter-extension"), enabled = enabled, label = { Text(tr("selected_file_search_section.extension_without_dot",
        "Extension without dot")) }, singleLine = true)
    OutlinedTextField(filters.minimum, {
        if (it.length <= 19 && it.none(Char::isISOControl)) change(filters.copy(minimum = it))
    }, full, enabled = enabled, label = { Text(tr("selected_file_search_section.minimum_bytes", "Minimum bytes")) }, singleLine = true)
    OutlinedTextField(filters.maximum, {
        if (it.length <= 19 && it.none(Char::isISOControl)) change(filters.copy(maximum = it))
    }, full, enabled = enabled, label = { Text(tr("selected_file_search_section.maximum_bytes", "Maximum bytes")) }, singleLine = true)
    var progress by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ progress = true }, control, enabled = enabled) {
            Text(tr("selected_file_search_section.reported_progress",
                "Reported progress · {progressLabel}",
                (filters.progress?.label ?: tr("common.any", "Any"))))
        }
        DropdownMenu(progress, { progress = false }) {
            for (value in listOf<SelectedFileSearch.Progress?>(null) + SelectedFileSearch.Progress.entries) {
                DropdownMenuItem(text = { Text(value?.label ?: tr("selected_file_search_section.any_progress", "Any progress")) }, onClick = {
                    progress = false
                    change(filters.copy(progress = value))
                })
            }
        }
    }
    var priorities by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ priorities = true }, control, enabled = enabled) {
            Text(tr("selected_file_search_section.priority",
                "Priority · {priorityLabel}",
                (filters.priority?.label() ?: tr("common.any", "Any"))))
        }
        DropdownMenu(priorities, { priorities = false }) {
            for (value in listOf<ClientFilePriority?>(null) + ClientFilePriority.entries) {
                DropdownMenuItem(text = { Text(value?.label() ?: tr("selected_file_search_section.any_priority", "Any priority")) }, onClick = {
                    priorities = false
                    change(filters.copy(priority = value))
                })
            }
        }
    }
    var owners by remember { mutableStateOf(false) }
    fun label(index: Int) = if (index < 0) tr("selected_file_search_section.all_selected_transfers", "All selected transfers") else targets[index].let {
        "${index + 1} · ${it.clientLabel} · ${it.transferName}"
    }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ owners = true }, control, enabled = enabled) {
            Text(tr("selected_file_search_section.transfer",
                "Transfer · {indexOfFirst}",
                label(targets.indexOfFirst { it.key == filters.owner })))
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
            { Text(tr("selected_file_search_section.same_name_and_size_in_multiple_transfers", "Same name and size in multiple transfers")) }, enabled = enabled)
        if (filters.acrossJobs) Text(tr("selected_file_search_section.compare_exact_file_names_including_case_ignoring",
            "Compare exact file names including case, ignoring folders. Only matches passing all filters count. Equal names and sizes " +
            "cannot prove identical content or shared storage."))
    }
    OutlinedButton({ change(SelectedFileSearch.Filters()) }, control, enabled = enabled && filters.active) {
        Text(tr("selected_file_search_section.clear_file_filters", "Clear file filters"))
    }
}

@Composable
private fun FileResultOrder(order: SelectedFileSearch.Order, hasQuery: Boolean, choose: (SelectedFileSearch.Order) -> Unit) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ open = true }, Modifier.heightIn(min = 48.dp)) { Text(tr("selected_file_search_section.sort_files",
            "Sort files · {orderLabel}",
            order.label)) }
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
    if (order == SelectedFileSearch.Order.REMAINING) Text(tr("selected_file_search_section.files_without_reported_progress_appear_last",
        "Files without reported progress appear last."))
}
