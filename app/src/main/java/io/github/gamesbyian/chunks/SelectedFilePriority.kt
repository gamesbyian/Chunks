package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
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

    enum class State(val label: String) {
        CHANGED("Changed and confirmed"), ALREADY("Already set"), PENDING("Requested, not yet confirmed"),
        UNKNOWN("Result unknown"), REFUSED("Not changed"), NOT_SENT("Not sent")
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
                stopping() -> chosen.map { FileResult(it, State.NOT_SENT, "Stopped before this transfer") }
                writer == null -> chosen.map {
                    FileResult(it, State.NOT_SENT, "Change this transfer's files from its details")
                }
                !awaitReady(writer) -> chosen.map {
                    FileResult(it, State.NOT_SENT, "The connection or list changed since the review")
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
            ClientFilePriority.LOW -> return all("This client has no ${priority.label()} priority")
        }
        if (chosen.size > MAX_REPORTED_FILES)
            return all("Change at most $MAX_REPORTED_FILES files of a v2 or hybrid transfer at once")
        val results = ArrayList<FileResult>()
        for (file in chosen) {
            if (results.any { it.state != State.CHANGED && it.state != State.ALREADY }) {
                results += FileResult(file, State.NOT_SENT, "An earlier file of this transfer was not confirmed")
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
            ?: return FileResult(file, State.NOT_SENT, "An earlier request for this transfer needs checking first")
        try {
            val outcome = try {
                withContext(Dispatchers.IO + RemoteWriteOwnerFence(writer.authorized) + ClientOperationWriteBoundary {
                    if (!writer.authorized() || !receipts.possibleWrite(ticket))
                        throw ClientRefusedException("The selected connection changed; nothing was written")
                }) {
                    val client = writer.operations().client as? QBittorrentClient
                        ?: return@withContext refused(key, "The selected connection changed")
                    val review = client.reviewReportedPriorities(reported) ?: return@withContext refused(key,
                        "This transfer's files could not be verified. qBittorrent changes v2 and hybrid files only while the transfer is stopped")
                    val row = review.files.getOrNull(file.index)
                    if (row == null || row.index != file.index || row.path != file.path || row.sizeBytes != file.sizeBytes ||
                        row.priority != file.priority) return@withContext refused(key, "The files changed since the search")
                    review.set(file.index, target)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (receipts.receipt(ticket.key)?.phase == ProtocolOperationReceiptOwner.Phase.PREFLIGHT)
                    refused(key, "The current files could not be read")
                else ClientOperationOutcome.Uncertain(key.infoHash, "The reply was lost")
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
            ?: return all(State.NOT_SENT, "An earlier request for this transfer needs checking first")
        try {
            var already = emptySet<Int>()
            val outcome = try {
                withContext(Dispatchers.IO + RemoteWriteOwnerFence(writer.authorized) + ClientOperationWriteBoundary {
                    if (!writer.authorized() || !receipts.possibleWrite(ticket))
                        throw ClientRefusedException("The selected connection changed; nothing was written")
                }) {
                    val operations = writer.operations()
                    val session = operations.session()
                    if (ClientCapability.FILE_PRIORITIES !in session.capabilities)
                        return@withContext refused(key, "This client does not offer file priorities here")
                    if (priority !in session.filePriorities)
                        return@withContext refused(key, "This client has no ${priority.label()} priority")
                    val now = operations.client.files(key.displayedClientId)
                    val byIndex = now.associateBy { it.index }
                    if (byIndex.size != now.size || chosen.any { file ->
                            val row = byIndex[file.index]
                            row == null || row.path != file.path || row.sizeBytes != file.sizeBytes ||
                                row.priority != file.priority || row.localRegistration != file.localRegistration
                        }) return@withContext refused(key, "The files changed since the search")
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
                    refused(key, "The current files could not be read")
                else ClientOperationOutcome.Uncertain(key.infoHash, "The reply was lost")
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
    ClientFilePriority.SKIP -> "Skip"
    ClientFilePriority.LOW -> "Low"
    ClientFilePriority.NORMAL -> "Normal"
    ClientFilePriority.HIGH -> "High"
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
        Text("Change file priority", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text("${files.size} of ${picks.matches.size} matching files chosen")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                picks.chosen = picks.matches.map { it.key to it.index }.toSet()
                picks.reviewing = false
            }, enabled = !running && picks.matches.size <= SelectedFilePriority.MAX_FILES,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Choose all matches") }
            OutlinedButton({
                picks.chosen = emptySet()
                picks.reviewing = false
            }, enabled = !running && files.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Choose none")
            }
        }
        if (files.isEmpty()) return@Column
        if (files.size > SelectedFilePriority.MAX_FILES) {
            Text("Choose at most ${SelectedFilePriority.MAX_FILES} files.")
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
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Review priority change") }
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
    Text("Set to ${level.label()}")
    groups.forEach { group ->
        val first = group.first()
        val same = group.count { it.priority == level }
        Text("${first.clientLabel} · ${first.transferName}: ${group.size} " + (if (group.size == 1) "file" else "files") +
            (if (same > 0) ", $same already ${level.label()}" else "") +
            if (first.key in writable) "" else ". Not included: change these from the transfer's details")
        group.take(PREVIEW_FILES).forEach {
            Text("${it.path} · now ${it.priority.label()}", style = MaterialTheme.typography.bodySmall)
        }
        if (group.size > PREVIEW_FILES)
            Text("${group.size - PREVIEW_FILES} more files", style = MaterialTheme.typography.bodySmall)
    }
    Text((if (level == ClientFilePriority.SKIP) "Skipped files stop downloading. Data already downloaded is kept, and pieces " +
        "shared with wanted files may still download. " else "Files that were skipped will download when their transfer runs. ") +
        "Each transfer is checked again and changed separately.")
    Button(confirm, enabled = !running && groups.any { it.first().key in writable },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("selected-file-priority-apply")) {
        Text("Set ${files.count { it.key in writable }} files to ${level.label()}")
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
        Text("File priority · ${run.priority.label()}", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        val summary = SelectedFilePriority.State.entries.mapNotNull { state ->
            results.count { it.state == state }.takeIf { it > 0 }?.let { "${state.label}: $it" }
        }
        Text((if (run.running) "Changing files. " else "") + summary.joinToString(" · "),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (!run.running && results.size < run.files.size)
            Text("Stopped. ${run.files.size - results.size} files have no result; search again to see their priority.",
                color = MaterialTheme.colorScheme.error)
        results.sortedByDescending { it.state.ordinal }.take(RECEIPT_FILES).forEach { row ->
            Text("${row.match.path}\n${row.match.clientLabel} · ${row.match.transferName}\n${row.state.label}" +
                (row.reason?.let { ": $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
        }
        if (results.size > RECEIPT_FILES) Text("${results.size - RECEIPT_FILES} more results")
        if (run.running) OutlinedButton(run::stop, Modifier.heightIn(min = 48.dp),
            enabled = !run.stopping) { Text(if (run.stopping) "Stopping…" else "Stop after this transfer") }
        else OutlinedButton(run::clear, Modifier.heightIn(min = 48.dp)) { Text("Close results") }
    }
}
