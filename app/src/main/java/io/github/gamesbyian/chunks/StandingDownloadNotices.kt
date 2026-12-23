package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * One saved rule for every download on this device, unlike [DurableDownloadNotices], which covers one chosen
 * download and file selection. It uses the same observation, verification and posting path. Each download is
 * claimed on disk before its notice is posted, so a restart or an uncertain post never repeats it.
 */
internal object StandingDownloadNotices {
    enum class Result(val label: String) {
        POSTED("notification submitted"), BLOCKED("notification could not be posted"),
        CONDITIONS("conditions were not met, no notification"),
        UNCERTAIN("posting uncertain, will not repeat")
    }
    data class Last(val at: Long, val count: Int, val result: Result)

    /** [jobs] holds opaque references only: true while waiting, false once claimed. */
    data class State(val since: Long, val rule: LocalCompletionWatches.Rule,
                     val jobs: Map<String, Boolean> = emptyMap(), val last: Last? = null) {
        init { require(supported(rule) && jobs.size <= LIMIT) }
        override fun toString() = "Standing download notice"
    }

    /** Off is a known answer. Unreadable is not. */
    sealed class Reading {
        object Off : Reading()
        object Unreadable : Reading()
        data class On(val state: State) : Reading()
    }

    const val LIMIT = 1_000
    private const val FORMAT = 0x43534E01
    private val reference = Regex("[0-9a-f]{64}")
    val revision = MutableStateFlow(0L)

    fun supported(rule: LocalCompletionWatches.Rule) = !rule.onError && !rule.offerHandoff &&
        rule.name == LocalCompletionWatches.Rule.SUGGESTED_NAME

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "standing-download-notice.bin"))

    /** The folder is left out: moving a finished download is not another completion. */
    private fun reference(row: LocalTransferStatus) =
        sha256("standing-v1:${row.infoHash}:${row.addedAtEpochMillis ?: 0}".toByteArray())

    @Synchronized fun read(context: Context): Reading = try {
        val storage = file(context)
        if (!storage.baseFile.exists() && !File(storage.baseFile.path + ".bak").exists()) Reading.Off
        else DataInputStream(storage.openRead().buffered()).use { input ->
            require(input.readInt() == FORMAT)
            val since = input.readLong()
            val rule = requireNotNull(PortableCompletionTemplate.decode(input.readUTF()))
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
            val stream = storage.startWrite()
            try {
                val out = DataOutputStream(stream.buffered())
                out.writeInt(FORMAT)
                out.writeLong(state.since)
                out.writeUTF(PortableCompletionTemplate.encode(state.rule))
                out.writeBoolean(state.last != null)
                state.last?.let { out.writeLong(it.at); out.writeInt(it.count); out.writeUTF(it.result.name) }
                out.writeInt(state.jobs.size)
                state.jobs.forEach { (job, waiting) -> out.writeUTF(job); out.writeBoolean(waiting) }
                out.flush()
                stream.fd.sync()
                storage.finishWrite(stream)
            } catch (failure: Exception) {
                storage.failWrite(stream)
                throw failure
            }
            read(context) == Reading.On(state)
        } catch (_: Exception) { false } finally { revision.value++ }
    }

    @Synchronized private fun replace(context: Context, expected: State, next: State) =
        read(context) == Reading.On(expected) && save(context, next)

    /**
     * Covers the downloads in [rows] that are still running and any added later. Finished ones are never
     * announced afterwards.
     */
    @Synchronized fun enable(context: Context, rule: LocalCompletionWatches.Rule,
                             rows: List<LocalTransferStatus> = emptyList()): Boolean =
        supported(rule) && LocalCompletionNotices.allowed(context) && read(context) == Reading.Off &&
            save(context, State(System.currentTimeMillis(), rule,
                rows.filter(LocalCompletionWatches::canWatch).take(LIMIT).associate { reference(it) to true }))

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

    fun observe(context: Context, rows: List<LocalTransferStatus>, current: () -> Boolean,
                completion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?, post: (Int) -> Boolean) {
        val before = (read(context) as? Reading.On)?.state ?: return
        val jobs = LinkedHashMap(before.jobs)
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
            val observed = completion(key) ?: continue
            if (LocalCompletionWatches.key(observed.status) != key || observed.selectedFiles.isEmpty() ||
                !LocalCompletionWatches.completed(observed.status) || !observed.verifiedFilesComplete) continue
            jobs.remove(job)
            jobs[job] = false
            finished++
            if (before.rule.permits(observed.status.wantedBytes) { DeviceTransferConditions.read(context) }) met++
        }
        if (!current()) return
        val (kept, since) = trimmed(jobs, before.since)
        val now = System.currentTimeMillis()
        val claimed = before.copy(since = since, jobs = kept, last = when {
            finished == 0 -> before.last
            met == 0 -> Last(now, finished, Result.CONDITIONS)
            else -> Last(now, met, Result.UNCERTAIN)
        })
        if (claimed == before || !replace(context, before, claimed) || met == 0) return
        val posted = current() && post(met)
        replace(context, claimed, claimed.copy(last = Last(now, met, if (posted) Result.POSTED else Result.BLOCKED)))
    }
}

@Composable
internal fun StandingDownloadNoticeOptions(context: Context) {
    val revision by StandingDownloadNotices.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf<StandingDownloadNotices.Reading?>(null) }
    var templates by remember { mutableStateOf(emptyList<LocalCompletionWatches.Rule>()) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<String?>(null) }
    val saved by LocalCompletionTemplates.revision.collectAsState()
    LaunchedEffect(revision, saved) {
        val loaded = withContext(Dispatchers.IO) {
            StandingDownloadNotices.read(context) to LocalCompletionTemplates.read(context).orEmpty().map { it.rule }
                .filter { StandingDownloadNotices.supported(it) && it != LocalCompletionWatches.Rule.DEFAULT }.distinct()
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
    Text("Every download on this device", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text("One notification when a download finishes and its files are verified. Covers downloads still running and any " +
        "you add later, also after a restart. Works while Chunks is downloading. Downloads with more than 10,000 files " +
        "cannot be verified, so they are not announced. A download with its own notice below gets both.", style = MaterialTheme.typography.bodySmall)
    when (val now = reading) {
        null -> Text("Reading…")
        StandingDownloadNotices.Reading.Unreadable -> {
            Text("This rule could not be read, so it is not running.")
            OutlinedButton({ change("The rule could not be cleared.") { StandingDownloadNotices.disable(context) } }, button, enabled = !busy) {
                Text("Clear this rule")
            }
        }
        StandingDownloadNotices.Reading.Off -> {
            val failure = "Could not turn this on. Allow Chunks notifications and unlock this device's transfers, then try again."
            // One about to finish must not slip past before the next check.
            fun running() = try { LocalEngineHolder.current()?.list().orEmpty() } catch (_: RuntimeException) { emptyList() }
            OutlinedButton({ change(failure) { StandingDownloadNotices.enable(context, LocalCompletionWatches.Rule.DEFAULT, running()) } },
                button, enabled = !busy) { Text("Notify for every download") }
            templates.forEach { rule ->
                OutlinedButton({ change(failure) { StandingDownloadNotices.enable(context, rule, running()) } }, button, enabled = !busy) {
                    Text("Notify for every download with these conditions\n" + rule.templateDescription(null))
                }
            }
        }
        is StandingDownloadNotices.Reading.On -> {
            Text("On for every download")
            if (now.state.rule != LocalCompletionWatches.Rule.DEFAULT) Text(now.state.rule.templateDescription(null))
            now.state.last?.let {
                Text("Last · ${DateFormat.getDateTimeInstance().format(Date(it.at))} · " +
                    "${it.count} finished, ${it.result.label}")
            }
            OutlinedButton({ change("The rule could not be turned off. Unlock this device's transfers and try again.") {
                StandingDownloadNotices.disable(context) } }, button, enabled = !busy) { Text("Stop notifying for every download") }
        }
    }
    issue?.let { Text(it) }
}
