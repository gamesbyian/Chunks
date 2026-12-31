package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A difference between two complete lists of one client. Fixed words only. */
internal enum class TransferSeenEvent(val label: String) {
    FINISHED("Finished downloading"), FAILED("The client reported an error"), RECOVERED("The error is gone"),
    STARTED("Started"), STOPPED("Stopped"), ADDED("Added to the client"), REMOVED("No longer on the client"),
    MANY("Many transfers appeared or disappeared at once")
}

/** What this device's own command history says about the time between the two lists. Only [NOT_CHUNKS] is a conclusion. */
internal enum class TransferSeenCause(val label: String) {
    THIS_TRANSFER("Chunks sent a command for it in that time"),
    THIS_CLIENT("Chunks sent this client other commands in that time"),
    NOT_CHUNKS("inferred: not Chunks on this device, which sent this client nothing in that time"),
    UNKNOWN("cause not known")
}

/** [transfer] and [environment] are the private digests of [TransferAction]. The change happened after [since] and by [at]. */
internal data class TransferSeen(val since: Long, val at: Long, val transfer: String, val environment: String,
                                 val event: TransferSeenEvent, val cause: TransferSeenCause)

/**
 * F02.11, O034/O077: what changed in saved clients' own lists, whoever changed it. The last list of each client is kept
 * too, so a change made while Chunks was closed is seen at the next read. Off until chosen; it holds digests and fixed
 * words, never a name, path or address, and nothing here can authorize or send a command.
 */
internal class TransferSeenStore(context: Context, private val commands: () -> List<TransferAction>?) {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "transfer-seen-v1.json"))

    /** One transfer as last listed: started and complete are null while a client does not say. */
    private data class Listed(val started: Boolean?, val complete: Boolean?, val error: Boolean) {
        fun encode() = "${code(started)}${code(complete)}${code(error)}"
        private fun code(value: Boolean?) = when (value) { null -> '-'; true -> '1'; false -> '0' }
        companion object {
            fun decode(text: String): Listed {
                require(text.length == 3)
                fun value(at: Int) = when (text[at]) { '1' -> true; '0' -> false; '-' -> null; else -> throw IllegalArgumentException() }
                return Listed(value(0), value(1), requireNotNull(value(2)))
            }
        }
    }
    private data class Base(val at: Long, val rows: Map<String, Listed>, val checkpointAt: Long = at)
    private class Saved(val rows: List<TransferSeen>, val bases: Map<String, Base>)
    private var loaded: Saved? = null

    val enabled: Boolean get() = synchronized(LOCK) { file.baseFile.exists() || File(file.baseFile.path + ".bak").exists() }

    /** Oldest first. */
    fun read(now: Long = System.currentTimeMillis()): List<TransferSeen> = synchronized(LOCK) { if (enabled) load().rows.recent(now) else emptyList() }

    fun of(key: UnifiedTransferKey): List<TransferSeen> {
        val hasher = MessageDigest.getInstance("SHA-256")
        val digests = key.actionIdentities().mapNotNull { digest(key.environment.value, it, hasher) }
        return read().filter { it.transfer in digests }
    }

    /** Turning it off erases the record and the saved lists. */
    fun setEnabled(on: Boolean): Boolean = synchronized(LOCK) {
        loaded = null
        val done = if (on) enabled || write(Saved(emptyList(), emptyMap())) else { file.delete(); !enabled }
        revision.value++
        done
    }

    fun clear(): Boolean = synchronized(LOCK) {
        (enabled && write(Saved(emptyList(), load().bases))).also { revision.value++ }
    }

    /** One accepted, complete list of one saved client. A repeated or older one is ignored. */
    fun observe(environment: String, at: Long, transfers: List<UnifiedTransferObservation>) = synchronized(LOCK) {
        if (!enabled || transfers.size > MAX_LISTED) return@synchronized
        val saved = load()
        val client = TransferActionStore.environmentKey(environment)
        val before = saved.bases[client]
        if (before != null && at <= before.at) return@synchronized
        // A client that has just started can show an empty list before it has loaded its transfers.
        if (transfers.isEmpty() && (before?.rows?.size ?: 0) > 1) return@synchronized
        val listed = LinkedHashMap<String, Listed>(transfers.size)
        val hybridKeys = mutableMapOf<String, UnifiedTransferKey>()
        val hasher = MessageDigest.getInstance("SHA-256")
        for (row in transfers) {
            val key = row.privateRecordKey ?: return@synchronized
            // A magnet can learn its second digest later; the first one stays the same.
            val digest = digest(environment, key.identity.v1 ?: key.storedIdentity(), hasher) ?: continue
            val last = before?.rows?.get(digest)
            val current = Listed(row.started ?: last?.started, if (row.metadataPending == true) false
                else row.progressPpm?.let { it == 1_000_000 } ?: last?.complete, row.hasError)
            listed[digest] = current
            // Full-topic alternatives are only needed to attribute an event.
            if (before != null && current != last && key.identity.v1 != null && key.identity.v2 != null) hybridKeys[digest] = key
            else hybridKeys.remove(digest)
        }
        // Every accepted read advances the live baseline. The durable checkpoint has its own cadence.
        val unchanged = before?.rows == listed
        if (before != null && unchanged && at - before.checkpointAt < SAVE_EVERY_MS) {
            loaded = Saved(saved.rows, saved.bases + (client to before.copy(at = at)))
            return@synchronized
        }
        val events = if (before == null || unchanged) emptyList() else changes(client, before.rows, listed)
        val sent = if (events.isEmpty()) null else {
            val entered = requireNotNull(before).at - LEAD_MS
            commands()?.asSequence()?.filter { it.environment == client && it.at in entered..at }
                ?.map { it.transfer }?.toSet()
        }
        val rows = events.map { (digest, event) ->
            TransferSeen(requireNotNull(before).at, at, digest, client, event, when {
                event == TransferSeenEvent.FINISHED || event == TransferSeenEvent.FAILED || event == TransferSeenEvent.RECOVERED || sent == null -> TransferSeenCause.UNKNOWN
                // A command may have named a hybrid by its v1 digest.
                sent.isEmpty() -> TransferSeenCause.NOT_CHUNKS
                digest in sent || spellings(environment, hybridKeys[digest], hasher).any { it in sent } -> TransferSeenCause.THIS_TRANSFER
                else -> TransferSeenCause.THIS_CLIENT
            })
        }
        val committed = write(Saved((saved.rows + rows).recent(at),
            saved.bases.filterValues { at - it.at < RETENTION_MS } + (client to Base(at, listed))))
        if (committed && rows.isNotEmpty()) revision.value++
    }

    private fun changes(client: String, before: Map<String, Listed>, after: Map<String, Listed>) = buildList {
        for (digest in after.keys) {
            if (digest !in before) add(digest to TransferSeenEvent.ADDED)
            if (size > MANY) break
        }
        if (size <= MANY) for (digest in before.keys) {
            if (digest !in after) add(digest to TransferSeenEvent.REMOVED)
            if (size > MANY) break
        }
        if (size > MANY) {
            clear()
            add(client to TransferSeenEvent.MANY)
        }
        after.forEach { (digest, state) ->
            before[digest]?.takeIf { it != state }?.let { previous ->
                differences(previous, state).forEach { add(digest to it) }
            }
        }
    }

    private fun differences(before: Listed, now: Listed): List<TransferSeenEvent> = buildList {
        val finished = before.complete == false && now.complete == true
        if (finished) add(TransferSeenEvent.FINISHED)
        if (before.error != now.error) add(if (now.error) TransferSeenEvent.FAILED else TransferSeenEvent.RECOVERED)
        // Finishing or failing also changes whether it runs; that is not a separate event.
        if (!finished && !(now.error && !before.error) && before.started != null && now.started != null && before.started != now.started)
            add(if (now.started) TransferSeenEvent.STARTED else TransferSeenEvent.STOPPED)
    }

    private fun digest(environment: String, identity: String, hasher: MessageDigest) =
        runCatching { privateTransferRecordKey(environment, identity, hasher) }.getOrNull()

    private fun spellings(environment: String, key: UnifiedTransferKey?, hasher: MessageDigest) =
        key?.actionIdentities()?.mapNotNull { digest(environment, it, hasher) }.orEmpty()

    private fun List<TransferSeen>.recent(now: Long) = filter { it.at > now - RETENTION_MS }.takeLast(MAX_ROWS)

    private fun load(): Saved = loaded ?: (try {
        decode(JSONObject(String(file.readFully(), Charsets.UTF_8)))
    } catch (_: Exception) { Saved(emptyList(), emptyMap()) }).also { loaded = it }

    private fun write(next: Saved): Boolean = try {
        file.writeDurableRecord { it.write(encode(next).toString().toByteArray(Charsets.UTF_8)) }
        loaded = Saved(next.rows, next.bases.mapValues { (_, base) -> base.copy(checkpointAt = base.at) })
        true
    } catch (_: IOException) {
        false
    }

    private fun encode(saved: Saved) = JSONObject().put("rows", JSONArray(saved.rows.map {
        JSONArray().put(it.since).put(it.at).put(it.transfer).put(it.environment).put(it.event.name).put(it.cause.name) }))
        .put("lists", JSONObject().apply { saved.bases.forEach { (client, base) ->
            put(client, JSONObject().put("at", base.at).put("rows", JSONObject().apply { base.rows.forEach { (digest, row) -> put(digest, row.encode()) } }))
        } })

    private fun decode(json: JSONObject): Saved {
        val rows = json.getJSONArray("rows")
        val lists = json.getJSONObject("lists")
        return Saved((0 until rows.length()).mapNotNull { index -> runCatching {
            rows.getJSONArray(index).let { TransferSeen(it.getLong(0), it.getLong(1), it.getString(2), it.getString(3),
                TransferSeenEvent.valueOf(it.getString(4)), TransferSeenCause.valueOf(it.getString(5))) } }.getOrNull() },
            lists.keys().asSequence().associateWith { client ->
                val base = lists.getJSONObject(client)
                val listed = base.getJSONObject("rows")
                Base(base.getLong("at"), listed.keys().asSequence().associateWith { Listed.decode(listed.getString(it)) })
            })
    }

    companion object {
        const val MAX_ROWS = 500
        const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000
        private const val MAX_LISTED = 10_000
        /** More at once is a client that reloads its list, or one large change. */
        const val MANY = 25
        /** A command can take effect some time after it was sent. */
        private const val LEAD_MS = 2 * 60_000L
        private const val SAVE_EVERY_MS = 10 * 60_000L
        private val LOCK = Any()
        val revision = MutableStateFlow(0L)
        @Volatile private var shared: TransferSeenStore? = null

        fun shared(context: Context): TransferSeenStore = shared ?: synchronized(LOCK) {
            shared ?: TransferActionStore.shared(context).let { sent ->
                TransferSeenStore(context) { if (sent.enabled) sent.read() else null } }.also { shared = it }
        }
    }
}

internal fun TransferSeen.line(time: (Long) -> String = ::outcomeTime): String =
    "${time(since)} to ${time(at)}: ${event.label}" + if (cause == TransferSeenCause.UNKNOWN) "." else " · ${cause.label}."

/** Fixed words and UTC times only: no name, identifier, client address or path can enter the text. */
internal fun seenReport(rows: List<TransferSeen>): String? {
    if (rows.isEmpty()) return null
    return buildList {
        add("Changes seen in saved clients' lists")
        add("Compared on this device. Each change happened between the two UTC times. \"Inferred\" is a conclusion, not something a client reported.")
        rows.asReversed().forEach { row -> add(row.line { Instant.ofEpochMilli(it).toString() }) }
    }.joinToString("\n")
}

/** Compares every newly accepted list of a saved client. Without the person's choice it does nothing. */
@Composable
internal fun RecordSeenChanges(sources: List<EnvironmentTransferSnapshot>) {
    val context = LocalContext.current.applicationContext
    val complete = sources.filter { it.environment != EnvironmentSnapshots.LOCAL && it.canClaimCompleteLiveInventory }
    LaunchedEffect(complete.map { it.environment to it.observedAtEpochMillis }) {
        if (complete.isNotEmpty()) withContext(Dispatchers.IO) {
            val store = TransferSeenStore.shared(context)
            if (store.enabled) complete.forEach { store.observe(it.environment.value, requireNotNull(it.observedAtEpochMillis), it.transfers) }
        }
    }
}

internal const val SEEN_HISTORY_TAG = "chunks.seen"

/** Remote Details: what the client's own list showed for this transfer, beside the commands Chunks sent. */
@Composable
internal fun TransferSeenSection(key: UnifiedTransferKey, copyOwner: DetailCopyOwner?) {
    if (key.environment == EnvironmentSnapshots.LOCAL) return
    val context = LocalContext.current
    val revision by TransferSeenStore.revision.collectAsState()
    var rows by remember(key) { mutableStateOf<List<TransferSeen>>(emptyList()) }
    LaunchedEffect(key, revision) { rows = withContext(Dispatchers.IO) { TransferSeenStore.shared(context).of(key) } }
    if (rows.isEmpty()) return
    val lines = rows.takeLast(20).asReversed().map { it.line() }
    Card(Modifier.fillMaxWidth().testTag(SEEN_HISTORY_TAG)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Changes in the client's list", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text("Each change happened between the two times, whoever made it.", style = MaterialTheme.typography.bodySmall)
            SelectableDetailText(copyOwner, lines) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

/** Beside the command history: its own switch, review and Clear. */
@Composable
internal fun TransferSeenHistoryOptions() {
    val context = LocalContext.current
    val store = remember(context) { TransferSeenStore.shared(context) }
    val revision by TransferSeenStore.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var rows by remember { mutableStateOf<List<TransferSeen>>(emptyList()) }
    var reviewing by remember { mutableStateOf(false) }
    var erasing by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(revision) {
        val (on, seen) = withContext(Dispatchers.IO) { store.enabled to store.read() }
        enabled = on
        rows = seen
    }
    fun change(done: String, work: () -> Boolean) {
        if (busy) return
        busy = true
        erasing = null
        scope.launch {
            try {
                notice = if (withContext(Dispatchers.IO) { work() }) done else "The change could not be saved."
            } finally { busy = false }
        }
    }
    fun turn(on: Boolean) = change(if (on) "Changes will be recorded from the next list." else "Recording stopped and the record was erased.") {
        store.setEnabled(on) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Changes seen on saved clients", style = MaterialTheme.typography.titleMedium)
        Text("Compares each client's list with the one before it, also after Chunks was closed. It records transfers that finished, failed, " +
            "started, stopped, appeared or disappeared, and says when Chunks on this device was not the cause. Up to ${TransferSeenStore.MAX_ROWS} " +
            "changes for 30 days, on this device only, without names, addresses or folders.", style = MaterialTheme.typography.bodySmall)
        val on = enabled
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$SEEN_HISTORY_TAG.enabled").toggleable(
            value = on == true, enabled = on != null && !busy, role = Role.Switch,
            onValueChange = { next -> if (next || rows.isEmpty()) turn(next) else erasing = true }), verticalAlignment = Alignment.CenterVertically) {
            Text("Record changes", Modifier.weight(1f))
            ChunksSwitch(identity = "record-changes", checked = on == true, onCheckedChange = null, enabled = on != null && !busy)
        }
        if (on == true && rows.isEmpty()) Text("No changes recorded.", style = MaterialTheme.typography.bodyMedium)
        SeenHistoryReview(rows, reviewing) { reviewing = it }
        if (rows.isNotEmpty() && erasing == null) OutlinedButton(onClick = { erasing = false }, enabled = !busy,
            modifier = button.testTag("$SEEN_HISTORY_TAG.clear")) { Text("Clear recorded changes…") }
        erasing?.let { stop ->
            Text(if (stop) "Stop recording and erase all ${rows.size} recorded changes?" else "Erase all ${rows.size} recorded changes?")
            LocalTransferConfirmationActions(confirmLabel = if (stop) "Stop and erase" else "Erase changes", cancelLabel = "Cancel", enabled = !busy,
                onConfirm = { if (stop) turn(false) else change("Recorded changes erased.") { store.clear() } }, onCancel = { erasing = null })
        }
        notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun SeenHistoryReview(rows: List<TransferSeen>, open: Boolean, onOpen: (Boolean) -> Unit) {
    val report = remember(rows) { seenReport(rows) } ?: return
    OutlinedButton(onClick = { onOpen(!open) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$SEEN_HISTORY_TAG.review")) {
        Text(if (open) "Close recorded changes" else "Review recorded changes (${rows.size})")
    }
    if (!open) return
    val clipboard = rememberInformationClipboard(report, sensitive = true) { true }
    SelectableInformation(clipboard) { Text(report, style = MaterialTheme.typography.bodyMedium) }
    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Copy recorded changes") }
}
