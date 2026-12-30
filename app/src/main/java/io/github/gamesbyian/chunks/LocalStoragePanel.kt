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
        Text("Checking local storage folders…")
        return
    }
    val selected = chosen ?: folders.firstOrNull()
    val active = selected?.takeIf { it in folders }
    val label = selected?.label ?: "No existing download folder"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Storage review · $label", fontWeight = FontWeight.SemiBold)
        if (selected != null && active == null) Text("This folder is unavailable. Choose another folder or refresh.")
        if (folders.any { it != selected }) {
            Text("Switch folders to check usage and set separate warnings. This leaves the download destination unchanged.")
            for (folder in folders) if (folder != selected) {
                OutlinedButton(onClick = { chosen = folder }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Review ${folder.label}")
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
                    capMessage = if (bytes == null) "Advisory limit cleared. Existing files are untouched."
                        else "Advisory limit saved on this device. Downloading and sharing continue unchanged."
                } else {
                    capMessage = if (bytes == null) "Could not clear that limit."
                        else "Could not save that limit. Nothing changed."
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
    if (snapshot.status == DeviceSpaceStatus.LOW_WARNING_ACTIVE) ChunksBanner("Low storage space",
        "This device is running low on space. Free some space before adding large downloads.", ChunksTone.PAUSED)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (snapshot.status) {
                DeviceSpaceStatus.LOW_WARNING_ACTIVE -> Unit
                DeviceSpaceStatus.NO_WARNING_DETECTED ->
                    Text("Android isn't reporting low storage right now.", style = MaterialTheme.typography.bodyMedium)
                DeviceSpaceStatus.UNKNOWN ->
                    Text("Couldn't check Android's low-storage warning.")
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Image(painterResource(R.drawable.chunks_ic_folder_yellow), contentDescription = null,
                    modifier = Modifier.size(28.dp))
                Text("Chunks' download folder on this device", style = MaterialTheme.typography.titleSmall)
            }
            Text(if (volume == null) "Selected volume capacity unavailable"
                else "Selected volume · ${Units.bytes(volume.available)} available of ${Units.bytes(volume.total)}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.exactValues { bytes("Available", volume?.available); bytes("Volume", volume?.total) })
            val usage = folderUsage
            when {
                usage == null -> Text("Measuring Chunks' local files…")
                usage.logicalBytes == null -> Text("Couldn't check the size of the Chunks download folder.")
                else -> {
                    Text(Units.bytes(usage.logicalBytes) + " in " + usage.regularFiles +
                        (if (usage.regularFiles == 1) " file" else " files"),
                        style = TransferTitleStyle,
                        modifier = Modifier.exactValues { bytes("Folder size", usage.logicalBytes) })
                    if (!usage.complete) {
                        Text("Some files couldn't be counted, so this total may be incomplete.",
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            Text("Logical sizes inside Chunks' downloads folder, including files left after removing a torrent. " +
                "This is separate from filesystem block allocation and cannot authorize deletion.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = { storageReviewOpen = false; advancedStorageOpen = !advancedStorageOpen },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics {
                        stateDescription = if (advancedStorageOpen) "Expanded" else "Collapsed"
                    }
            ) {
                GlyphLabel(R.drawable.chunks_glyph_settings, if (advancedStorageOpen) "Hide advanced local device storage" else "Advanced local device storage")
            }
            if (advancedStorageOpen) {
            Text("Observed allocated storage", fontWeight = FontWeight.SemiBold)
            val observed = allocationUsage
            when {
                observed == null ->
                    Text("Measuring allocated blocks in Chunks' local download folder…")
                !observed.complete || observed.allocatedBytes == null ->
                    Text("Allocated usage unavailable: the bounded filesystem survey was incomplete. No exact byte total is claimed.",
                        color = MaterialTheme.colorScheme.error)
                else -> {
                    Text(Units.bytes(observed.allocatedBytes) + " of filesystem blocks across " +
                        observed.uniqueInodes + (if (observed.uniqueInodes == 1) " unique file" else " unique files"),
                        modifier = Modifier.exactValues { bytes("Allocated", observed.allocatedBytes) })
                    if (observed.externalHardlinkPossible)
                        Text("Some files may have hardlinks outside this folder. Their blocks may remain allocated if these paths are removed.",
                            color = MaterialTheme.colorScheme.error)
                }
            }
            Text("Read-only POSIX block observation, not guaranteed space freed by cleanup. Hardlinks, reflinks, compression and concurrent writes limit accuracy. Never delete torrent data based on this estimate.",
                style = MaterialTheme.typography.bodySmall)
            Text("Optional download-folder limit", fontWeight = FontWeight.SemiBold)
            Text("Set a logical-size warning for $label. It won't pause downloads, prevent writes or remove files.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = capDraft,
                onValueChange = { capDraft = it; capMessage = null },
                label = { Text("Advisory limit (GiB)") },
                enabled = !savingLimit,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("local-advisory-cap-input")
            )
            CustomStorageWarning("Folder", warningDraft, !savingLimit) { warningDraft = it; capMessage = null }
            val percent = LocalCapInput.warningPercent(warningDraft)
            val capCandidate = LocalCapInput.parseGiB(capDraft)
            OutlinedButton(
                onClick = { capCandidate?.let { saveLimit(it, percent) } },
                enabled = !savingLimit && capCandidate != null && downloadRoot != null && (warningDraft.isBlank() || percent != null),
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Save advisory limit") }
            if (savedCap != null) {
                OutlinedButton(
                    onClick = { saveLimit(null, null) },
                    enabled = !savingLimit,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Clear advisory limit") }
            }
            }
            // The OS sample above is filesDir (internal); app Downloads may be on
            // another mount. Never combine those free bytes with this limit.
            val assessment = LocalCapInput.assessment(savedCap, folderUsage, volume?.available)
            val currentCap = savedCap
            if (currentCap != null) {
                Text("Current advisory limit: " + Units.bytes(currentCap),
                    modifier = Modifier.exactValues { bytes("Advisory limit", currentCap) })
                val logical = folderUsage?.takeIf { it.complete }?.logicalBytes
                LocalCapInput.warningStatus(currentCap, logical, savedPercent)?.let { Text(it) }
                val warning = assessment.warning
                when (warning) {
                    StorageWarning.NONE ->
                        Text("The complete logical download-folder survey is below 70% of this advisory limit.")
                    StorageWarning.SEVENTY ->
                        Text("Heads up: download-folder logical sizes reached 70% of the advisory limit.")
                    StorageWarning.EIGHTY_FIVE ->
                        ChunksBanner("Folder limit", "Warning: download-folder logical sizes reached 85% of the advisory limit.",
                            ChunksTone.PAUSED)
                    StorageWarning.NINETY_FIVE ->
                        ChunksBanner("Folder limit", "Warning: download-folder logical sizes reached 95% of the advisory limit.",
                            ChunksTone.PAUSED)
                    StorageWarning.OVER_CAP ->
                        ChunksBanner("Folder limit", "Your download folder has reached its warning limit. Chunks hasn't stopped or deleted anything.",
                            ChunksTone.PAUSED)
                    StorageWarning.UNKNOWN ->
                        Text("Limit status unknown: a full download-folder scan is required. No precise usage percentage is available.")
                }
                if (newNotice != null) {
                    Text("Your download folder has reached a new warning level.",
                        style = MaterialTheme.typography.bodySmall)
                }
                val remaining = assessment.remainingWithinCapBytes
                assessment.estimatedHeadroomBytes?.let {
                    Text("Estimated room within both the folder limit and available volume space · " + Units.bytes(it),
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { bytes("Room", it) })
                }
                if (remaining != null)
                    Text(Units.bytes(remaining) + " logical headroom within the advisory limit. This is not free disk allocation.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { bytes("Headroom", remaining) })
            }
            if (capMessage != null)
                Text(requireNotNull(capMessage), style = MaterialTheme.typography.bodySmall)
            Text("These limits are warnings only. Chunks won't stop downloads or delete files. Remote storage is shown only when the remote client reports it.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                storageReviewOpen = false
                capacity = null
                folderUsage = null
                allocationUsage = null
                refresh()
            },
                modifier = Modifier.heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh local space")
            }
            BackHandler(storageReviewOpen) { storageReviewOpen = false }
            if (storageReviewOpen) {
                val observedSpace = snapshot
                val observedFolder = folderUsage
                val expanded = advancedStorageOpen
                val observedAllocation = allocationUsage.takeIf { expanded }
                val advisoryBytes = savedCap
                val report = storageReadingReport(observedSpace, volume, observedFolder, observedAllocation, expanded,
                    advisoryBytes, assessment.remainingWithinCapBytes) + "\nStorage folder · $label"
                val clipboard = rememberInformationClipboard(report, sensitive = true) {
                    storageReviewOpen && capacity?.second === volume && snapshot === observedSpace && folderUsage === observedFolder &&
                        advancedStorageOpen == expanded && (!expanded || allocationUsage === observedAllocation) &&
                        savedCap == advisoryBytes
                }
                SelectableInformation(clipboard) { Text(report) }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) {
                        Text("Copy exact storage readings")
                    }
                    OutlinedButton(onClick = { storageReviewOpen = false }, modifier = place) {
                        Text("Done reviewing storage readings")
                    }
                }
            } else {
                OutlinedButton(onClick = { storageReviewOpen = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    GlyphLabel(R.drawable.chunks_glyph_scan, "Review exact storage readings")
                }
            }
        }
    }
}

private fun storageReadingReport(
    device: DeviceSpaceSnapshot, volume: LocalVolumeSpace?, folder: LocalFolderInventory?, allocated: LocalAllocatedInventory?,
    showAllocated: Boolean, advisoryBytes: Long?, logicalHeadroom: Long?
): String = buildList {
    add("Local device storage readings")
    val capacity = device.totalBytes
    val available = device.availableBytes
    if (capacity != null && available != null && available in 0..capacity) {
        add("Device app volume capacity · $capacity bytes")
        add("Device app volume available · $available bytes")
    } else add("Device app volume capacity unavailable")
    if (volume != null) {
        add("Selected volume capacity · ${volume.total} bytes")
        add("Selected volume available · ${volume.available} bytes")
    } else add("Selected volume capacity unavailable")
    add(when (device.status) {
        DeviceSpaceStatus.LOW_WARNING_ACTIVE -> "Android low storage warning · Active"
        DeviceSpaceStatus.NO_WARNING_DETECTED -> "Android low storage warning · None reported"
        DeviceSpaceStatus.UNKNOWN -> "Android low storage warning · Unavailable"
    })
    if (folder?.complete == true && folder.logicalBytes != null) {
        add("Chunks download-folder logical bytes · ${folder.logicalBytes} bytes")
        add("Counted regular files · ${folder.regularFiles}")
    } else add("Complete Chunks download-folder size unavailable")
    if (showAllocated) {
        if (allocated?.complete == true && allocated.allocatedBytes != null) {
            add("Observed Chunks download-folder allocation · ${allocated.allocatedBytes} bytes")
            add("Unique files in the block survey · ${allocated.uniqueInodes}")
            if (allocated.externalHardlinkPossible) add("Links outside the surveyed folder are possible")
        } else add("Complete Chunks download-folder block survey unavailable")
    }
    advisoryBytes?.let { add("Current download-folder advisory limit · $it bytes") }
    logicalHeadroom?.let { add("Logical headroom within the advisory limit · $it bytes") }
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
                    Text("Local device storage", style = MaterialTheme.typography.titleLarge)
                    // Numeric values stay in the readable sans at 200% (UX visual-language target).
                    if (total != null && free != null) Text(Units.bytes(free) + " free of " + Units.bytes(total),
                        modifier = Modifier.exactValues { bytes("Free", free); bytes("Total", total); bytes("Occupied", total - free) },
                        style = MaterialTheme.typography.titleSmall)
                }
            }
            if (total == null || free == null) Text("Couldn't check this device's storage capacity.")
            else if (occupied != null) {
                StorageCapacityBar(occupied, Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StorageLegend(ColourRole.STORAGE_USED.color, "Occupied", Units.bytes(total - free))
                    StorageLegend(ColourRole.STORAGE_FREE.color, "Free", Units.bytes(free))
                }
            }
            Text("Space used or reserved by this device, including other apps. This isn't just Chunks downloads, " +
                "and the selected folder may be on a different volume.", style = MaterialTheme.typography.bodySmall)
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
