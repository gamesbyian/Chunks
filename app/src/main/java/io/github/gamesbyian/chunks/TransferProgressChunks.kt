package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where one bar's chunks end, in millionths of the whole. Each chunk is progress that Chunks saw arrive between two
 * looks; the first one is everything that was already there. Never pieces, files, speeds or proof of verified data.
 */
internal object ProgressChunks {
    const val INTERVAL_MS = 2_000L
    const val MINIMUM = 50_000
    private const val WHOLE = 1_000_000
    const val MAX_ENDS = WHOLE / MINIMUM + 1

    /** Update ascending ends after [value] was seen. [due] means an interval for adding a new end has elapsed. */
    fun next(ends: List<Int>, value: Int, due: Boolean): List<Int> {
        val now = value.coerceIn(0, WHOLE)
        // Less than before, as after a recheck: nothing may end beyond what is there now.
        val kept = if ((ends.lastOrNull() ?: 0) <= now) ends else ends.takeWhile { it <= now }
        val last = kept.lastOrNull() ?: 0
        return when {
            // The whole bar: a last piece too small for a chunk of its own joins its neighbour.
            now == WHOLE -> if (last == WHOLE) kept else (if (WHOLE - last < MINIMUM) kept.dropLast(1) else kept) + WHOLE
            // Dropping an end leaves the chunk it closed growing again from where it began.
            kept.size < ends.size -> kept
            now - last >= MINIMUM && (due || ends.isEmpty()) -> kept + now
            else -> kept
        }
    }

    /** Seams to draw inside a bar filled to [value]; the last chunk may still be growing. */
    fun seams(ends: List<Int>, value: Int): List<Int> = ends.filter { it in 1 until value }

    fun valid(ends: List<Int>): Boolean = ends.size <= MAX_ENDS && ends.all { it in 1..WHOLE } &&
        ends.zipWithNext().all { (a, b) -> a < b }
}

private const val MAX_TRANSFERS = 2_000
private const val FLUSH_INTERVAL_MS = 2_000L

/** Private digests and chunk ends only: no name, address or folder. A lost file only means a plain bar. */
internal class ProgressChunkStore(path: File) {
    private val file = AtomicFile(path)
    private val rows = load()
    private var dirty = false

    fun read(digest: String): List<Int> = rows[digest].orEmpty()
    val hasPendingWrite: Boolean get() = dirty

    fun update(digest: String, ends: List<Int>) {
        if (read(digest) == ends) return
        rows.remove(digest)
        if (ends.isNotEmpty()) rows[digest] = ends
        while (rows.size > MAX_TRANSFERS) rows.remove(rows.keys.first())
        dirty = true
    }

    /** Returns the bytes written, useful for comparing the same observation workload. */
    fun flush(): Int {
        if (!dirty) return 0
        val bytes = JSONObject().apply { rows.forEach { (digest, ends) -> put(digest, JSONArray(ends)) } }
            .toString().toByteArray(Charsets.UTF_8)
        val output = try { file.startWrite() } catch (_: IOException) { return 0 }
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (_: IOException) {
            file.failWrite(output)
            return 0
        }
        dirty = false
        return bytes.size
    }

    private fun load() = LinkedHashMap<String, List<Int>>().also { all ->
        try {
            // A valid record is below 300 bytes even with the maximum number of ends.
            val raw = file.openRead().use { input ->
                val size = input.channel.size()
                if (size !in 1L..(MAX_TRANSFERS * 300L)) return@also
                input.bufferedReader(Charsets.UTF_8).readText()
            }
            val json = JSONObject(raw)
            json.keys().forEach { digest -> runCatching {
                val list = json.getJSONArray(digest)
                if (all.size < MAX_TRANSFERS && list.length() <= ProgressChunks.MAX_ENDS) {
                    val ends = List(list.length()) { list.getInt(it) }
                    if (ProgressChunks.valid(ends)) all[digest] = ends
                }
            } }
        } catch (_: IOException) {
            // Missing or unreadable history starts as a plain bar.
        } catch (_: org.json.JSONException) {
            all.clear()
        }
    }
}

/** One owner for every bar of a transfer, so its row and its Details always show the same chunks. */
internal object TransferProgressChunks {
    /** Updated only while holding [work]. */
    private class Observation(val digest: String, var observedAt: Long, var lookedAt: Long)
    private val shown = mutableStateMapOf<UnifiedTransferKey, List<Int>>()
    private val recent = LinkedHashMap<UnifiedTransferKey, Observation>(16, 0.75f, true)
    private val work = Mutex()
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var flushJob: Job? = null
    private var store: ProgressChunkStore? = null

    fun of(key: UnifiedTransferKey?): List<Int> = key?.let(shown::get).orEmpty()

    /** The transfer's own bar outline, the same one in every place, session and later version. */
    fun shape(key: UnifiedTransferKey?): Int =
        key?.let { MouldedShapes.seed(it.environment.value + "\u0000" + it.storedIdentity()) } ?: 0

    /** Current readings only. A last-known or hidden value is not something that was seen now. */
    suspend fun observe(context: Context, readings: Map<UnifiedTransferKey, Int>, now: Long = SystemClock.elapsedRealtime()) {
        if (readings.isEmpty()) return
        withContext(Dispatchers.IO) {
            val observation = currentCoroutineContext()
            work.withLock {
                observation.ensureActive()
                val saved = store ?: ProgressChunkStore(File(context.applicationContext.noBackupFilesDir,
                    "progress-chunks-v1.json")).also { store = it }
                Snapshot.withMutableSnapshot {
                    // For a roster above the history limit, use a stable subset of its frame.
                    // Cycling the whole roster through the LRU on every look would forget all its timing.
                    for ((key, value) in readings.entries.asSequence().take(MAX_TRANSFERS)) {
                        val previous = recent[key]
                        if (previous != null && now < previous.observedAt) continue
                        val digest = previous?.digest ?: runCatching { privateTransferRecordKey(key.environment.value, key.storedIdentity()) }
                            .getOrNull() ?: continue
                        val visible = shown[key]
                        val before = visible ?: saved.read(digest)
                        val due = previous == null || now - previous.lookedAt >= ProgressChunks.INTERVAL_MS
                        val after = ProgressChunks.next(before, value, due)
                        if (previous == null) recent[key] = Observation(digest, now, now)
                        else {
                            previous.observedAt = now
                            if (due) previous.lookedAt = now
                        }
                        if (after.isEmpty()) {
                            if (visible != null) shown.remove(key)
                        } else if (visible != after) shown[key] = after
                        if (after != before) saved.update(digest, after)
                        if (recent.size > MAX_TRANSFERS) {
                            val evicted = recent.keys.first()
                            recent.remove(evicted)
                            shown.remove(evicted)
                        }
                    }
                }
                if (saved.hasPendingWrite) scheduleFlush(saved)
            }
        }
    }

    private fun scheduleFlush(saved: ProgressChunkStore) {
        if (flushJob != null) return
        flushJob = writer.launch {
            delay(FLUSH_INTERVAL_MS)
            work.withLock {
                flushJob = null
                saved.flush()
            }
        }
    }

    /** The device's own screen reads the same rows without the combined list. */
    suspend fun observeLocal(context: Context, rows: List<io.github.gamesbyian.chunks.engine.LocalTransferStatus>) =
        observe(context, EnvironmentSnapshots.local(io.github.gamesbyian.chunks.model.LocalInventoryFrame(rows, stale = false),
            confirmed = true, locked = false, observedAtEpochMillis = 1L).transfers.asSequence().current())

    internal suspend fun flushForTest(): Int = withContext(Dispatchers.IO) {
        work.withLock {
            flushJob?.cancel()
            flushJob = null
            store?.flush() ?: 0
        }
    }

    internal suspend fun retainedForTest(): Int = work.withLock { recent.size }

    internal suspend fun forgetForTest() = work.withLock {
        flushJob?.cancel()
        flushJob = null
        Snapshot.withMutableSnapshot { shown.clear() }
        recent.clear()
        store = null
    }
}

/** Every client's current rows, whether or not they are scrolled into view. */
@Composable
internal fun RecordProgressChunks(sources: List<EnvironmentTransferSnapshot>) {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(sources) {
        TransferProgressChunks.observe(context, sources.asSequence()
            .filter { it.availability == EnvironmentAvailability.LIVE }
            .flatMap { it.transfers }.current())
    }
}

private fun Sequence<UnifiedTransferObservation>.current(): Map<UnifiedTransferKey, Int> = buildMap {
    this@current.forEach { row ->
        val key = row.privateRecordKey
        val value = row.progressPpm
        // While existing data is being checked the figure counts the check, not the download.
        if (key != null && value != null && row.metadataPending != true && row.checkingExistingData != true) put(key, value)
    }
}
