package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File
import java.text.DateFormat
import java.util.Date
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One saved rule for every download on this device, unlike [DurableDownloadNotices], which covers one chosen
 * download and file selection. It uses the same observation, verification and posting path. Each download is
 * claimed on disk before its notice is posted, so a restart or an uncertain post never repeats it.
 *
 * With [errors] it covers engine errors instead. Then only the transfers known to be failing are kept, so a
 * lasting error is announced once and one that comes back after the transfer worked again is announced again.
 */
internal sealed class StandingDownloadRule(private val errors: Boolean, private val fileName: String, val noticeId: Int) {
    enum class Result(private val labelMessage: Message) {
        POSTED(message("standing_download_notices.notification_submitted", "notification submitted")), BLOCKED(message("standing_download_notices.notification_could_not_be_posted",
            "notification could not be posted")),
        CONDITIONS(message("standing_download_notices.conditions_were_not_met_no_notification", "conditions were not met, no notification")),
        UNCERTAIN(message("standing_download_notices.posting_uncertain_will_not_repeat", "posting uncertain, will not repeat"));
        val label: String get() = labelMessage.text
    }
    data class Last(val at: Long, val count: Int, val result: Result)

    /** [jobs] holds opaque references only: true while waiting, false once claimed. */
    data class State(val since: Long, val rule: LocalCompletionWatches.Rule,
                     val jobs: Map<String, Boolean> = emptyMap(), val last: Last? = null) {
        init { require(jobs.size <= LIMIT) }
        override fun toString() = "Standing download notice"
    }

    /** Off is a known answer. Unreadable is not. */
    sealed class Reading {
        object Off : Reading()
        object Unreadable : Reading()
        data class On(val state: State) : Reading()
    }

    companion object {
        const val LIMIT = 1_000
        private const val FORMAT = 0x43534E01
        private val reference = Regex("[0-9a-f]{64}")
    }
    val revision = MutableStateFlow(0L)

    fun supported(rule: LocalCompletionWatches.Rule) = rule.onError == errors && !rule.offerHandoff &&
        rule.name == LocalCompletionWatches.Rule.SUGGESTED_NAME

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, fileName))

    /** The folder is left out: moving a finished download is not another completion. */
    private fun reference(row: LocalTransferStatus) =
        sha256("standing-v1:${row.infoHash}:${row.addedAtEpochMillis ?: 0}".toByteArray())

    @Synchronized fun read(context: Context): Reading = try {
        val storage = file(context)
        if (!storage.baseFile.exists() && !File(storage.baseFile.path + ".bak").exists()) Reading.Off
        else DataInputStream(storage.openRead().buffered()).use { input ->
            require(input.readInt() == FORMAT)
            val since = input.readLong()
            val rule = requireNotNull(PortableCompletionTemplate.decode(input.readUTF())).also { require(supported(it)) }
            val last = if (!input.readBoolean()) null
                else Last(input.readLong(), input.readInt().also { require(it > 0) }, Result.valueOf(input.readUTF()))
            val count = input.readInt().also { require(it in 0..LIMIT) }
            val jobs = linkedMapOf<String, Boolean>()
            repeat(count) { jobs[input.readUTF().also { require(reference.matches(it)) }] = input.readBoolean() }
            require(input.read() == -1 && jobs.size == count)
            Reading.On(State(since, rule, jobs, last))
        }
    } catch (_: Exception) { Reading.Unreadable }

    private fun save(context: Context, state: State): Boolean {
        val storage = file(context)
        return try {
            storage.writeDurableRecord { out ->
                out.writeInt(FORMAT)
                out.writeLong(state.since)
                out.writeUTF(PortableCompletionTemplate.encode(state.rule))
                out.writeBoolean(state.last != null)
                state.last?.let { out.writeLong(it.at); out.writeInt(it.count); out.writeUTF(it.result.name) }
                out.writeInt(state.jobs.size)
                state.jobs.forEach { (job, waiting) -> out.writeUTF(job); out.writeBoolean(waiting) }
            }
            read(context) == Reading.On(state)
        } catch (_: Exception) { false } finally { revision.value++ }
    }

    @Synchronized private fun replace(context: Context, expected: State, next: State) =
        read(context) == Reading.On(expected) && save(context, next)

    /**
     * Covers the downloads in [rows] that are still running and any added later. Finished ones are never
     * announced afterwards. An error rule covers every transfer, but not an error it already has.
     */
    @Synchronized fun enable(context: Context, rule: LocalCompletionWatches.Rule,
                             rows: List<LocalTransferStatus> = emptyList()): Boolean =
        supported(rule) && LocalCompletionNotices.allowed(context, errors) && read(context) == Reading.Off &&
            save(context, State(System.currentTimeMillis(), rule,
                rows.filter(if (errors) LocalCompletionWatches::nativeFailure else LocalCompletionWatches::canWatch)
                    .take(LIMIT).associate { reference(it) to !errors }))

    /** Also clears a record that can no longer be read. */
    @Synchronized fun disable(context: Context): Boolean {
        if (!LocalCompletionNotices.activityVisible(context)) return false
        file(context).delete()
        revision.value++
        return read(context) == Reading.Off
    }

    private fun trimmed(jobs: LinkedHashMap<String, Boolean>, since: Long): Pair<Map<String, Boolean>, Long> {
        if (jobs.size <= LIMIT) return jobs to since
        // A forgotten claim must not look new again, so only downloads added from now on count unseen.
        val forgotten = jobs.filterValues { !it }.keys.take(jobs.size - LIMIT)
        jobs.keys.removeAll(forgotten.toSet())
        // The oldest waiting ones may have been removed from this device. One still running is added again.
        while (jobs.size > LIMIT) jobs.remove(jobs.keys.first())
        return jobs to if (forgotten.isEmpty()) since else System.currentTimeMillis()
    }

    /** [check] is the fresh native check of one transfer: its verified completion, or its current error. */
    fun observe(context: Context, rows: List<LocalTransferStatus>, current: () -> Boolean,
                check: (LocalCompletionWatches.Key) -> LocalCompletionObservation?, post: (Int) -> Boolean) {
        val before = (read(context) as? Reading.On)?.state ?: return
        val jobs = LinkedHashMap(before.jobs)
        val (seen, met) = if (errors) failures(context, before, jobs, rows, current, check)
            else completions(context, before, jobs, rows, current, check)
        if (!current()) return
        val (kept, since) = trimmed(jobs, before.since)
        val now = System.currentTimeMillis()
        val claimed = before.copy(since = since, jobs = kept, last = when {
            seen == 0 -> before.last
            met == 0 -> Last(now, seen, Result.CONDITIONS)
            else -> Last(now, met, Result.UNCERTAIN)
        })
        if (claimed == before || !replace(context, before, claimed) || met == 0) return
        val posted = current() && post(met)
        replace(context, claimed, claimed.copy(last = Last(now, met, if (posted) Result.POSTED else Result.BLOCKED)))
    }

    /** Transfers that newly report an error, and how many of them meet the conditions. */
    private fun failures(context: Context, before: State, jobs: LinkedHashMap<String, Boolean>,
                         rows: List<LocalTransferStatus>, current: () -> Boolean,
                         check: (LocalCompletionWatches.Key) -> LocalCompletionObservation?): Pair<Int, Int> {
        for (row in rows) if (LocalCompletionWatches.canWatch(row) || LocalCompletionWatches.completed(row)) jobs.remove(reference(row))
        var seen = 0
        var met = 0
        for (row in rows) {
            if (!LocalCompletionWatches.nativeFailure(row)) continue
            val job = reference(row)
            if (job in jobs) continue
            if (jobs.size >= LIMIT) {
                // Make room only by forgetting transfers that are gone. Forgetting a failing one would repeat it.
                jobs.keys.retainAll(rows.mapTo(HashSet(), ::reference))
                if (jobs.size >= LIMIT) break
            }
            val key = LocalCompletionWatches.key(row)
            if (key.generation.isBlank() || !current()) continue
            val observed = check(key) ?: continue
            if (LocalCompletionWatches.key(observed.status) != key || !LocalCompletionWatches.nativeFailure(observed.status)) continue
            jobs[job] = false
            seen++
            if (before.rule.permits(observed.status.wantedBytes) { DeviceTransferConditions.read(context) }) met++
        }
        return seen to met
    }

    /** Downloads that newly finished with verified files, and how many of them meet the conditions. */
    private fun completions(context: Context, before: State, jobs: LinkedHashMap<String, Boolean>,
                            rows: List<LocalTransferStatus>, current: () -> Boolean,
                            check: (LocalCompletionWatches.Key) -> LocalCompletionObservation?): Pair<Int, Int> {
        for (row in rows) if (LocalCompletionWatches.canWatch(row)) {
            val job = reference(row)
            // A claimed download that runs again, for example with more files chosen, waits again.
            if (jobs[job] != true) { jobs.remove(job); jobs[job] = true }
        }
        var finished = 0
        var met = 0
        for (row in rows) {
            if (!LocalCompletionWatches.completed(row)) continue
            val job = reference(row)
            // A short download can finish between two checks. Existing data that was only checked is not a download.
            val unseen = job !in jobs && row.payloadDownloadedBytes > 0 && (row.addedAtEpochMillis ?: 0) > before.since
            if (jobs[job] != true && !unseen) continue
            val key = LocalCompletionWatches.key(row)
            if (key.generation.isBlank() || !current()) continue
            val observed = check(key) ?: continue
            if (LocalCompletionWatches.key(observed.status) != key || observed.selectedFiles.isEmpty() ||
                !LocalCompletionWatches.completed(observed.status) || !observed.verifiedFilesComplete) continue
            jobs.remove(job)
            jobs[job] = false
            finished++
            if (before.rule.permits(observed.status.wantedBytes) { DeviceTransferConditions.read(context) }) met++
        }
        return finished to met
    }
}

internal object StandingDownloadNotices : StandingDownloadRule(false, "standing-download-notice.bin", 4132)
internal object StandingErrorNotices : StandingDownloadRule(true, "standing-error-notice.bin", 4133)

@Composable
internal fun StandingDownloadNoticeOptions(context: Context) {
    val heading = Modifier.semantics { heading() }
    Text(tr("common.every_download_on_this_device", "Every download on this device"), style = MaterialTheme.typography.titleSmall, modifier = heading)
    Text(tr("standing_download_notices.one_notification_when_a_download_finishes_and",
        "One notification when a download finishes and its files are verified. Covers downloads still running and any you add later, " +
        "also after a restart. Works while Chunks is downloading. Downloads with more than 10,000 files cannot be verified, so they " +
        "are not announced. A download with its own notice below gets both."), style = MaterialTheme.typography.bodySmall)
    StandingRuleControls(context, StandingDownloadNotices, LocalCompletionWatches.Rule.DEFAULT, tr("standing_download_notices.notify_for_every_download",
        "Notify for every download"),
        tr("standing_download_notices.on_for_every_download", "On for every download"), tr("standing_download_notices.stop_notifying_for_every_download", "Stop notifying for every download"), "finished")
    Text(tr("standing_download_notices.every_error_on_this_device", "Every error on this device"), style = MaterialTheme.typography.titleSmall, modifier = heading)
    Text(tr("standing_download_notices.one_notification_when_a_transfer_on_this",
        "One notification when a transfer on this device stops with an error, such as a full or missing folder. A lasting error is " +
        "announced once, and again only if it comes back after the transfer has worked. Errors a transfer already has are not " +
        "announced. The notification names no transfer."), style = MaterialTheme.typography.bodySmall)
    StandingRuleControls(context, StandingErrorNotices, LocalCompletionWatches.Rule.DEFAULT.copy(onError = true),
        tr("standing_download_notices.notify_for_every_error", "Notify for every error"), tr("standing_download_notices.on_for_every_error", "On for every error"), tr("standing_download_notices.stop_notifying_for_every_error",
            "Stop notifying for every error"), tr("standing_download_notices.with_an_error",
            "with an error"))
}

@Composable
private fun StandingRuleControls(context: Context, notices: StandingDownloadRule, plain: LocalCompletionWatches.Rule,
                                 start: String, on: String, stop: String, counted: String) {
    val revision by notices.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf<StandingDownloadRule.Reading?>(null) }
    var templates by remember { mutableStateOf(emptyList<LocalCompletionWatches.Rule>()) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<String?>(null) }
    val saved by LocalCompletionTemplates.revision.collectAsState()
    LaunchedEffect(revision, saved) {
        val loaded = withContext(Dispatchers.IO) {
            notices.read(context) to LocalCompletionTemplates.read(context).orEmpty().map { it.rule }
                .filter { notices.supported(it) && it != plain }.distinct()
        }
        reading = loaded.first
        templates = loaded.second
    }
    fun change(failure: String, action: () -> Boolean) {
        if (busy) return
        busy = true
        issue = null
        scope.launch {
            val done = withContext(Dispatchers.IO) { action() }
            issue = if (done) null else failure
            busy = false
        }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    when (val now = reading) {
        null -> Text(tr("common.reading", "Reading…"))
        StandingDownloadRule.Reading.Unreadable -> {
            Text(tr("standing_download_notices.this_rule_could_not_be_read_so", "This rule could not be read, so it is not running."))
            OutlinedButton({ change(tr("standing_download_notices.the_rule_could_not_be_cleared", "The rule could not be cleared.")) { notices.disable(context) } }, button, enabled = !busy) {
                Text(tr("standing_download_notices.clear_this_rule", "Clear this rule"))
            }
        }
        StandingDownloadRule.Reading.Off -> {
            val failure = tr("standing_download_notices.could_not_turn_this_on_allow_chunks",
                "Could not turn this on. Allow Chunks notifications and unlock this device's transfers, then try again.")
            // One about to finish must not slip past before the next check.
            fun running() = try { LocalEngineHolder.current()?.baseInventory().orEmpty() } catch (_: RuntimeException) { emptyList() }
            OutlinedButton({ change(failure) { notices.enable(context, plain, running()) } },
                button, enabled = !busy) { Text(start) }
            templates.forEach { rule ->
                OutlinedButton({ change(failure) { notices.enable(context, rule, running()) } }, button, enabled = !busy) {
                    Text(tr("standing_download_notices.with_these_conditions",
                        "{start} with these conditions\n{templateDescription}",
                        start, rule.templateDescription(null)))
                }
            }
        }
        is StandingDownloadRule.Reading.On -> {
            Text(on)
            if (now.state.rule != plain) Text(now.state.rule.templateDescription(null))
            now.state.last?.let {
                Text(tr("standing_download_notices.last",
                    "Last · {getDateTimeInstanceFormat} · {count} {counted}, {resultLabel}",
                    DateFormat.getDateTimeInstance().format(Date(it.at)), it.count, counted, it.result.label))
            }
            OutlinedButton({ change(tr("standing_download_notices.the_rule_could_not_be_turned_off",
                "The rule could not be turned off. Unlock this device's transfers and try again.")) {
                notices.disable(context) } }, button, enabled = !busy) { Text(stop) }
        }
    }
    issue?.let { Text(it) }
}
