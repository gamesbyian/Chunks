package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.StatFs
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.DeviceSpaceSnapshot
import io.github.gamesbyian.chunks.model.DeviceSpaceStatus
import io.github.gamesbyian.chunks.model.LocalFolderInventory
import io.github.gamesbyian.chunks.model.LocalCapInput
import io.github.gamesbyian.chunks.model.StorageWarning
import io.github.gamesbyian.chunks.model.LocalFolderInventoryProbe
import io.github.gamesbyian.chunks.model.Units
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** No permissions, background scans, invented torrent usage or filesystem writes. */
internal object DeviceSpaceProbe {
    fun read(context: Context): DeviceSpaceSnapshot = try {
        val root = context.applicationContext.filesDir
        val fs = StatFs(root.absolutePath)
        val total = fs.totalBytes.takeIf { it > 0 }
        val available = fs.availableBytes.takeIf { it >= 0 }
        // A sticky ACTION_DEVICE_STORAGE_LOW is a public signal of an
        // active OS alert. Android's numeric low-space threshold is NOT a
        // public app API, so never synthesize one from storage capacity.
        val alert: Boolean? = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_DEVICE_STORAGE_LOW)) != null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        DeviceSpaceSnapshot(total, available, alert)
    } catch (_: Exception) {
        DeviceSpaceSnapshot(null, null, null)
    }
}

internal data class LocalVolumeSpace(val total: Long, val available: Long) {
    companion object {
        fun read(root: File?, measure: (File) -> LocalVolumeSpace = {
            val fs = StatFs(it.absolutePath)
            LocalVolumeSpace(fs.totalBytes, fs.availableBytes)
        }): LocalVolumeSpace? {
            if (root == null || !root.isAbsolute || root.toPath().normalize() != root.toPath()) return null
            fun directoryKey() = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS).takeIf { it.isDirectory }?.fileKey()
            return try {
                val before = directoryKey() ?: return null
                measure(root).takeIf { it.total > 0 && it.available in 0..it.total && before == directoryKey() }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
    }
}

@Composable
internal fun LocalStoragePanel(
    readSpace: ((Context) -> DeviceSpaceSnapshot)? = null,
    readFolder: ((Context) -> LocalFolderInventory)? = null,
    readAllocated: ((Context) -> LocalAllocatedInventory)? = null,
    readVolume: ((File) -> LocalVolumeSpace)? = null
) {
    val context = LocalContext.current
    var choices by remember(context) { mutableStateOf<List<LocalDownloadPlaces.StorageFolder>?>(null) }
    var chosen by remember(context) { mutableStateOf<LocalDownloadPlaces.StorageFolder?>(null) }
    var refresh by remember(context) { mutableStateOf(0) }
    LaunchedEffect(context, refresh) {
        choices = withContext(Dispatchers.IO) { LocalDownloadPlaces.storageFolders(context) }
    }
    val folders = choices
    if (folders == null) {
        Text(tr("local_storage_panel.checking_local_storage_folders", "Checking local storage folders…"))
        return
    }
    val selected = chosen ?: folders.firstOrNull()
    val active = selected?.takeIf { it in folders }
    val label = selected?.label ?: tr("local_storage_panel.no_existing_download_folder", "No existing download folder")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("local_storage_panel.storage_review", "Storage review · {label}", label), fontWeight = FontWeight.SemiBold)
        if (selected != null && active == null) Text(tr("local_storage_panel.this_folder_is_unavailable_choose_another_folder",
            "This folder is unavailable. Choose another folder or refresh."))
        if (folders.any { it != selected }) {
            Text(tr("local_storage_panel.switch_folders_to_check_usage_and_set",
                "Switch folders to check usage and set separate warnings. This leaves the download destination unchanged."))
            for (folder in folders) if (folder != selected) {
                OutlinedButton(onClick = { chosen = folder }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("local_storage_panel.review", "Review {folderLabel}", folder.label))
                }
            }
        }
        androidx.compose.runtime.key(context, active) {
            LocalStorageReadings(active?.root, label, refresh, readSpace, readFolder, readAllocated, readVolume) {
                chosen = selected
                refresh++
            }
            if (active != null) LocalVolumeLimit(active.root, refresh)
        }
        LocalSpaceFinderPanel()
        LocalUnfinishedCopiesPanel()
    }
}

@Composable
private fun LocalStorageReadings(
    downloadRoot: java.io.File?, label: String, revision: Int,
    readSpace: ((Context) -> DeviceSpaceSnapshot)?,
    readFolder: ((Context) -> LocalFolderInventory)?,
    readAllocated: ((Context) -> LocalAllocatedInventory)?,
    readVolume: ((File) -> LocalVolumeSpace)?,
    refresh: () -> Unit
) {
    val context = LocalContext.current
    var capacity by remember { mutableStateOf<Pair<DeviceSpaceSnapshot, LocalVolumeSpace?>?>(null) }
    var store by remember { mutableStateOf<LocalCapPreferenceStore?>(null) }
    var savedLimit by remember { mutableStateOf(LocalCapPreferenceStore.Limit(null, null)) }
    var savingLimit by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(context, readSpace, readVolume, revision) {
        if (store == null) {
            val initial = withContext(Dispatchers.IO) {
                val caps = LocalCapPreferenceStore(context)
                caps to caps.folderLimit(downloadRoot)
            }
            store = initial.first
            savedLimit = initial.second
        }
        capacity = withContext(Dispatchers.IO) {
            val internal = readSpace?.invoke(context) ?: DeviceSpaceProbe.read(context)
            internal to if (readVolume == null) LocalVolumeSpace.read(downloadRoot)
                else LocalVolumeSpace.read(downloadRoot, readVolume)
        }
    }
    val capStore = store ?: return
    val (savedCap, savedPercent) = savedLimit
    val (snapshot, volume) = capacity ?: return
    var capDraft by remember(context, downloadRoot) {
        mutableStateOf(savedCap?.let(LocalCapInput::formatGiB) ?: "")
    }
    var warningDraft by remember(context, downloadRoot) { mutableStateOf(savedPercent?.toString().orEmpty()) }
    var capMessage by remember(context, downloadRoot) { mutableStateOf<String?>(null) }
    var advancedStorageOpen by rememberSaveable { mutableStateOf(false) }
    var storageReviewOpen by remember { mutableStateOf(false) }
    var newNotice by remember(context, downloadRoot) { mutableStateOf<StorageWarning?>(null) }
    var folderUsage by remember(context, readFolder) { mutableStateOf<LocalFolderInventory?>(null) }
    var allocationUsage by remember(context, readAllocated, revision, advancedStorageOpen) {
        mutableStateOf<LocalAllocatedInventory?>(null)
    }
    fun saveLimit(bytes: Long?, warningPercent: Int?) {
        if (savingLimit) return
        val expected = savedLimit
        val target = LocalCapPreferenceStore.Limit(bytes, warningPercent)
        savingLimit = true
        scope.launch {
            try {
                val (saved, observed) = withContext(Dispatchers.IO) {
                    val committed = capStore.replaceFolderLimit(downloadRoot, expected, target)
                    committed to if (committed) target else capStore.folderLimit(downloadRoot)
                }
                savedLimit = observed
                if (saved) {
                    storageReviewOpen = false
                    if (bytes == null) {
                        capDraft = ""
                        warningDraft = ""
                        newNotice = null
                    }
                    capMessage = if (bytes == null) tr("local_storage_panel.advisory_limit_cleared_existing_files_are_untouched",
                        "Advisory limit cleared. Existing files are untouched.")
                        else tr("local_storage_panel.advisory_limit_saved_on_this_device_downloading",
                            "Advisory limit saved on this device. Downloading and sharing continue unchanged.")
                } else {
                    capMessage = if (bytes == null) tr("local_storage_panel.could_not_clear_that_limit", "Could not clear that limit.")
                        else tr("local_storage_panel.could_not_save_that_limit_nothing_changed",
                            "Could not save that limit. Nothing changed.")
                }
            } finally { savingLimit = false }
        }
    }
    suspend fun surveyAllocation() = withContext(Dispatchers.IO) {
        try {
            readAllocated?.invoke(context) ?: LocalAllocatedFolderProbe.measure(downloadRoot) { ensureActive() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            LocalAllocatedInventory(null, null, 0, 0, false, false)
        }
    }
    suspend fun surveyFolder() = withContext(Dispatchers.IO) {
        try {
            readFolder?.invoke(context)
                ?: LocalFolderInventoryProbe.measure(downloadRoot) { ensureActive() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            LocalFolderInventory(null, 0, false)
        }
    }
    LaunchedEffect(context, readFolder, revision) { folderUsage = surveyFolder() }
    LaunchedEffect(context, readAllocated, revision, advancedStorageOpen) {
        if (advancedStorageOpen) allocationUsage = surveyAllocation()
    }
    // Record a threshold crossing only after a complete, bounded observation.
    // Never mutate preferences during Compose rendering or show a precise
    // quota status for a partial/unknown logical file inventory.
    LaunchedEffect(downloadRoot, savedCap, folderUsage) {
        val usage = folderUsage
        val limit = savedCap
        newNotice = if (usage?.complete == true && usage.logicalBytes != null)
            withContext(Dispatchers.IO) { capStore.observe(downloadRoot, limit, usage.logicalBytes, null) }
        else null
    }

    val total = snapshot.totalBytes
    val free = snapshot.availableBytes
    StorageOverviewCard(total, free, snapshot.occupiedFraction)
    if (snapshot.status == DeviceSpaceStatus.LOW_WARNING_ACTIVE) ChunksBanner(tr("local_storage_panel.low_storage_space",
        "Low storage space"),
        tr("local_storage_panel.this_device_is_running_low_on_space",
            "This device is running low on space. Free some space before adding large downloads."), ChunksTone.PAUSED)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (snapshot.status) {
                DeviceSpaceStatus.LOW_WARNING_ACTIVE -> Unit
                DeviceSpaceStatus.NO_WARNING_DETECTED ->
                    Text(tr("local_storage_panel.android_isnt_reporting_low_storage_right_now",
                        "Android isn't reporting low storage right now."), style = MaterialTheme.typography.bodyMedium)
                DeviceSpaceStatus.UNKNOWN ->
                    Text(tr("local_storage_panel.couldnt_check_androids_low_storage_warning",
                        "Couldn't check Android's low-storage warning."))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Image(painterResource(R.drawable.chunks_ic_folder_yellow), contentDescription = null,
                    modifier = Modifier.size(28.dp))
                Text(tr("local_storage_panel.chunks_download_folder_on_this_device", "Chunks' download folder on this device"), style = MaterialTheme.typography.titleSmall)
            }
            Text(if (volume == null) tr("local_storage_panel.selected_volume_capacity_unavailable", "Selected volume capacity unavailable")
                else tr("local_storage_panel.selected_volume_available_of",
                    "Selected volume · {available} available of {total}",
                    Units.bytes(volume.available), Units.bytes(volume.total)),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.exactValues { bytes(tr("common.available", "Available"), volume?.available); bytes(tr("common.volume", "Volume"), volume?.total) })
            val usage = folderUsage
            when {
                usage == null -> Text(tr("local_storage_panel.measuring_chunks_local_files", "Measuring Chunks' local files…"))
                usage.logicalBytes == null -> Text(tr("local_storage_panel.couldnt_check_the_size_of_the_chunks",
                    "Couldn't check the size of the Chunks download folder."))
                else -> {
                    Text(tr("local_storage_panel.in_file",
                        "{logicalBytes} in {regularFiles}{regularFiles, plural, one { file} other { files}}",
                        Units.bytes(usage.logicalBytes), usage.regularFiles),
                        style = TransferTitleStyle,
                        modifier = Modifier.exactValues { bytes(tr("local_storage_panel.folder_size", "Folder size"), usage.logicalBytes) })
                    if (!usage.complete) {
                        Text(tr("local_storage_panel.some_files_couldnt_be_counted_so_this",
                            "Some files couldn't be counted, so this total may be incomplete."),
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            Text(tr("local_storage_panel.logical_sizes_inside_chunks_downloads_folder_including",
                "Logical sizes inside Chunks' downloads folder, including files left after removing a torrent. This is separate from " +
                "filesystem block allocation and cannot authorize deletion."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = { storageReviewOpen = false; advancedStorageOpen = !advancedStorageOpen },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics {
                        stateDescription = if (advancedStorageOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                    }
            ) {
                GlyphLabel(R.drawable.chunks_glyph_settings, if (advancedStorageOpen) tr("local_storage_panel.hide_advanced_local_device_storage",
                    "Hide advanced local device storage") else tr("local_storage_panel.advanced_local_device_storage",
                    "Advanced local device storage"))
            }
            if (advancedStorageOpen) {
            Text(tr("local_storage_panel.observed_allocated_storage", "Observed allocated storage"), fontWeight = FontWeight.SemiBold)
            val observed = allocationUsage
            when {
                observed == null ->
                    Text(tr("local_storage_panel.measuring_allocated_blocks_in_chunks_local_download",
                        "Measuring allocated blocks in Chunks' local download folder…"))
                !observed.complete || observed.allocatedBytes == null ->
                    Text(tr("local_storage_panel.allocated_usage_unavailable_the_bounded_filesystem_surve",
                        "Allocated usage unavailable: the bounded filesystem survey was incomplete. No exact byte total is claimed."),
                        color = MaterialTheme.colorScheme.error)
                else -> {
                    Text(tr("local_storage_panel.of_filesystem_blocks_across_unique_file",
                        "{allocatedBytes} of filesystem blocks across {uniqueInodes}{uniqueInodes, plural, one { unique file} other { " +
                        "unique files}}",
                        Units.bytes(observed.allocatedBytes), observed.uniqueInodes),
                        modifier = Modifier.exactValues { bytes(tr("local_storage_panel.allocated", "Allocated"), observed.allocatedBytes) })
                    if (observed.externalHardlinkPossible)
                        Text(tr("local_storage_panel.some_files_may_have_hardlinks_outside_this",
                            "Some files may have hardlinks outside this folder. Their blocks may remain allocated if these paths are " +
                            "removed."),
                            color = MaterialTheme.colorScheme.error)
                }
            }
            Text(tr("local_storage_panel.read_only_posix_block_observation_not_guaranteed",
                "Read-only POSIX block observation, not guaranteed space freed by cleanup. Hardlinks, reflinks, compression and " +
                "concurrent writes limit accuracy. Never delete torrent data based on this estimate."),
                style = MaterialTheme.typography.bodySmall)
            Text(tr("local_storage_panel.optional_download_folder_limit", "Optional download-folder limit"), fontWeight = FontWeight.SemiBold)
            Text(tr("local_storage_panel.set_a_logical_size_warning_for_it",
                "Set a logical-size warning for {label}. It won't pause downloads, prevent writes or remove files.",
                label),
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = capDraft,
                onValueChange = { capDraft = it; capMessage = null },
                label = { Text(tr("local_storage_panel.advisory_limit_gib", "Advisory limit (GiB)")) },
                enabled = !savingLimit,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("local-advisory-cap-input")
            )
            CustomStorageWarning(tr("common.folder", "Folder"), warningDraft, !savingLimit) { warningDraft = it; capMessage = null }
            val percent = LocalCapInput.warningPercent(warningDraft)
            val capCandidate = LocalCapInput.parseGiB(capDraft)
            OutlinedButton(
                onClick = { capCandidate?.let { saveLimit(it, percent) } },
                enabled = !savingLimit && capCandidate != null && downloadRoot != null && (warningDraft.isBlank() || percent != null),
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text(tr("local_storage_panel.save_advisory_limit", "Save advisory limit")) }
            if (savedCap != null) {
                OutlinedButton(
                    onClick = { saveLimit(null, null) },
                    enabled = !savingLimit,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text(tr("local_storage_panel.clear_advisory_limit", "Clear advisory limit")) }
            }
            }
            // The OS sample above is filesDir (internal); app Downloads may be on
            // another mount. Never combine those free bytes with this limit.
            val assessment = LocalCapInput.assessment(savedCap, folderUsage, volume?.available)
            val currentCap = savedCap
            if (currentCap != null) {
                Text(tr("local_storage_panel.current_advisory_limit", "Current advisory limit: {currentCap}", Units.bytes(currentCap)),
                    modifier = Modifier.exactValues { bytes(tr("local_storage_panel.advisory_limit", "Advisory limit"), currentCap) })
                val logical = folderUsage?.takeIf { it.complete }?.logicalBytes
                LocalCapInput.warningStatus(currentCap, logical, savedPercent)?.let { Text(it) }
                val warning = assessment.warning
                when (warning) {
                    StorageWarning.NONE ->
                        Text(tr("local_storage_panel.the_complete_logical_download_folder_survey_is",
                            "The complete logical download-folder survey is below {thresholdPercent}% of this advisory limit.",
                            StorageWarning.SEVENTY.thresholdPercent))
                    StorageWarning.SEVENTY ->
                        Text(tr("local_storage_panel.heads_up_download_folder_logical_sizes_reached",
                            "Heads up: download-folder logical sizes reached {thresholdPercent}% of the advisory limit.",
                            warning.thresholdPercent))
                    StorageWarning.EIGHTY_FIVE, StorageWarning.NINETY_FIVE ->
                        ChunksBanner(tr("local_storage_panel.folder_limit", "Folder limit"), tr("local_storage_panel.warning_download_folder_logical_sizes_reached_of",
                            "Warning: download-folder logical sizes reached {thresholdPercent}% of the advisory limit.",
                            warning.thresholdPercent),
                            ChunksTone.PAUSED)
                    StorageWarning.OVER_CAP ->
                        ChunksBanner(tr("local_storage_panel.folder_limit", "Folder limit"), tr("local_storage_panel.your_download_folder_has_reached_its_warning",
                            "Your download folder has reached its warning limit. Chunks hasn't stopped or deleted anything."),
                            ChunksTone.PAUSED)
                    StorageWarning.UNKNOWN ->
                        Text(tr("local_storage_panel.limit_status_unknown_a_full_download_folder",
                            "Limit status unknown: a full download-folder scan is required. No precise usage percentage is available."))
                }
                if (newNotice != null) {
                    Text(tr("local_storage_panel.your_download_folder_has_reached_a_new",
                        "Your download folder has reached a new warning level."),
                        style = MaterialTheme.typography.bodySmall)
                }
                val remaining = assessment.remainingWithinCapBytes
                assessment.estimatedHeadroomBytes?.let {
                    Text(tr("local_storage_panel.estimated_room_within_both_the_folder_limit",
                        "Estimated room within both the folder limit and available volume space · {value}",
                        Units.bytes(it)),
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { bytes(tr("local_storage_panel.room",
                            "Room"), it) })
                }
                if (remaining != null)
                    Text(tr("local_storage_panel.logical_headroom_within_the_advisory_limit_this",
                        "{remaining} logical headroom within the advisory limit. This is not free disk allocation.",
                        Units.bytes(remaining)),
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { bytes(tr("local_storage_panel.headroom",
                            "Headroom"), remaining) })
            }
            if (capMessage != null)
                Text(requireNotNull(capMessage), style = MaterialTheme.typography.bodySmall)
            Text(tr("local_storage_panel.these_limits_are_warnings_only_chunks_wont",
                "These limits are warnings only. Chunks won't stop downloads or delete files. Remote storage is shown only when the " +
                "remote client reports it."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                storageReviewOpen = false
                // The last capacity stays until the new one: without it the panel, its open section and typed limit go away.
                folderUsage = null
                allocationUsage = null
                refresh()
            },
                modifier = Modifier.heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_storage_panel.refresh_local_space", "Refresh local space"))
            }
            BackHandler(storageReviewOpen) { storageReviewOpen = false }
            if (storageReviewOpen) {
                val observedSpace = snapshot
                val observedFolder = folderUsage
                val expanded = advancedStorageOpen
                val observedAllocation = allocationUsage.takeIf { expanded }
                val advisoryBytes = savedCap
                val report = tr("local_storage_panel.storage_folder",
                    "{storageReadingReport}\nStorage folder · {label}",
                    storageReadingReport(observedSpace, volume, observedFolder, observedAllocation, expanded,
                    advisoryBytes, assessment.remainingWithinCapBytes), label)
                val clipboard = rememberInformationClipboard(report, sensitive = true) {
                    storageReviewOpen && capacity?.second === volume && snapshot === observedSpace && folderUsage === observedFolder &&
                        advancedStorageOpen == expanded && (!expanded || allocationUsage === observedAllocation) &&
                        savedCap == advisoryBytes
                }
                SelectableInformation(clipboard) { Text(report) }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) {
                        Text(tr("local_storage_panel.copy_exact_storage_readings", "Copy exact storage readings"))
                    }
                    OutlinedButton(onClick = { storageReviewOpen = false }, modifier = place) {
                        Text(tr("local_storage_panel.done_reviewing_storage_readings", "Done reviewing storage readings"))
                    }
                }
            } else {
                OutlinedButton(onClick = { storageReviewOpen = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    GlyphLabel(R.drawable.chunks_glyph_scan, tr("local_storage_panel.review_exact_storage_readings",
                        "Review exact storage readings"))
                }
            }
        }
    }
}

private fun storageReadingReport(
    device: DeviceSpaceSnapshot, volume: LocalVolumeSpace?, folder: LocalFolderInventory?, allocated: LocalAllocatedInventory?,
    showAllocated: Boolean, advisoryBytes: Long?, logicalHeadroom: Long?
): String = buildList {
    add(tr("local_storage_panel.local_device_storage_readings", "Local device storage readings"))
    val capacity = device.totalBytes
    val available = device.availableBytes
    if (capacity != null && available != null && available in 0..capacity) {
        add(tr("local_storage_panel.device_app_volume_capacity_bytes", "Device app volume capacity · {capacity} bytes", capacity))
        add(tr("local_storage_panel.device_app_volume_available_bytes", "Device app volume available · {available} bytes", available))
    } else add(tr("local_storage_panel.device_app_volume_capacity_unavailable", "Device app volume capacity unavailable"))
    if (volume != null) {
        add(tr("local_storage_panel.selected_volume_capacity_bytes", "Selected volume capacity · {total} bytes", volume.total))
        add(tr("local_storage_panel.selected_volume_available_bytes", "Selected volume available · {available} bytes", volume.available))
    } else add(tr("local_storage_panel.selected_volume_capacity_unavailable", "Selected volume capacity unavailable"))
    add(when (device.status) {
        DeviceSpaceStatus.LOW_WARNING_ACTIVE -> tr("local_storage_panel.android_low_storage_warning_active",
            "Android low storage warning · Active")
        DeviceSpaceStatus.NO_WARNING_DETECTED -> tr("local_storage_panel.android_low_storage_warning_none_reported",
            "Android low storage warning · None reported")
        DeviceSpaceStatus.UNKNOWN -> tr("local_storage_panel.android_low_storage_warning_unavailable",
            "Android low storage warning · Unavailable")
    })
    if (folder?.complete == true && folder.logicalBytes != null) {
        add(tr("local_storage_panel.chunks_download_folder_logical_bytes_bytes",
            "Chunks download-folder logical bytes · {logicalBytes} bytes",
            folder.logicalBytes))
        add(tr("local_storage_panel.counted_regular_files", "Counted regular files · {regularFiles}", folder.regularFiles))
    } else add(tr("local_storage_panel.complete_chunks_download_folder_size_unavailable",
        "Complete Chunks download-folder size unavailable"))
    if (showAllocated) {
        if (allocated?.complete == true && allocated.allocatedBytes != null) {
            add(tr("local_storage_panel.observed_chunks_download_folder_allocation_bytes",
                "Observed Chunks download-folder allocation · {allocatedBytes} bytes",
                allocated.allocatedBytes))
            add(tr("local_storage_panel.unique_files_in_the_block_survey",
                "Unique files in the block survey · {uniqueInodes}",
                allocated.uniqueInodes))
            if (allocated.externalHardlinkPossible) add(tr("local_storage_panel.links_outside_the_surveyed_folder_are_possible",
                "Links outside the surveyed folder are possible"))
        } else add(tr("local_storage_panel.complete_chunks_download_folder_block_survey_unavailable",
            "Complete Chunks download-folder block survey unavailable"))
    }
    advisoryBytes?.let { add(tr("local_storage_panel.current_download_folder_advisory_limit_bytes",
        "Current download-folder advisory limit · {value} bytes",
        it)) }
    logicalHeadroom?.let { add(tr("local_storage_panel.logical_headroom_within_the_advisory_limit_bytes",
        "Logical headroom within the advisory limit · {value} bytes",
        it)) }
}.joinToString("\n")

/** The focal card stays bright yellow with dark ink in both themes, like artwork. */
private val StorageInk get() = ChunksDarkPalette

/** Yellow capacity summary: what is free, the real occupied/free split and its legend. No invented categories. */
@Composable
private fun StorageOverviewCard(total: Long?, free: Long?, occupied: Float?) {
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = StorageInk.yellow, contentColor = StorageInk.onAccent)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ChunksGlyph(R.drawable.chunks_glyph_storage, 40.dp)
                Column(Modifier.weight(1f)) {
                    Text(tr("local_storage_panel.local_device_storage", "Local device storage"), style = MaterialTheme.typography.titleLarge)
                    // Numeric values stay in the readable sans at 200% (UX visual-language target).
                    if (total != null && free != null) Text(tr("local_storage_panel.free_of",
                        "{free} free of {total}",
                        Units.bytes(free), Units.bytes(total)),
                        modifier = Modifier.exactValues { bytes(tr("common.free", "Free"), free); bytes(tr("local_storage_panel.total", "Total"), total); bytes(tr("common.occupied",
                            "Occupied"), total - free) },
                        style = MaterialTheme.typography.titleSmall)
                }
            }
            if (total == null || free == null) Text(tr("local_storage_panel.couldnt_check_this_devices_storage_capacity",
                "Couldn't check this device's storage capacity."))
            else if (occupied != null) {
                StorageCapacityBar(occupied, Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StorageLegend(ColourRole.STORAGE_USED.color, tr("common.occupied", "Occupied"), Units.bytes(total - free))
                    StorageLegend(ColourRole.STORAGE_FREE.color, tr("common.free", "Free"), Units.bytes(free))
                }
            }
            Text(tr("local_storage_panel.space_used_or_reserved_by_this_device",
                "Space used or reserved by this device, including other apps. This isn't just Chunks downloads, and the selected " +
                "folder may be on a different volume."), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Two-part volume bar (occupied and free) on the card's ink, in the design sheet's style. */
@Composable
private fun StorageCapacityBar(occupied: Float, modifier: Modifier = Modifier) {
    val value = safeProgressFraction(occupied)
    Row(modifier.semantics(mergeDescendants = true) {
            progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
        }
        .clip(RoundedCornerShape(12.dp)).background(StorageInk.onAccent).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        if (value > 0f) Box(Modifier.weight(value).height(26.dp)
            .clip(RoundedCornerShape(8.dp)).background(ColourRole.STORAGE_USED.color))
        if (value < 1f) Box(Modifier.weight(1f - value).height(26.dp)
            .clip(RoundedCornerShape(8.dp)).background(ColourRole.STORAGE_FREE.color))
    }
}

@Composable
private fun StorageLegend(color: androidx.compose.ui.graphics.Color, label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(14.dp).clip(RoundedCornerShape(5.dp)).background(color)
            .border(2.dp, StorageInk.onAccent, RoundedCornerShape(5.dp)))
        Column {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(value, style = MaterialTheme.typography.bodySmall)
        }
    }
}
