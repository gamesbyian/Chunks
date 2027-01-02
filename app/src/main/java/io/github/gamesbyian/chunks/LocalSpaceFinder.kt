package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.readAllocatedFileStat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O104: which transfers on this device hold space that removing them would free, and what that does to sharing.
 * Reads file sizes only. Removal stays with the reviewed Remove action, which checks everything again.
 */
internal object LocalSpaceFinder {
    private const val MAX_FILES = 50_000
    const val LISTED = 50

    sealed interface FileObservation {
        data object Missing : FileObservation
        data object Unmeasured : FileObservation
    }

    /** One file's own record on disk. */
    data class Seen(val device: Long, val inode: Long, val bytes: Long, val links: Long) : FileObservation

    data class Job(val status: LocalTransferStatus, val files: List<File>, val complete: Boolean = true)

    /** [frees] counts only blocks no other name or listed transfer holds. Null when a file could not be measured. */
    data class Found(val status: LocalTransferStatus, val frees: Long?, val stays: Long, val alsoUsedBy: String?) {
        val sharing get() = !status.stopped
    }

    fun find(jobs: List<Job>, active: () -> Boolean = { true }, look: (File) -> FileObservation = ::observe): List<Found>? {
        class Held(val seen: Seen) { val names = HashMap<Int, Int>() }
        val held = HashMap<Pair<Long, Long>, Held>()
        val unmeasured = BooleanArray(jobs.size)
        jobs.forEachIndexed { index, job ->
            unmeasured[index] = !job.complete
            for (file in job.files) {
                if (!active()) return null
                when (val seen = look(file)) {
                    FileObservation.Missing -> Unit
                    FileObservation.Unmeasured -> unmeasured[index] = true
                    is Seen -> held.getOrPut(seen.device to seen.inode) { Held(seen) }.names.merge(index, 1, Int::plus)
                }
            }
        }
        if (!active()) return null
        val frees = LongArray(jobs.size)
        val stays = LongArray(jobs.size)
        val others = arrayOfNulls<Int>(jobs.size)
        for (file in held.values) for ((job, names) in file.names) {
            if (file.names.size == 1 && file.seen.links <= names) frees[job] += file.seen.bytes
            else {
                stays[job] += file.seen.bytes
                others[job] = others[job] ?: file.names.keys.firstOrNull { it != job }
            }
        }
        return jobs.mapIndexed { index, job ->
            Found(job.status, frees[index].takeIf { !unmeasured[index] }, stays[index],
                others[index]?.let { jobs[it].status.name })
        }.sortedWith(compareByDescending<Found> { it.frees ?: -1L }.thenBy { it.status.name }.thenBy { it.status.infoHash })
    }

    private fun observe(file: File): FileObservation = try {
        val stat = file.readAllocatedFileStat() ?: return FileObservation.Missing
        Seen(stat.st_dev, stat.st_ino, stat.st_blocks * 512, stat.st_nlink)
    } catch (_: Exception) {
        FileObservation.Unmeasured
    }

    /** Null when the Local engine or its complete list is unavailable. */
    fun read(active: () -> Boolean): List<Found>? {
        val engine = LocalEngineHolder.current() ?: return null
        val paths = engine.completeStoragePaths(MAX_FILES, active) ?: return null
        val jobs = paths.map { job ->
            Job(job.status, job.paths.map { File(job.status.savePath, it) }, job.complete)
        }
        return find(jobs, active)?.takeIf { engine === LocalEngineHolder.current() }
    }

    fun space(found: Found): String = when {
        found.frees == null -> tr("common.the_space_this_frees_could_not_be", "The space this frees could not be measured.")
        found.frees == 0L && found.stays == 0L -> tr("local_space_finder.holds_no_storage_yet", "Holds no storage yet.")
        else -> tr("local_space_finder.frees_about", "Frees about {frees}.", Units.bytes(found.frees))
    } + when {
        found.stays == 0L -> ""
        found.alsoUsedBy != null -> tr("local_space_finder.stays_in_use_because_uses_the_same",
            " {stays} stays in use, because “{alsoUsedBy}” uses the same files.",
            Units.bytes(found.stays), found.alsoUsedBy)
        else -> tr("local_space_finder.stays_in_use_because_the_same_files",
            " {stays} stays in use, because the same files also have another name.",
            Units.bytes(found.stays))
    }

    fun sharing(status: LocalTransferStatus): String {
        val complete = status.progressPpm == 1_000_000
        if (!complete) return tr("local_space_finder.stopped_at_removing_its_data_discards_what",
            "{stopped, select, yes {Stopped} other {Active}} at {progressPpm}%. Removing its data discards what was received.",
            status.stopped, status.progressPpm / 10_000)
        if (status.stopped) return tr("local_space_finder.complete_and_stopped_it_is_not_shared",
            "Complete and stopped. It is not shared now. Without its data it cannot be shared again.")
        val ratio = if (status.wantedBytes > 0)
            tr("local_space_finder.uploaded_times_its_size",
                " · uploaded {us} times its size",
                String.format(java.util.Locale.US, "%.2f", status.payloadUploadedBytes.toDouble() / status.wantedBytes)) else ""
        val seeds = listOfNotNull(status.swarm?.trackerReportedSeeds, status.swarm?.connectedSeeds).maxOrNull()
        return tr("local_space_finder.shared_now_removing_it_ends_sharing_from",
            "Shared now{ratio}. Removing it ends sharing from this device.{detail}",
            ratio, when {
            seeds == null -> ""
            seeds == 0 -> tr("local_space_finder.no_other_complete_copy_was_seen", " No other complete copy was seen.")
            else -> tr("local_space_finder.other_complete_copy_was_seen",
                " {seeds} other complete {seeds, plural, one {copy was} other {copies were}} seen.",
                seeds)
        })
    }
}

@Composable
internal fun LocalSpaceFinderPanel(
    read: (() -> Boolean) -> List<LocalSpaceFinder.Found>? = LocalSpaceFinder::read,
    review: @Composable (LocalTransferStatus) -> Unit = { LocalSpaceRemoval(it) }
) {
    var run by remember { mutableIntStateOf(0) }
    var reading by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<List<LocalSpaceFinder.Found>?>(null) }
    var failed by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { if (reading) reading = false else { run++; reading = true } },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("space-finder.find")) {
        GlyphLabel(if (reading) R.drawable.chunks_glyph_stop else R.drawable.chunks_glyph_search, if (reading) tr("common.stop", "Stop") else if (found == null) tr("local_space_finder.find_transfers_to_free_space",
            "Find transfers to free space") else tr("local_space_finder.check_transfers_again",
            "Check transfers again"))
    }
    if (reading) LaunchedEffect(run) {
        val rows = withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()
            try { read { task.isActive } }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        found = rows
        failed = rows == null
        reading = false
    }
    if (failed) Text(tr("local_space_finder.couldnt_read_every_transfer_on_this_device",
        "Couldn't read every transfer on this device. Start the Local engine and try again."),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    found?.let { SpaceFinderResults(it, review) }
}

@Composable
private fun SpaceFinderResults(found: List<LocalSpaceFinder.Found>, review: @Composable (LocalTransferStatus) -> Unit) {
    var includeSharing by remember(found) { mutableStateOf(false) }
    var open by remember(found) { mutableStateOf<String?>(null) }
    val matching = found.filter { includeSharing || !it.sharing }
    val shown = matching.take(LocalSpaceFinder.LISTED)
    Text(tr("local_space_finder.largest_first_by_the_storage_each_transfers",
        "Largest first, by the storage each transfer's own files hold now. Nothing is removed until you confirm it."),
        style = MaterialTheme.typography.bodySmall)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox("LocalSpaceFinder.1", includeSharing, { includeSharing = it }, Modifier.testTag("space-finder.include-sharing"))
        Text(tr("local_space_finder.include_active_transfers", "Include active transfers ({foundCount})", found.count { it.sharing }))
    }
    if (shown.isEmpty()) Text(if (found.isEmpty()) tr("local_space_finder.no_transfers_on_this_device", "No transfers on this device.") else tr("local_space_finder.no_stopped_transfers",
        "No stopped transfers."))
    for (row in shown) key(row.status.infoHash, row.status.nativeReviewToken) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(row.status.name, fontWeight = FontWeight.SemiBold)
            Text(LocalSpaceFinder.space(row), style = MaterialTheme.typography.bodySmall)
            Text(LocalSpaceFinder.sharing(row.status), style = MaterialTheme.typography.bodySmall)
            Text(row.status.savePath, style = MaterialTheme.typography.bodySmall)
            val opened = open == row.status.infoHash
            OutlinedButton(onClick = { open = if (opened) null else row.status.infoHash },
                modifier = Modifier.heightIn(min = 48.dp).testTag("space-finder.review")) {
                Text(if (opened) tr("local_space_finder.hide_removal", "Hide removal") else tr("local_space_finder.review_removal", "Review removal"))
            }
            if (opened) review(row.status)
        }
    }
    if (matching.size > shown.size) Text(tr("local_space_finder.smaller_transfers_are_not_listed",
        "{matchingCount} smaller transfers are not listed.",
        matching.size - shown.size))
}

/** The same Remove review as in Details, bound to the registration that was measured. */
@Composable
private fun LocalSpaceRemoval(status: LocalTransferStatus) {
    val observed = remember(status) { UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, status) }
    val hash = observed.key.infoHash
    val outcomeKey = observed.key.storedIdentity()
    val lockHeld by LocalMutationFence.revision.blockingState
    val locked = lockHeld || LocalDetailsRuns.running[outcomeKey] == true
    val engine = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }
    LocalDetailsRemove(hash, locked, engine, { block ->
        LocalDetailsRuns.run(hash, outcomeKey) {
            val port = engine() ?: return@run LocalDetailsRuns.ENGINE_UNAVAILABLE
            block(port)
        }
    }, observed)
    LocalDetailsRuns.outcomes[outcomeKey]?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
