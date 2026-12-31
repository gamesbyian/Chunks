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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.receiptHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One reviewed priority for files found across selected transfers (O202). Each transfer is a
 * separate change through the shared [ClientOperations] file workflow, with the same receipts as
 * Details: a fresh exact read, one write and an exact readback. Nothing is retried, and one
 * transfer's refusal never changes another's result.
 */
internal object SelectedFilePriority {
    const val MAX_FILES = 1_000
    /** Each of these files needs several full reads of the registration. */
    const val MAX_REPORTED_FILES = 16
    private const val READY_TIMEOUT_MILLIS = 15_000L
    private const val READY_POLL_MILLIS = 100L

    /** Write authority for one exact transfer, separate from the read-only search. */
    class Writer(
        val generation: String,
        /** The exact client, account, privacy state and review are still current. */
        val authorized: () -> Boolean,
        /** This device needs a fresh list between changes. */
        val ready: () -> Boolean = { true },
        /** The exact v2 or hybrid qBittorrent registration, changed one file at a time while stopped. */
        val reported: QBittorrentReportedIdentity? = null,
        val operations: () -> ClientOperations
    )

    enum class State(private val labelMessage: Message) {
        CHANGED(message("selected_file_priority.changed_and_confirmed", "Changed and confirmed")), ALREADY(message("common.already_set_3", "Already set")), PENDING(message("selected_file_priority.requested_not_yet_confirmed",
            "Requested, not yet confirmed")),
        UNKNOWN(message("selected_file_priority.result_unknown", "Result unknown")), REFUSED(message("selected_file_priority.not_changed", "Not changed")), NOT_SENT(message("selected_file_priority.not_sent", "Not sent"));
        val label: String get() = labelMessage.text
    }

    data class FileResult(val match: SelectedFileSearch.Match, val state: State, val reason: String? = null)

    fun valid(files: List<SelectedFileSearch.Match>) = files.size in 1..MAX_FILES &&
        files.map { it.key to it.index }.toSet().size == files.size

    suspend fun apply(
        files: List<SelectedFileSearch.Match>, priority: ClientFilePriority,
        writers: Map<UnifiedTransferKey, Writer>, receipts: ProtocolOperationReceiptOwner,
        stopping: () -> Boolean = { false }, progress: (List<FileResult>) -> Unit
    ) {
        require(valid(files))
        for ((key, chosen) in files.groupBy { it.key }) {
            currentCoroutineContext().ensureActive()
            val writer = writers[key]
            progress(when {
                stopping() -> chosen.map { FileResult(it, State.NOT_SENT, tr("selected_file_priority.stopped_before_this_transfer",
                    "Stopped before this transfer")) }
                writer == null -> chosen.map {
                    FileResult(it, State.NOT_SENT, tr("selected_file_priority.change_this_transfers_files_from_its_details",
                        "Change this transfer's files from its details"))
                }
                !awaitReady(writer) -> chosen.map {
                    FileResult(it, State.NOT_SENT, tr("selected_file_priority.the_connection_or_list_changed_since_the",
                        "The connection or list changed since the review"))
                }
                writer.reported != null -> changeReported(key, chosen, priority, writer, writer.reported, receipts)
                else -> change(key, chosen, priority, writer, receipts)
            })
        }
    }

    private suspend fun awaitReady(writer: Writer): Boolean {
        var waited = 0L
        while (writer.authorized()) {
            if (writer.ready()) return true
            if (waited >= READY_TIMEOUT_MILLIS) return false
            delay(READY_POLL_MILLIS)
            waited += READY_POLL_MILLIS
        }
        return false
    }

    /**
     * qBittorrent proves a v2 or hybrid registration around every write, so each file is its own reviewed change. The
     * first file that is not confirmed ends this transfer: the rest are never sent on an unknown state.
     */
    private suspend fun changeReported(
        key: UnifiedTransferKey, chosen: List<SelectedFileSearch.Match>, priority: ClientFilePriority,
        writer: Writer, reported: QBittorrentReportedIdentity, receipts: ProtocolOperationReceiptOwner
    ): List<FileResult> {
        fun all(reason: String) = chosen.map { FileResult(it, State.REFUSED, reason) }
        val target = when (priority) {
            ClientFilePriority.SKIP -> QBittorrentClient.WantedPriority.SKIP
            ClientFilePriority.NORMAL -> QBittorrentClient.WantedPriority.NORMAL
            ClientFilePriority.HIGH -> QBittorrentClient.WantedPriority.HIGH
            ClientFilePriority.LOW -> return all(tr("selected_file_priority.this_client_has_no_priority",
                "This client has no {priorityLabel} priority",
                priority.label()))
        }
        if (chosen.size > MAX_REPORTED_FILES)
            return all(tr("selected_file_priority.change_at_most_files_of_a_v2",
                "Change at most {maxREPORTEDFILES} files of a v2 or hybrid transfer at once",
                MAX_REPORTED_FILES))
        val results = ArrayList<FileResult>()
        for (file in chosen) {
            if (results.any { it.state != State.CHANGED && it.state != State.ALREADY }) {
                results += FileResult(file, State.NOT_SENT, tr("selected_file_priority.an_earlier_file_of_this_transfer_was",
                    "An earlier file of this transfer was not confirmed"))
                continue
            }
            results += if (file.priority == priority) FileResult(file, State.ALREADY)
                else changeReportedFile(key, file, target, writer, reported, receipts)
        }
        return results
    }

    private suspend fun changeReportedFile(
        key: UnifiedTransferKey, file: SelectedFileSearch.Match, target: QBittorrentClient.WantedPriority,
        writer: Writer, reported: QBittorrentReportedIdentity, receipts: ProtocolOperationReceiptOwner
    ): FileResult {
        val ticket = receipts.begin(ProtocolOperationReceiptOwner.Key(key.environment.value, reported.receiptHash),
            writer.generation, ProtocolOperationKind.QBITTORRENT_PRIORITY)
            ?: return FileResult(file, State.NOT_SENT, tr("selected_file_priority.an_earlier_request_for_this_transfer_needs",
                "An earlier request for this transfer needs checking first"))
        try {
            val outcome = try {
                withContext(Dispatchers.IO + receipts.writeContext(ticket, writer.authorized)) {
                    val client = writer.operations().client as? QBittorrentClient
                        ?: return@withContext refused(key, tr("common.the_selected_connection_changed", "The selected connection changed"))
                    val review = client.reviewReportedPriorities(reported) ?: return@withContext refused(key,
                        tr("selected_file_priority.this_transfers_files_could_not_be_verified",
                            "This transfer's files could not be verified. qBittorrent changes v2 and hybrid files only while the " +
                            "transfer is stopped"))
                    val row = review.files.getOrNull(file.index)
                    if (row == null || row.index != file.index || row.path != file.path || row.sizeBytes != file.sizeBytes ||
                        row.priority != file.priority) return@withContext refused(key, tr("selected_file_priority.the_files_changed_since_the_search",
                            "The files changed since the search"))
                    review.set(file.index, target)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (receipts.receipt(ticket.key)?.phase == ProtocolOperationReceiptOwner.Phase.PREFLIGHT)
                    refused(key, tr("selected_file_priority.the_current_files_could_not_be_read", "The current files could not be read"))
                else ClientOperationOutcome.Uncertain(key.infoHash, tr("common.the_reply_was_lost", "The reply was lost"))
            }
            receipts.complete(ticket, outcome.boundTo(key, ticket))
            return when (outcome) {
                is ClientOperationOutcome.Verified -> FileResult(file, State.CHANGED)
                is ClientOperationOutcome.Pending -> FileResult(file, State.PENDING, outcome.reason)
                is ClientOperationOutcome.Uncertain -> FileResult(file, State.UNKNOWN, outcome.reason)
                is ClientOperationOutcome.Refused -> FileResult(file, State.REFUSED, outcome.reason)
            }
        } finally {
            receipts.cancel(ticket)
        }
    }

    private suspend fun change(
        key: UnifiedTransferKey, chosen: List<SelectedFileSearch.Match>, priority: ClientFilePriority,
        writer: Writer, receipts: ProtocolOperationReceiptOwner
    ): List<FileResult> {
        fun all(state: State, reason: String?) = chosen.map { FileResult(it, state, reason) }
        val ticket = receipts.begin(ProtocolOperationReceiptOwner.Key(key.environment.value, key.storedIdentity()),
            writer.generation, ProtocolOperationKind.FILE_PRIORITIES)
            ?: return all(State.NOT_SENT, tr("selected_file_priority.an_earlier_request_for_this_transfer_needs",
                "An earlier request for this transfer needs checking first"))
        try {
            var already = emptySet<Int>()
            val outcome = try {
                withContext(Dispatchers.IO + receipts.writeContext(ticket, writer.authorized)) {
                    val operations = writer.operations()
                    val session = operations.session()
                    if (ClientCapability.FILE_PRIORITIES !in session.capabilities)
                        return@withContext refused(key, tr("selected_file_priority.this_client_does_not_offer_file_priorities",
                            "This client does not offer file priorities here"))
                    if (priority !in session.filePriorities)
                        return@withContext refused(key, tr("selected_file_priority.this_client_has_no_priority",
                            "This client has no {priorityLabel} priority",
                            priority.label()))
                    val now = operations.client.files(key.displayedClientId)
                    val byIndex = now.associateBy { it.index }
                    if (byIndex.size != now.size || chosen.any { file ->
                            val row = byIndex[file.index]
                            row == null || row.path != file.path || row.sizeBytes != file.sizeBytes ||
                                row.priority != file.priority || row.localRegistration != file.localRegistration
                        }) return@withContext refused(key, tr("selected_file_priority.the_files_changed_since_the_search",
                            "The files changed since the search"))
                    already = chosen.filter { it.priority == priority }.map { it.index }.toSet()
                    val changes = chosen.filter { it.index !in already }.associate { it.index to priority }
                    if (changes.isEmpty()) ClientOperationOutcome.Verified(key.infoHash, null)
                    else operations.setReviewedFilePriorities(key.displayedClientId, now, changes)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Only a request that crossed the write boundary can have changed anything.
                if (receipts.receipt(ticket.key)?.phase == ProtocolOperationReceiptOwner.Phase.PREFLIGHT)
                    refused(key, tr("selected_file_priority.the_current_files_could_not_be_read", "The current files could not be read"))
                else ClientOperationOutcome.Uncertain(key.infoHash, tr("common.the_reply_was_lost", "The reply was lost"))
            }
            receipts.complete(ticket, outcome.boundTo(key, ticket))
            return chosen.map { file ->
                when (outcome) {
                    is ClientOperationOutcome.Verified ->
                        FileResult(file, if (file.index in already) State.ALREADY else State.CHANGED)
                    is ClientOperationOutcome.Pending -> if (file.index in already) FileResult(file, State.ALREADY)
                        else FileResult(file, State.PENDING, outcome.reason)
                    is ClientOperationOutcome.Uncertain -> if (file.index in already) FileResult(file, State.ALREADY)
                        else FileResult(file, State.UNKNOWN, outcome.reason)
                    is ClientOperationOutcome.Refused -> FileResult(file, State.REFUSED, outcome.reason)
                }
            }
        } finally {
            receipts.cancel(ticket)
        }
    }

    /** The client answers with its own hash for this job; the receipt names the job's full identity. */
    private fun ClientOperationOutcome.boundTo(key: UnifiedTransferKey, ticket: ProtocolOperationReceiptOwner.Ticket): ClientOperationOutcome {
        val exact = ticket.key.hash
        if (hash.lowercase() !in setOf(key.infoHash, key.displayedClientId)) return this
        return when (this) {
            is ClientOperationOutcome.Verified -> copy(hash = exact)
            is ClientOperationOutcome.Pending -> copy(hash = exact)
            is ClientOperationOutcome.Uncertain -> copy(hash = exact)
            is ClientOperationOutcome.Refused -> copy(hash = exact)
        }
    }

    private fun refused(key: UnifiedTransferKey, reason: String): ClientOperationOutcome =
        ClientOperationOutcome.Refused(key.infoHash, reason)
}

internal fun ClientFilePriority.label() = when (this) {
    ClientFilePriority.SKIP -> tr("common.skip", "Skip")
    ClientFilePriority.LOW -> tr("common.low", "Low")
    ClientFilePriority.NORMAL -> tr("common.normal", "Normal")
    ClientFilePriority.HIGH -> tr("common.high", "High")
}

/** Outlives the search results, which close as soon as a list refreshes. Dropped with the exact client view. */
internal class SelectedFilePriorityRun {
    var files by mutableStateOf<List<SelectedFileSearch.Match>>(emptyList())
        private set
    var priority by mutableStateOf(ClientFilePriority.NORMAL)
        private set
    var results by mutableStateOf<List<SelectedFilePriority.FileResult>>(emptyList())
        private set
    var running by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set

    fun start(
        scope: CoroutineScope, chosen: List<SelectedFileSearch.Match>, wanted: ClientFilePriority,
        writers: Map<UnifiedTransferKey, SelectedFilePriority.Writer>,
        receipts: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner
    ) {
        if (running || !SelectedFilePriority.valid(chosen)) return
        files = chosen
        priority = wanted
        results = emptyList()
        running = true
        stopping = false
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                SelectedFilePriority.apply(chosen, wanted, writers, receipts, { stopping }) { results = results + it }
            } finally {
                running = false
            }
        }
    }

    /** The change in progress settles; later transfers are not sent. */
    fun stop() { stopping = true }

    fun clear() {
        if (running) return
        files = emptyList()
        results = emptyList()
    }
}

/** Files chosen from one search result. A new search starts with nothing chosen. */
internal class SelectedFilePicks(val matches: List<SelectedFileSearch.Match>) {
    var chosen by mutableStateOf<Set<Pair<UnifiedTransferKey, Int>>>(emptySet())
    var priority by mutableStateOf<ClientFilePriority?>(null)
    var reviewing by mutableStateOf(false)
    val files get() = matches.filter { (it.key to it.index) in chosen }

    fun toggle(match: SelectedFileSearch.Match) {
        val id = match.key to match.index
        chosen = if (id in chosen) chosen - id else chosen + id
        reviewing = false
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SelectedFilePriorityReview(
    picks: SelectedFilePicks, writable: Set<UnifiedTransferKey>, running: Boolean,
    current: () -> Boolean, onApply: (List<SelectedFileSearch.Match>, ClientFilePriority) -> Unit
) {
    val files = picks.files
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("selected_file_priority.change_file_priority", "Change file priority"), style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text(tr("selected_file_priority.of_matching_files_chosen",
            "{filesCount} of {matchesCount} matching files chosen",
            files.size, picks.matches.size))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                picks.chosen = picks.matches.map { it.key to it.index }.toSet()
                picks.reviewing = false
            }, enabled = !running && picks.matches.size <= SelectedFilePriority.MAX_FILES,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("selected_file_priority.choose_all_matches", "Choose all matches")) }
            OutlinedButton({
                picks.chosen = emptySet()
                picks.reviewing = false
            }, enabled = !running && files.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("selected_file_priority.choose_none", "Choose none"))
            }
        }
        if (files.isEmpty()) return@Column
        if (files.size > SelectedFilePriority.MAX_FILES) {
            Text(tr("selected_file_priority.choose_at_most_files", "Choose at most {maxFILES} files.", SelectedFilePriority.MAX_FILES))
            return@Column
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ClientFilePriority.entries.forEach { level ->
                FilterChip(picks.priority == level, {
                    picks.priority = level
                    picks.reviewing = false
                }, { Text(level.label()) }, enabled = !running)
            }
        }
        val level = picks.priority ?: return@Column
        if (!picks.reviewing) OutlinedButton({ picks.reviewing = true }, enabled = !running,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.review_priority_change", "Review priority change")) }
        else SelectedFilePriorityConfirm(files, level, writable, running) {
            if (current()) onApply(files, level)
        }
    }
}

@Composable
private fun SelectedFilePriorityConfirm(
    files: List<SelectedFileSearch.Match>, level: ClientFilePriority, writable: Set<UnifiedTransferKey>,
    running: Boolean, confirm: () -> Unit
) {
    val groups = remember(files) { files.groupBy { it.key }.values.toList() }
    Text(tr("selected_file_priority.set_to", "Set to {levelLabel}", level.label()))
    groups.forEach { group ->
        val first = group.first()
        val same = group.count { it.priority == level }
        Text(tr("selected_file_priority.file",
            "{clientLabel} · {transferName}: {groupCount} {groupCount, plural, one {file} other {files}}{detail}{key, select, yes {} " +
            "other {. Not included: change these from the transfer's details}}",
            first.clientLabel, first.transferName, group.size, (if (same > 0) tr("selected_file_priority.already", ", {same} already {levelLabel}", same, level.label()) else ""), first.key in writable))
        group.take(PREVIEW_FILES).forEach {
            Text(tr("selected_file_priority.now", "{path} · now {priorityLabel}", it.path, it.priority.label()), style = MaterialTheme.typography.bodySmall)
        }
        if (group.size > PREVIEW_FILES)
            Text(tr("selected_file_priority.more_files", "{groupCount} more files", group.size - PREVIEW_FILES), style = MaterialTheme.typography.bodySmall)
    }
    Text((if (level == ClientFilePriority.SKIP) tr("selected_file_priority.skipped_files_stop_downloading_data_already_downloaded",
        "Skipped files stop downloading. Data already downloaded is kept, and pieces shared with wanted files may still download. ") else tr("selected_file_priority.files_that_were_skipped_will_download_when",
            "Files that were skipped will download when their transfer runs. ")) +
        tr("selected_file_priority.each_transfer_is_checked_again_and_changed", "Each transfer is checked again and changed separately."))
    Button(confirm, enabled = !running && groups.any { it.first().key in writable },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("selected-file-priority-apply")) {
        Text(tr("selected_file_priority.set_files_to",
            "Set {filesCount} files to {levelLabel}",
            files.count { it.key in writable }, level.label()))
    }
}

private const val PREVIEW_FILES = 5
private const val RECEIPT_FILES = 100

/** Per-file outcomes. A stopped or interrupted run says which files were never sent or are unconfirmed. */
@Composable
internal fun SelectedFilePriorityReceipt(run: SelectedFilePriorityRun) {
    if (run.files.isEmpty()) return
    val results = run.results
    Column(Modifier.fillMaxWidth().testTag("selected-file-priority-receipt"),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("selected_file_priority.file_priority", "File priority · {priorityLabel}", run.priority.label()), style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        val summary = SelectedFilePriority.State.entries.mapNotNull { state ->
            results.count { it.state == state }.takeIf { it > 0 }?.let { "${state.label}: $it" }
        }
        Text((if (run.running) tr("selected_file_priority.changing_files", "Changing files. ") else "") + summary.joinToString(" · "),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (!run.running && results.size < run.files.size)
            Text(tr("selected_file_priority.stopped_files_have_no_result_search_again",
                "Stopped. {filesCount} files have no result; search again to see their priority.",
                run.files.size - results.size),
                color = MaterialTheme.colorScheme.error)
        results.sortedByDescending { it.state.ordinal }.take(RECEIPT_FILES).forEach { row ->
            Text("${row.match.path}\n${row.match.clientLabel} · ${row.match.transferName}\n${row.state.label}" +
                (row.reason?.let { ": $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
        }
        if (results.size > RECEIPT_FILES) Text(tr("selected_file_priority.more_results",
            "{resultsCount} more results",
            results.size - RECEIPT_FILES))
        if (run.running) OutlinedButton(run::stop, Modifier.heightIn(min = 48.dp),
            enabled = !run.stopping) { Text(if (run.stopping) tr("common.stopping", "Stopping…") else tr("selected_file_priority.stop_after_this_transfer",
                "Stop after this transfer")) }
        else OutlinedButton(run::clear, Modifier.heightIn(min = 48.dp)) { Text(tr("selected_file_priority.close_results", "Close results")) }
    }
}
