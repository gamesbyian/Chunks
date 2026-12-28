package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

    /** The ends after [value] was seen. [due]: at least one interval has passed since the last look that could add one. */
    fun next(ends: List<Int>, value: Int, due: Boolean): List<Int> {
        val now = value.coerceIn(0, WHOLE)
        // Less than before, as after a recheck: nothing may end beyond what is there now.
        val kept = ends.filter { it <= now }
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

    fun valid(ends: List<Int>): Boolean = ends.size <= WHOLE / MINIMUM + 1 && ends.all { it in 1..WHOLE } &&
        ends.zipWithNext().all { (a, b) -> a < b }
}

/** Private digests and chunk ends only: no name, address or folder. A lost file only means a plain bar. */
internal class ProgressChunkStore(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "progress-chunks-v1.json"))
    private var rows: LinkedHashMap<String, List<Int>>? = null

    fun read(digest: String): List<Int> = load()[digest].orEmpty()

    fun save(changed: Map<String, List<Int>>) {
        if (changed.isEmpty()) return
        val all = load()
        changed.forEach { (digest, ends) -> all.remove(digest); if (ends.isNotEmpty()) all[digest] = ends }
        while (all.size > MAX_TRANSFERS) all.remove(all.keys.first())
        val output = try { file.startWrite() } catch (_: IOException) { return }
        try {
            output.write(JSONObject().apply { all.forEach { (digest, ends) -> put(digest, JSONArray(ends)) } }
                .toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (_: IOException) { file.failWrite(output) }
    }

    private fun load(): LinkedHashMap<String, List<Int>> = rows ?: LinkedHashMap<String, List<Int>>().also { all ->
        try {
            val json = JSONObject(String(file.readFully(), Charsets.UTF_8))
            json.keys().forEach { digest -> runCatching {
                val ends = json.getJSONArray(digest).let { list -> List(list.length()) { list.getInt(it) } }
                if (ProgressChunks.valid(ends)) all[digest] = ends
            } }
        } catch (_: Exception) { }
        rows = all
    }

    private companion object { const val MAX_TRANSFERS = 2_000 }
}

/** One owner for every bar of a transfer, so its row and its Details always show the same chunks. */
internal object TransferProgressChunks {
    private val shown = mutableStateMapOf<UnifiedTransferKey, List<Int>>()
    private val looked = HashMap<UnifiedTransferKey, Long>()
    private val work = Mutex()
    private var store: ProgressChunkStore? = null

    fun of(key: UnifiedTransferKey?): List<Int> = key?.let(shown::get).orEmpty()

    /** The transfer's own bar outline, the same one in every place, session and later version. */
    fun shape(key: UnifiedTransferKey?): Int =
        key?.let { MouldedShapes.seed(it.environment.value + "\u0000" + it.storedIdentity()) } ?: 0

    /** Current readings only. A last-known or hidden value is not something that was seen now. */
    suspend fun observe(context: Context, readings: Map<UnifiedTransferKey, Int>, now: Long = SystemClock.elapsedRealtime()) {
        if (readings.isEmpty()) return
        withContext(Dispatchers.IO + NonCancellable) { work.withLock {
            val saved = store ?: ProgressChunkStore(context).also { store = it }
            val changed = HashMap<String, List<Int>>()
            readings.forEach { (key, value) ->
                val digest by lazy(LazyThreadSafetyMode.NONE) {
                    runCatching { privateTransferRecordKey(key.environment.value, key.storedIdentity()) }.getOrNull() }
                val before = shown[key] ?: digest?.let(saved::read) ?: return@forEach
                val last = looked[key]
                val due = last == null || now - last >= ProgressChunks.INTERVAL_MS || now < last
                if (due) looked[key] = now
                val after = ProgressChunks.next(before, value, due)
                if (shown[key] != after) shown[key] = after
                if (after != before) digest?.let { changed[it] = after }
            }
            saved.save(changed)
        } }
    }

    /** The device's own screen reads the same rows without the combined list. */
    suspend fun observeLocal(context: Context, rows: List<io.github.gamesbyian.chunks.engine.LocalTransferStatus>) =
        observe(context, EnvironmentSnapshots.local(io.github.gamesbyian.chunks.model.LocalInventoryFrame(rows, stale = false),
            confirmed = true, locked = false, observedAtEpochMillis = 1L).transfers.current())

    internal suspend fun forgetForTest() = work.withLock { shown.clear(); looked.clear(); store = null }
}

/** Every client's current rows, whether or not they are scrolled into view. */
@Composable
internal fun RecordProgressChunks(sources: List<EnvironmentTransferSnapshot>) {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(sources) {
        TransferProgressChunks.observe(context, sources.filter { it.availability == EnvironmentAvailability.LIVE }
            .flatMap { it.transfers }.current())
    }
}

private fun List<UnifiedTransferObservation>.current(): Map<UnifiedTransferKey, Int> = buildMap {
    this@current.forEach { row ->
        val key = row.privateRecordKey
        val value = row.progressPpm
        // While existing data is being checked the figure counts the check, not the download.
        if (key != null && value != null && row.metadataPending != true && row.checkingExistingData != true) put(key, value)
    }
}
