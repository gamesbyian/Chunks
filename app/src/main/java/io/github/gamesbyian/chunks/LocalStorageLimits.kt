package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Projects unfinished downloads against the folder and volume limits the person saved. It uses allocated
 * blocks, so a sparse partial file is not counted twice, and an incomplete scan never counts as over a limit.
 */
internal object LocalStorageLimits {
    enum class Verdict { FITS, OVER }

    /** One saved limit; [used] is null when its folders could not be measured completely. */
    data class Limit(val roots: List<File>, val cap: Long, val used: Long?) {
        private val rootPaths = roots.map(File::toPath)
        fun covers(path: Path) = rootPaths.any { path.startsWith(it) }
    }

    /** [growth]: bytes this download can still add to the volume. */
    data class Demand(val key: String, val path: String, val growth: Long, val overridden: Boolean)

    /**
     * Reserves room in order: downloads the person resumed, then those admitted before, then the smallest.
     * A download that does not fit reserves nothing, so a smaller one can still run. No entry means unknown.
     */
    fun project(limits: List<Limit>, demands: List<Demand>, admitted: Set<String>): Map<String, Verdict> {
        val room = limits.map { limit -> limit.used?.let { (limit.cap - it).coerceAtLeast(0) } }.toMutableList()
        val verdicts = LinkedHashMap<String, Verdict>()
        demands.sortedWith(compareBy<Demand>({ !it.overridden }, { it.key !in admitted }, { it.growth }, { it.key }))
            .forEach { demand ->
                val target = Path(demand.path).normalize()
                val covering = limits.indices.filter { limits[it].covers(target) }
                val over = demand.growth > 0 && covering.any { index -> room[index]?.let { demand.growth > it } == true }
                if (over) verdicts[demand.key] = Verdict.OVER
                else if (covering.all { room[it] != null }) verdicts[demand.key] = Verdict.FITS
                if (!over || demand.overridden) covering.forEach { index ->
                    // Reservations only consume available room. Keep an exhausted limit at zero.
                    room[index] = room[index]?.let { (it - demand.growth).coerceAtLeast(0) }
                }
            }
        return verdicts
    }

    /** Only a measured, covering limit can use a more precise estimate of future allocation. */
    fun demands(
        limits: List<Limit>,
        running: List<LocalTransferStatus>,
        marks: Map<String, LocalSpaceGuardPolicy.Mark>,
        growth: (LocalTransferStatus) -> Long
    ): List<Demand> {
        val measured = limits.filter { it.used != null }
        return running.map { row ->
            val key = row.pauseJournalKey()
            val place = Path(row.savePath).normalize()
            val remaining = if (measured.any { it.covers(place) }) growth(row) else 0L
            Demand(key, row.savePath, remaining, marks[key] == LocalSpaceGuardPolicy.Mark.OVERRIDE)
        }
    }

    /** Saved limits only; measures nothing. */
    private data class Saved(val roots: List<File>, val cap: Long)
    private data class ReviewedDemand(val key: String, val registration: String, val place: String,
                                      val wantedBytes: Long, val overridden: Boolean)

    private fun saved(context: Context): List<Saved> {
        val store = LocalCapPreferenceStore(context)
        val folders = LocalDownloadPlaces.storageFolders(context).map { it.root }
        val volumes = LocalVolumeFolders.readAll(context, folders)
        return folders.mapNotNull { root -> store.get(root)?.let { Saved(listOf(root), it) } } +
            volumes.mapNotNull { volume -> store.volume(volume.id)?.let { Saved(volume.roots, it) } }
    }

    fun anySaved(context: Context): Boolean = saved(context).isNotEmpty()

    /**
     * Bounded survey for the service's single poll lane. The projected total does not move while a download
     * progresses, so a changed roster or limit, or a minute, is what calls for another scan.
     */
    class Survey(private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
        private var signature: Pair<List<Saved>, Set<ReviewedDemand>>? = null
        private var measuredAt = Long.MIN_VALUE / 2
        private var limits: List<Saved> = emptyList()
        private var verdicts: Map<String, Verdict> = emptyMap()

        /** Empty when no scan was due: an earlier verdict is not repeated as a new observation. */
        fun read(context: Context, engine: LocalTorrentEngine, state: LocalSpaceGuardStore.State,
                 observed: List<LocalTransferStatus>): Map<String, Verdict> {
            if (!state.settings.enforceLimits) return clear()
            val running = observed.filter { !it.stopped && LocalSpaceGuardPolicy.incomplete(it) }
            if (running.none(LocalSpaceGuardPolicy::holdable)) return clear()
            val now = clock()
            if (now - measuredAt < MIN_GAP_MS) return emptyMap()
            val saved = saved(context)
            if (saved.isEmpty()) return clear()
            val current = saved to running.mapTo(HashSet()) { row ->
                val key = row.pauseJournalKey()
                ReviewedDemand(key, row.nativeReviewToken, row.savePath, row.wantedBytes,
                    state.marks[key] == LocalSpaceGuardPolicy.Mark.OVERRIDE)
            }
            if (current == signature && now - measuredAt < MAX_AGE_MS) return emptyMap()
            val measuredByRoots = saved.map { it.roots }.distinct().associateWith { roots ->
                LocalAllocatedFolderProbe.measureRoots(roots).let { reading ->
                    reading.allocatedBytes.takeIf { reading.complete }
                }
            }
            val measured = saved.map { Limit(it.roots, it.cap, measuredByRoots.getValue(it.roots)) }
            val demands = demands(measured, running, state.marks) { growth(engine, it) }
            verdicts = project(measured, demands, verdicts.filterValues { it == Verdict.FITS }.keys)
            limits = saved
            signature = current
            measuredAt = clock()
            return verdicts
        }

        /** Immediately before a Pause: the same saved limits and the latest scan still say so. */
        fun over(context: Context, row: LocalTransferStatus): Boolean =
            verdicts[row.pauseJournalKey()] == Verdict.OVER && saved(context) == limits

        private fun clear(): Map<String, Verdict> {
            signature = null
            verdicts = emptyMap()
            limits = emptyList()
            return emptyMap()
        }

        /** Preallocated extents already count as used, so they are not projected again. */
        private fun growth(engine: LocalTorrentEngine, row: LocalTransferStatus): Long {
            val allocated = try {
                val owner = LocalFolderOwner(row.verifiedV2Identity ?: TorrentIdentity(row.infoHash, null),
                    row.nativeReviewToken, row.savePath)
                engine.readFilePriorities(row.infoHash, TorrentMetainfoReader.MAX_FILES)
                    ?.takeIf { files -> files.all { it.registration == owner } }
                    ?.filter { it.wanted }
                    ?.let { checkLocalAllocation(File(row.savePath), it).allocation?.allocated }
                    ?.takeIf { engine.registrationCurrent(row) }
            } catch (_: Exception) { null }
            return (row.wantedBytes - maxOf(row.doneBytes, allocated ?: 0L)).coerceAtLeast(0L)
        }
    }

    private const val MIN_GAP_MS = 10_000L
    private const val MAX_AGE_MS = 60_000L
}
