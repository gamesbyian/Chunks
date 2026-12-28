package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun LocalArchiveOptions(headingModifier: Modifier = Modifier, reviewVisible: () -> Boolean = { true }) {
    val app = LocalContext.current.applicationContext
    val settings = remember(app) { LocalArchiveAutomaticSettings(app) }
    var values by remember { mutableStateOf<LocalArchiveAutomaticSettings.Values?>(null) }
    var available by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val visible = reviewVisible()
    LaunchedEffect(visible) { if (!visible) reviewing = false }
    LaunchedEffect(settings) {
        withContext(Dispatchers.IO) { LocalRarAndroidWorker.packaged(app) to settings.read() }.let {
            available = it.first
            values = it.second
        }
    }
    fun save(next: LocalArchiveAutomaticSettings.Values) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                val confirmed = withContext(Dispatchers.IO) { settings.save(next) && settings.read() == next }
                failed = !confirmed
                if (confirmed) values = next
            } finally { saving = false }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Archive extraction on this device", modifier = headingModifier,
            style = MaterialTheme.typography.titleMedium)
        val selected = values ?: return@Column
        val packaged = available ?: return@Column
        val editable = !saving && !reviewing
        PartBackHandler(reviewing && visible) { reviewing = false }
        ArchiveSwitch("Auto-extract archives", selected.enabled, editable, R.drawable.chunks_glyph_archive) { save(selected.copy(enabled = it)) }
        ArchiveSwitch("Extract completed archives before torrent finishes", selected.enabled && selected.early,
            editable && selected.enabled) { save(selected.copy(early = it)) }
        ArchiveSwitch("Also extract ZIPs inside other archives", selected.enabled && selected.nested,
            editable && selected.enabled) { save(selected.copy(nested = it)) }
        ArchiveSwitch("Also extract RAR and 7z archives inside other archives", selected.enabled && selected.nestedSets,
            editable && selected.enabled) { save(selected.copy(nestedSets = it)) }
        Text((if (packaged) "" else "This build does not include the Local RAR worker; ZIP and 7z still work. ") +
            "Approve automatic extraction in a Local transfer’s RAR, ZIP or 7z review, or with a rule below. " +
            "It pauses when Local privacy locking is enabled. Output goes to Downloads/Chunks Exports.",
            style = MaterialTheme.typography.bodySmall)
        if (visible && !reviewing) {
            LocalArchiveRules(settings, reviewVisible)
            RevokeArchiveApprovals(settings, reviewVisible)
        }
        if (failed) Text("Could not confirm the archive settings.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (reviewing) {
            val report = archiveTimingReport(selected, packaged)
            val clipboard = rememberInformationClipboard(report, sensitive = true) {
                reviewVisible() && reviewing && !saving && !failed && values == selected && settings.read() == selected
            }
            SelectableInformation(clipboard) { Text(report) }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) {
                    Text("Copy archive timing settings")
                }
                OutlinedButton(onClick = { reviewing = false }, modifier = place) {
                    Text("Done reviewing archive timing")
                }
            }
        } else {
            OutlinedButton(onClick = { reviewing = true }, enabled = !saving && !failed,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Review archive timing settings")
            }
        }
    }
}

@Composable
private fun RevokeArchiveApprovals(settings: LocalArchiveAutomaticSettings, visible: () -> Boolean) {
    var confirm by remember { mutableStateOf(false) }
    var revoked by remember { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()
    PartBackHandler(confirm) { confirm = false }
    if (confirm) {
        Text("Clear automatic extraction approvals for all Local transfers, including hidden transfers, and every saved rule. " +
            "This leaves timing settings and existing outputs in place. Work already publishing may finish.")
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            OutlinedButton(onClick = {
                if (visible() && confirm) {
                    confirm = false
                    revoked = null
                    scope.launch { revoked = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { settings.revokeAll() } }
                }
            }, modifier = cell) { Text("Clear all Local extraction approvals") }
            OutlinedButton(onClick = { confirm = false }, modifier = cell) { Text("Keep approvals") }
        }
    } else {
        OutlinedButton(onClick = { confirm = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Review clearing automatic extraction approvals")
        }
        revoked?.let { cleared -> Text(if (cleared)
            "Previous approvals cleared. Approve transfers again in Details to allow automatic extraction."
            else "Approvals are off now, but saved rules could not be confirmed cleared. Clear them again.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

internal fun archiveTimingReport(saved: LocalArchiveAutomaticSettings.Values, workerAvailable: Boolean): String {
    val timing = when {
        !saved.enabled -> "Off"
        saved.early -> "Before or after the torrent finishes"
        else -> "After the torrent finishes"
    }
    return listOf(
        "Local RAR worker · " + if (workerAvailable) "Available" else "Unavailable",
        "Saved automatic extraction · " + if (saved.enabled) "On" else "Off",
        "Saved early extraction · " + if (saved.early) "On" else "Off",
        "Saved extraction of ZIPs inside other archives · " + if (saved.nested) "On" else "Off",
        "Saved extraction of RAR and 7z inside other archives · " + if (saved.nestedSets) "On" else "Off",
        "Timing for approved transfers · $timing"
    ).joinToString("\n")
}

@Composable
internal fun ArchiveSwitch(label: String, checked: Boolean, enabled: Boolean, @androidx.annotation.DrawableRes icon: Int? = null, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        // Decorative: at large text the label needs the width more.
        icon?.takeIf { androidx.compose.ui.platform.LocalDensity.current.fontScale < 1.5f }
            ?.let { ChunksGlyph(it, 24.dp, ChunksColors.Green) }
        Text(label, Modifier.weight(1f))
        ChunksSwitch(identity = label, checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun LocalArchiveTransferActions(
    review: LocalArchiveInventory.Review, candidate: RarVolumeCandidates.Candidate, engine: () -> LocalDetailsPort?,
    copyOwner: DetailCopyOwner?, encrypted: Boolean
) {
    val app = LocalContext.current.applicationContext
    var available by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(app) { available = withContext(Dispatchers.IO) { LocalRarAndroidWorker.packaged(app) } }
    if (!available) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var manualTask by remember(review, candidate) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var inspecting by remember(review, candidate) { mutableStateOf(false) }
    var choices by remember(review, candidate, encrypted) { mutableStateOf(emptyList<LocalRarMember>()) }
    var password by remember(review, candidate, encrypted) { mutableStateOf("") }
    DisposableEffect(lifecycle, review, candidate, encrypted) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                password = ""
                choices = emptyList()
                manualTask?.let {
                    message = if (inspecting) "Archive review closed. No files were saved."
                        else "Save interrupted. Check Downloads and the extraction receipt before trying again."
                    it.cancel()
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            manualTask?.cancel()
        }
    }
    val valid = (!encrypted || password.isNotEmpty()) && password.length <= 64 && password.all { it.code in 32..126 }
    fun runReview(request: LocalRarDownloadsExtraction.Manual) {
        if (busy || !valid || lifecycle.currentState != Lifecycle.State.RESUMED) return
        val secret = password.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.US_ASCII)
        password = ""
        busy = true
        choices = emptyList()
        message = null
        val task = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                inspecting = request == LocalRarDownloadsExtraction.Manual.Inspect
                manualTask = coroutineContext[kotlinx.coroutines.Job]
                val result = runInterruptible(Dispatchers.IO) {
                    val attempt = secret?.let { LocalRarDownloadsExtraction.Manual.Unlock(request, it) } ?: request
                    engine()?.extractArchive(app, review, candidate, attempt) ?: LocalRarDownloadsExtraction.Outcome.Refused
                }
                message = when (result) {
                    is LocalRarDownloadsExtraction.Outcome.Contents -> {
                        choices = result.files
                        "Verified ${choices.size} archive entries. Nothing was saved."
                    }
                    is LocalRarDownloadsExtraction.Outcome.Published -> "Saved and verified in Downloads/Chunks Exports."
                    is LocalRarDownloadsExtraction.Outcome.PreviouslyPublished -> "This file was already verified in Downloads/Chunks Exports."
                    is LocalRarDownloadsExtraction.Outcome.PublishedAll -> {
                        val count = result.saved + result.previously
                        "Saved and verified $count files in Downloads/Chunks Exports." +
                            (if (result.previously > 0) " ${result.previously} were already saved." else "") +
                            (if (result.unverified > 0) " ${result.unverified} saved earlier no longer verify in Downloads; " +
                                "Chunks does not save them again." else "") +
                            (if (result.wholeArchive && candidate.volumes.size >= 2)
                                " Every file of this archive is extracted, so its volumes can be checked for cleanup." else "")
                    }
                    is LocalRarDownloadsExtraction.Outcome.NeedsAttention -> "An extraction receipt needs review. Chunks kept the original volumes."
                    LocalRarDownloadsExtraction.Outcome.Refused, LocalRarDownloadsExtraction.Outcome.HoldsArchives -> "Could not verify the selection. Check the password, volumes, format and available space."
                }
            } finally {
                busy = false
                manualTask = null
                inspecting = false
            }
        }
        task.invokeOnCompletion { secret?.fill(0) }
    }
    SecurePasswordInput(
        value = password, onValueChange = { password = it }, enabled = !busy,
        label = if (encrypted) "Archive password required" else "Archive password if needed",
        isError = password.isNotEmpty() && !valid,
        modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_ARCHIVE_PASSWORD))
    Text("Use 1–64 printable ASCII characters. Chunks clears the field after each attempt. Enter it again to save a file.")
    Text("Review up to ${LocalArchiveOutputManifest.MAX_MEMBERS} files before saving. Chunks needs free space for about twice the extracted size: a private checked copy and the saved file. Large archives can take several minutes. Original volumes stay available for seeding.",
        style = MaterialTheme.typography.bodySmall)
    if (choices.isEmpty()) {
        OutlinedButton(onClick = { runReview(LocalRarDownloadsExtraction.Manual.Inspect) },
            enabled = !busy && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Review files inside this archive")
        }
    } else {
        Text("Save one file or all supported files to Downloads/Chunks Exports. Chunks checks the entire archive again, drops folders and adds a unique suffix.")
        val supported = choices.filter { OwnedMediaStoreDocumentPublication.zipMemberMime(it.requestedName) != null }
        if (supported.isNotEmpty()) {
            Text("For all supported files")
            ArchiveSpaceReview(candidate.volumes.sumOf { it.file.sizeBytes }, choices.sumOf { it.member.size },
                supported.sumOf { it.member.size })
        }
        if (supported.size >= 2) {
            val label = if (supported.size == choices.size) "Extract all ${choices.size} files"
                else "Extract all supported files · ${supported.size} of ${choices.size}"
            OutlinedButton(onClick = {
                if (supported.all { it in choices }) runReview(LocalRarDownloadsExtraction.Manual.SaveAll(supported))
            }, enabled = !busy && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(label) }
            if (supported.size < choices.size)
                Text("Files that cannot be saved stay in the archive, so its volumes cannot be cleaned up.",
                    style = MaterialTheme.typography.bodySmall)
        }
        val owner = copyOwner?.let { parent ->
            val observed = choices
            DetailCopyOwner(parent.generation to observed) {
                !busy && choices === observed && parent.current() && runCatching {
                    engine()?.status(review.infoHash)?.let {
                        it.verifiedV2Identity == review.full && it.nativeReviewToken == review.nativeToken && it.savePath == review.savePath
                    } == true
                }.getOrDefault(false)
            }
        }
        var shown by remember(review, candidate) { mutableIntStateOf(ARCHIVE_FILES_SHOWN) }
        choices.take(shown).forEachIndexed { index, choice ->
            val file = choice.member
            SelectableDetailText(owner, choice) {
                Text("${index + 1}. ${file.path} · ${file.size} bytes\nSHA-256 ${file.sha256}")
            }
            if (OwnedMediaStoreDocumentPublication.zipMemberMime(choice.requestedName) == null) {
                Text("This file name or type cannot be saved to Downloads.")
                return@forEachIndexed
            }
            if (choice.name != choice.requestedName) {
                Text("Save as ${choice.requestedName} with a unique suffix. Commas become underscores in Downloads.")
            }
            OutlinedButton(onClick = {
                if (choice in choices) runReview(LocalRarDownloadsExtraction.Manual.Save(choice))
            }, enabled = !busy && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Extract now · file ${index + 1} · ${choice.requestedName}")
            }
        }
        MoreArchiveFiles(shown, choices.size) { shown += ARCHIVE_FILES_SHOWN }
        LocalArchivesInside(LocalArchiveRoot.Rar(review, candidate), choices.map { it.member }, !busy, engine)
        OutlinedButton(onClick = { choices = emptyList(); message = null; password = "" },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Close archive file review") }
    }
    manualTask?.takeIf { inspecting }?.let { task ->
        OutlinedButton(onClick = {
            message = "Archive review cancelled. No files were saved."
            task.cancel()
            inspecting = false
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Cancel archive review") }
    }
    if (busy) Text("Checking the archive operation…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    LocalArchiveAutomaticApproval(review.infoHash, review.savePath, review.nativeToken, review.full, engine,
        "Automatic extraction applies only to unencrypted archives. It saves their top-level supported files; files in folders stay for review.",
        supported = !encrypted)
}

@Composable
internal fun LocalArchiveAutomaticObservation(
    inventory: List<LocalTransferStatus>, acceptedAt: Long, stale: Boolean
) {
    val app = LocalContext.current.applicationContext
    val screen = rememberCoroutineScope()
    LaunchedEffect(acceptedAt, stale) {
        if (acceptedAt == 0L || stale) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            LocalEngineHolder.current()?.let { engine ->
                LocalArchiveAutomaticRunner.observe(app, engine, inventory) { screen.isActive }
                LocalFolderDeliveryRunner.observe(app, engine, inventory) { screen.isActive }
            }
        }
    }
}
