package io.github.gamesbyian.chunks

import android.content.Context
import android.os.storage.StorageManager
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.LocalCapInput
import io.github.gamesbyian.chunks.model.StorageBudget
import io.github.gamesbyian.chunks.model.StorageBudgetAdvisor
import io.github.gamesbyian.chunks.model.StorageWarning
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Only existing, accessible Local download Places on the selected allocation volume. */
internal data class LocalVolumeFolders(val id: UUID, val roots: List<File>) {
    companion object {
        fun select(selected: File, roots: List<File>, volume: (File) -> UUID?): LocalVolumeFolders? {
            if (selected !in roots) return null
            val id = volume(selected) ?: return null
            return disjoint(id, roots.distinct().filter { it == selected || volume(it) == id })
        }

        fun group(roots: List<File>, volume: (File) -> UUID?): List<LocalVolumeFolders> =
            roots.distinct().mapNotNull { root -> volume(root)?.let { it to root } }
                .groupBy({ it.first }, { it.second }).map { (id, members) -> disjoint(id, members) }

        private fun disjoint(id: UUID, roots: List<File>): LocalVolumeFolders {
            val members = roots.sortedBy { it.path.length }
            return LocalVolumeFolders(id, members.filter { candidate ->
                members.none { it != candidate && candidate.toPath().startsWith(it.toPath()) }
            })
        }

        fun read(context: Context, selected: File): LocalVolumeFolders? {
            val manager = context.getSystemService(StorageManager::class.java) ?: return null
            return select(selected, LocalDownloadPlaces.storageFolders(context).map { it.root }) { manager.volumeFor(it) }
        }

        fun readAll(context: Context, roots: List<File>): List<LocalVolumeFolders> {
            val manager = context.getSystemService(StorageManager::class.java) ?: return emptyList()
            return group(roots) { manager.volumeFor(it) }
        }

        private fun StorageManager.volumeFor(file: File): UUID? = try {
            getUuidForPath(file)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}

private data class VolumeReading(val folders: LocalVolumeFolders, val cap: Long?, val percent: Int?, val report: String)

/** Derived files Chunks writes beside downloads: verified copies and extraction output, then temporary copies. */
private fun separateStorage(context: Context): List<Pair<String, File>> = listOfNotNull(
    @Suppress("DEPRECATION")
    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        ?.let { tr("local_volume_limit.downloads_chunks_exports_visible_to_chunks", "Downloads/Chunks Exports visible to Chunks") to File(it, io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication.EXPORT_FOLDER) },
    tr("local_volume_limit.temporary_app_files", "Temporary app files") to context.cacheDir,
    context.externalCacheDir?.let { tr("local_volume_limit.temporary_shared_volume_files", "Temporary shared-volume files") to it }
)

private fun readVolumeLimit(context: Context, selected: File, checkCurrent: () -> Unit): VolumeReading? {
    val folders = LocalVolumeFolders.read(context, selected) ?: return null
    val measured = LocalAllocatedFolderProbe.measureRoots(folders.roots, checkCurrent = checkCurrent)
    val free = LocalVolumeSpace.read(selected)?.available
    if (folders != LocalVolumeFolders.read(context, selected)) return null
    val store = LocalCapPreferenceStore(context)
    val (cap, percent) = store.volumeLimit(folders.id)
    val used = measured.allocatedBytes.takeIf { measured.complete }
    val assessment = StorageBudgetAdvisor.assess(StorageBudget(folders.id.toString(), cap, used, free))
    checkCurrent()
    val notice = used?.let { store.observeVolume(folders.id, cap, it, free) }
    val report = buildList {
        add(tr("local_volume_limit.download_folders_on_this_volume", "Download folders on this volume"))
        folders.roots.forEach { add(it.path) }
        add(if (cap == null) tr("local_volume_limit.no_volume_warning_limit", "No volume warning limit") else tr("local_volume_limit.volume_warning_limit_bytes",
            "Volume warning limit · {cap} bytes",
            cap))
        add(free?.let { tr("local_volume_limit.available_bytes", "Available · {value} bytes", it) } ?: tr("local_volume_limit.available_space_unknown", "Available space unknown"))
        if (used == null) add(tr("local_volume_limit.incomplete_scan_combined_usage_and_remaining_limit",
            "Incomplete scan. Combined usage and remaining limit unknown."))
        else {
            add(tr("local_volume_limit.allocated_bytes_across_files",
                "Allocated · {used} bytes across {uniqueInodes} files",
                used, measured.uniqueInodes))
            measured.logicalBytes?.let { add(tr("local_volume_limit.logical_size_bytes", "Logical size · {value} bytes", it)) }
            assessment.remainingWithinCapBytes?.let { add(tr("local_volume_limit.remaining_within_limit_bytes",
                "Remaining within limit · {value} bytes",
                it)) }
            assessment.estimatedHeadroomBytes?.let { add(tr("local_volume_limit.estimated_headroom_bytes",
                "Estimated headroom · {value} bytes",
                it)) }
        }
        LocalCapInput.warningStatus(cap, used, percent)?.let { add(it) }
        val warning = assessment.warning
        when (warning) {
            StorageWarning.SEVENTY, StorageWarning.EIGHTY_FIVE, StorageWarning.NINETY_FIVE ->
                add(tr("local_volume_limit.at_least_of_the_volume_limit_used",
                    "At least {thresholdPercent}% of the volume limit used",
                    warning.thresholdPercent))
            StorageWarning.OVER_CAP -> add(tr("local_volume_limit.volume_limit_reached", "Volume limit reached"))
            else -> Unit
        }
        if (notice != null) add(tr("local_volume_limit.new_warning_level_reached", "New warning level reached"))
        add(tr("local_volume_limit.outside_this_limit", "Outside this limit"))
        separateStorage(context).forEach { (label, root) ->
            val reading = LocalAllocatedFolderProbe.measureRoots(listOf(root), checkCurrent = checkCurrent)
            add("$label · " + (reading.allocatedBytes?.takeIf { reading.complete }?.let { tr("common.bytes", "{value} bytes", it) }
                ?: if (root.isDirectory) "unknown" else tr("local_volume_limit.none_found", "none found")))
        }
    }.joinToString("\n")
    return VolumeReading(folders, cap, percent, report)
}

@Composable
internal fun LocalVolumeLimit(selected: File, refresh: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val touch = Modifier.heightIn(min = 48.dp)
    var request by remember(selected, refresh) { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    OutlinedButton({ request++ }, touch, enabled = !saving) {
        Text(if (request == 0) tr("local_volume_limit.review_combined_volume_limit", "Review combined volume limit") else tr("local_volume_limit.refresh_combined_volume_usage",
            "Refresh combined volume usage"))
    }
    if (request == 0) return
    Text(tr("local_volume_limit.counts_allocated_blocks_in_the_listed_download",
        "Counts allocated blocks in the listed download folders only. Shared files count once by device and inode. Other storage, " +
        "including caches and separate exports, is listed separately and stays outside the limit. Nothing is deleted. Downloads are " +
        "paused for a limit only when that is on in Low storage."))
    var result by remember(request) { mutableStateOf<VolumeReading?>(null) }
    var loading by remember(request) { mutableStateOf(true) }
    LaunchedEffect(request) {
        result = withContext(Dispatchers.IO) {
            try { readVolumeLimit(context, selected) { ensureActive() } } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) { null }
        }
        loading = false
    }
    if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val reading = result
    if (reading == null) {
        Text(if (loading) tr("local_volume_limit.checking_volume", "Checking volume…") else tr("local_volume_limit.could_not_confirm_this_volume_and_its",
            "Could not confirm this volume and its folders."))
        return
    }
    val clipboard = rememberInformationClipboard(reading, sensitive = true) { result === reading && !saving }
    SelectableInformation(clipboard) { Text(reading.report) }
    var draft by remember(reading) { mutableStateOf(reading.cap?.let(LocalCapInput::formatGiB).orEmpty()) }
    OutlinedTextField(draft, { draft = it }, enabled = !saving, singleLine = true,
        label = { Text(tr("local_volume_limit.combined_volume_warning_limit_gib", "Combined volume warning limit (GiB)")) })
    var warning by remember(reading) { mutableStateOf(reading.percent?.toString().orEmpty()) }
    CustomStorageWarning(tr("common.volume", "Volume"), warning, !saving) { warning = it }
    val percent = LocalCapInput.warningPercent(warning)
    fun save(bytes: Long?) {
        if (saving || result !== reading) return
        saving = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        val store = LocalCapPreferenceStore(context)
                        val id = reading.folders.id
                        LocalVolumeFolders.read(context, selected) == reading.folders &&
                            store.replaceVolumeLimit(id,
                                LocalCapPreferenceStore.Limit(reading.cap, reading.percent),
                                LocalCapPreferenceStore.Limit(bytes, percent.takeIf { bytes != null }))
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) { false }
                }
                message = if (!ok) tr("local_volume_limit.could_not_confirm_the_change_review_the",
                    "Could not confirm the change. Review the volume again.")
                    else if (bytes == null) tr("local_volume_limit.volume_limit_cleared", "Volume limit cleared.") else tr("local_volume_limit.volume_limit_saved", "Volume limit saved.")
                request++
            } finally { saving = false }
        }
    }
    val candidate = LocalCapInput.parseGiB(draft)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ candidate?.let { save(it) } }, place, enabled = !saving && candidate != null && (warning.isBlank() || percent != null)) {
            Text(tr("local_volume_limit.save_combined_volume_limit", "Save combined volume limit"))
        }
        if (reading.cap != null) OutlinedButton({ save(null) }, place, enabled = !saving) { Text(tr("local_volume_limit.clear_volume_limit",
            "Clear volume limit")) }
    }
}

@Composable
internal fun CustomStorageWarning(scope: String, value: String, enabled: Boolean, change: (String) -> Unit) {
    val invalid = value.isNotBlank() && LocalCapInput.warningPercent(value) == null
    OutlinedTextField(value, change, enabled = enabled, singleLine = true, isError = invalid,
        label = { Text(tr("local_volume_limit.warning", "{scope} warning (%)", scope)) },
        supportingText = {
            Text(if (invalid) tr("local_volume_limit.enter_a_whole_number_from_1_to",
                "Enter a whole number from 1 to 99 or clear this field.")
                else tr("local_volume_limit.optional_extra_warning_on_review_clear_and",
                    "Optional extra warning on review. Clear and save to keep only the standard warnings."))
        })
}
