package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.isBidiFormattingControl
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.FileSearchLimitReached
import java.math.BigInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One explicitly requested, bounded read-only search over exact selected jobs.
 * Adapter responses are observations, not verified metainfo completeness or
 * proof of readable payload bytes. No operation here grants mutation authority.
 */
internal object SelectedFileSearch {
    const val MAX_TRANSFERS = 24
    const val MAX_FILES_PER_TRANSFER = 4_096
    const val MAX_FILES_TOTAL = 20_000
    const val MAX_PATH_LENGTH = 4_096
    const val MAX_PATH_CHARS_TOTAL = 2_000_000
    const val MAX_QUERY_LENGTH = 256
    const val PAGE_SIZE = 20
    const val READ_TIMEOUT_MILLIS = 12_000L

    data class Target(
        val key: UnifiedTransferKey,
        val clientLabel: String,
        val transferName: String,
        val metadataPending: Boolean?,
        /** Null for unavailable, stale, or unverified read owners. */
        val read: (suspend () -> List<ClientFile>)?,
        /** Must check exact current session and authorization before and after each read. */
        val authorized: () -> Boolean,
        val requiresDefinition: Boolean = false,
        val routeRow: io.github.gamesbyian.chunks.model.UnifiedTransferObservation? = null,
        val routeLabels: Map<String, String> = emptyMap(),
        /** Null where file priorities belong to the transfer's own details. */
        val writer: SelectedFilePriority.Writer? = null
    )

    enum class Progress(private val labelMessage: Message) {
        COMPLETE(message("selected_file_search.all_bytes_reported", "All bytes reported")), PARTIAL(message("selected_file_search.some_bytes_reported", "Some bytes reported")), EMPTY(message("selected_file_search.no_bytes_completed",
            "No bytes completed")),
        UNKNOWN(message("selected_file_search.completed_bytes_unknown", "Completed bytes unknown"));
        val label: String get() = labelMessage.text

        companion object {
            fun of(file: ClientFile) = when (file.completedBytes) {
                null -> UNKNOWN
                file.sizeBytes -> COMPLETE
                0L -> EMPTY
                else -> PARTIAL
            }
        }
    }

    data class Filters(
        val extension: String = "",
        val minimum: String = "",
        val maximum: String = "",
        val priority: ClientFilePriority? = null,
        val owner: UnifiedTransferKey? = null,
        val progress: Progress? = null,
        val acrossJobs: Boolean = false
    ) {
        private val lower = if (minimum.isEmpty()) 0L else minimum.toLongOrNull()
        private val upper = if (maximum.isEmpty()) Long.MAX_VALUE else maximum.toLongOrNull()
        val valid = (!acrossJobs || owner == null) && lower != null && upper != null && lower >= 0 && lower <= upper &&
            (minimum + maximum).all { it in '0'..'9' } && extension.length <= 64 &&
            extension.none { it.isWhitespace() || it.isISOControl() || it in "./\\" }
        val active get() = extension.isNotEmpty() || minimum.isNotEmpty() || maximum.isNotEmpty() ||
            priority != null || owner != null || progress != null || acrossJobs

        fun accepts(file: ClientFile): Boolean {
            if (!valid || file.sizeBytes !in requireNotNull(lower)..requireNotNull(upper) ||
                priority != null && file.priority != priority) return false
            if (progress != null && Progress.of(file) != progress) return false
            if (extension.isEmpty()) return true
            val name = file.path.substringAfterLast('/').substringAfterLast('\\')
            return name.lastIndexOf('.') > 0 && name.substringAfterLast('.').equals(extension, ignoreCase = true)
        }
    }

    enum class Coverage { OBSERVED, METADATA_PENDING, EMPTY_OR_UNKNOWN, UNAVAILABLE, LIMITED, INVALID }
    data class SourceResult(val key: UnifiedTransferKey, val coverage: Coverage, val examined: Int)
    data class Match(
        val key: UnifiedTransferKey,
        val clientLabel: String,
        val transferName: String,
        val index: Int,
        val path: String,
        val sizeBytes: Long,
        val completedBytes: Long?,
        val observedAtMillis: Long,
        val priority: ClientFilePriority,
        val cost: Int? = null,
        val localRegistration: io.github.gamesbyian.chunks.rpc.LocalJobRegistration? = null
    )
    enum class Order(private val labelMessage: Message) {
        SOURCE(message("selected_file_search.provider_order", "Provider order")), RELEVANCE(message("selected_file_search.best_match", "Best match")), PATH(message("selected_file_search.path_a_to_z", "Path A to Z")),
        SIZE(message("common.largest_first", "Largest first")), REMAINING(message("selected_file_search.most_bytes_remaining_first", "Most bytes remaining first"));
        val label: String get() = labelMessage.text
    }

    /** Validated rows have nonnegative byte counts. Promote a subtotal only if the next row would overflow it. */
    private class ByteTotal {
        private var subtotal = 0L
        private var carried = BigInteger.ZERO

        fun add(bytes: Long) {
            if (bytes > Long.MAX_VALUE - subtotal) {
                carried += BigInteger.valueOf(subtotal)
                subtotal = bytes
            } else subtotal += bytes
        }

        fun exact(): BigInteger = carried + BigInteger.valueOf(subtotal)
    }

    data class Result(val matches: List<Match>, val sources: List<SourceResult>) {
        val identity = Any()
        suspend fun ordered(order: Order): List<Match> {
            if (order == Order.SOURCE) return matches
            return withContext(Dispatchers.Default) {
                val context = currentCoroutineContext()
                val comparator = when (order) {
                    Order.RELEVANCE -> compareBy<Match> { it.cost }
                    Order.PATH -> compareBy<Match, String>(String.CASE_INSENSITIVE_ORDER) { it.path }
                    Order.SIZE -> compareByDescending<Match> { it.sizeBytes }
                    Order.REMAINING -> compareByDescending<Match> { row ->
                        row.completedBytes?.let { row.sizeBytes - it }
                    }
                    Order.SOURCE -> error(tr("selected_file_search.provider_order_already_available", "Provider order already available"))
                }
                matches.sortedWith { left, right ->
                    context.ensureActive()
                    comparator.compare(left, right)
                }
            }
        }

        // The same content can occur in more than one transfer. Sum reported rows, never disk usage.
        val matchedBytes: BigInteger
        val unknownProgress: Int
        val reportedRemaining: BigInteger

        init {
            val bytes = ByteTotal()
            val remaining = ByteTotal()
            var unknown = 0
            for (row in matches) {
                bytes.add(row.sizeBytes)
                val completed = row.completedBytes
                if (completed == null) unknown++
                else remaining.add(row.sizeBytes - completed)
            }
            matchedBytes = bytes.exact()
            unknownProgress = unknown
            reportedRemaining = remaining.exact()
        }
        val hasCoverageGap: Boolean get() = sources.any { it.coverage != Coverage.OBSERVED }
        val pageCount: Int get() = ((matches.size + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)
        fun page(index: Int): List<Match> {
            require(index in 0 until pageCount)
            val start = index * PAGE_SIZE
            return matches.subList(start, minOf(start + PAGE_SIZE, matches.size))
        }
    }

    sealed interface Outcome {
        data class Observed(val result: Result) : Outcome
        /** Never publish even earlier results if the selected view is no longer authorized. */
        data object Revoked : Outcome
        data object InvalidRequest : Outcome
    }

    suspend fun scan(
        rawQuery: String,
        targets: List<Target>,
        viewCurrent: () -> Boolean,
        clock: () -> Long = System::currentTimeMillis,
        filters: Filters = Filters(),
        includeDefinitions: Boolean = false,
        progress: (Int, Int) -> Unit = { _, _ -> }
    ): Outcome {
        val query = rawQuery.trim()
        if (!filters.valid || (query.isEmpty() && !filters.active) || query.length > MAX_QUERY_LENGTH ||
            query.any(Char::isISOControl) || targets.isEmpty() ||
            targets.size > MAX_TRANSFERS || targets.map { it.key }.distinct().size != targets.size
        ) return Outcome.InvalidRequest
        val scoped = targets.filter { filters.owner == null || it.key == filters.owner }
        if (scoped.isEmpty() || (filters.acrossJobs && scoped.size < 2)) return Outcome.InvalidRequest
        val matcher = query.takeIf { it.isNotEmpty() }?.let { LocalSearchQuery(it, LocalSearchQuery.Domain.FILES) }
        val matches = ArrayList<Match>()
        val sources = ArrayList<SourceResult>()
        var examined = 0
        var examinedPathChars = 0

        for (target in scoped) {
            currentCoroutineContext().ensureActive()
            if (!viewCurrent()) return Outcome.Revoked
            val read = target.read
            val coverage = when {
                target.requiresDefinition && !includeDefinitions -> Coverage.UNAVAILABLE
                !target.authorized() || read == null -> Coverage.UNAVAILABLE
                target.metadataPending == true -> Coverage.METADATA_PENDING
                examined >= MAX_FILES_TOTAL || examinedPathChars >= MAX_PATH_CHARS_TOTAL -> Coverage.LIMITED
                else -> null
            }
            if (coverage != null) {
                sources += SourceResult(target.key, coverage, 0)
                progress(sources.size, scoped.size)
                continue
            }
            // A timeout is bounded observation failure, not a missing transfer.
            var readLimitReached = false
            val files = try {
                withTimeoutOrNull(READ_TIMEOUT_MILLIS) { requireNotNull(read).invoke() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: FileSearchLimitReached) {
                readLimitReached = true
                null
            } catch (_: Exception) {
                null
            }
            currentCoroutineContext().ensureActive()
            if (!viewCurrent() || !target.authorized()) return Outcome.Revoked
            if (files.isNullOrEmpty()) {
                val missingCoverage = when {
                    readLimitReached -> Coverage.LIMITED
                    files == null -> Coverage.UNAVAILABLE
                    else -> Coverage.EMPTY_OR_UNKNOWN
                }
                sources += SourceResult(target.key, missingCoverage, 0)
                progress(sources.size, scoped.size)
                continue
            }

            // Potentially expensive Unicode matching and row validation are CPU work,
            // not UI work. Authorization checks remain on the caller dispatcher.
            val inspected = withContext(Dispatchers.Default) {
                inspect(target, files, matcher, filters, MAX_FILES_TOTAL - examined,
                    MAX_PATH_CHARS_TOTAL - examinedPathChars, clock())
            }
            if (!viewCurrent() || !target.authorized()) return Outcome.Revoked
            examined += inspected.examined
            examinedPathChars += inspected.pathChars
            matches += inspected.matches
            sources += SourceResult(target.key, inspected.coverage, inspected.examined)
            progress(sources.size, scoped.size)
        }
        currentCoroutineContext().ensureActive()
        val result = withContext(Dispatchers.Default) {
            Result(if (filters.acrossJobs) sharedNames(matches) else matches.toList(), sources.toList())
        }
        // Also revoke on a previously read owner's generation change.
        if (!viewCurrent() || targets.any { it.read != null && !it.authorized() }) return Outcome.Revoked
        return Outcome.Observed(result)
    }

    /** Compare reported metadata only, after all other filters. Keep each original row for individual review. */
    private suspend fun sharedNames(rows: List<Match>): List<Match> {
        val context = currentCoroutineContext()
        val seen = HashMap<String, MutableMap<Long, UnifiedTransferKey>>()
        val shared = HashMap<String, MutableSet<Long>>()
        fun leaf(row: Match) = row.path.substringAfterLast('/').substringAfterLast('\\')
        for (row in rows) {
            context.ensureActive()
            val name = leaf(row)
            if (name.isBlank() || name == "." || name == "..") continue
            val previous = seen.getOrPut(name) { hashMapOf() }.putIfAbsent(row.sizeBytes, row.key)
            if (previous != null && previous != row.key) shared.getOrPut(name) { hashSetOf() }.add(row.sizeBytes)
        }
        return rows.filter { row ->
            context.ensureActive()
            shared[leaf(row)]?.contains(row.sizeBytes) == true
        }
    }

    private data class Inspected(
        val coverage: Coverage,
        val examined: Int,
        val pathChars: Int,
        val matches: List<Match>
    )

    private suspend fun inspect(
        target: Target, files: List<ClientFile>, query: LocalSearchQuery?, filters: Filters,
        remainingFiles: Int, remainingPathChars: Int, observedAt: Long
    ): Inspected {
        val limit = minOf(MAX_FILES_PER_TRANSFER, remainingFiles)
        val indices = HashSet<Int>()
        val matches = ArrayList<Match>()
        var examined = 0
        var pathChars = 0
        for (file in files.asSequence().take(limit)) {
            currentCoroutineContext().ensureActive()
            if (file.path.length > remainingPathChars - pathChars) break
            // Preserve provider indices, including sparse indices and repeated paths.
            // Duplicate indices or malformed rows are ambiguous; refuse this source.
            if (file.index < 0 || file.sizeBytes < 0 || file.path.isBlank() ||
                file.path.length > MAX_PATH_LENGTH ||
                file.path.any { it.isISOControl() || it.isBidiFormattingControl() } ||
                file.completedBytes?.let { n -> n !in 0L..file.sizeBytes } == true ||
                !indices.add(file.index)
            ) return Inspected(Coverage.INVALID, 0, 0, emptyList())
            examined++
            pathChars += file.path.length
            if (filters.accepts(file)) {
                val cost = if (query == null) null else query.cost(file.path) ?: continue
                matches += Match(target.key, target.clientLabel, target.transferName, file.index,
                    file.path, file.sizeBytes, file.completedBytes, observedAt, file.priority, cost,
                    file.localRegistration)
            }
        }
        return Inspected(if (files.size > examined) Coverage.LIMITED else Coverage.OBSERVED,
            examined, pathChars, matches)
    }
}
