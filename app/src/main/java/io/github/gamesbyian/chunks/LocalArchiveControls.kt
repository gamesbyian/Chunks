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
import io.github.gamesbyian.chunks.l10n.tr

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
        Text(tr("local_archive_controls.archive_extraction_on_this_device", "Archive extraction on this device"), modifier = headingModifier,
            style = MaterialTheme.typography.titleMedium)
        val selected = values ?: return@Column
        val packaged = available ?: return@Column
        val editable = !saving && !reviewing
        PartBackHandler(reviewing && visible) { reviewing = false }
        ArchiveSwitch(tr("local_archive_controls.auto_extract_archives", "Auto-extract archives"), selected.enabled, editable, R.drawable.chunks_glyph_archive) { save(selected.copy(enabled = it)) }
        ArchiveSwitch(tr("local_archive_controls.extract_completed_archives_before_torrent_finishes",
            "Extract completed archives before torrent finishes"), selected.enabled && selected.early,
            editable && selected.enabled) { save(selected.copy(early = it)) }
        ArchiveSwitch(tr("local_archive_controls.also_extract_zips_inside_other_archives", "Also extract ZIPs inside other archives"), selected.enabled && selected.nested,
            editable && selected.enabled) { save(selected.copy(nested = it)) }
        ArchiveSwitch(tr("local_archive_controls.also_extract_rar_and_7z_archives_inside",
            "Also extract RAR and 7z archives inside other archives"), selected.enabled && selected.nestedSets,
            editable && selected.enabled) { save(selected.copy(nestedSets = it)) }
        Text((if (packaged) "" else tr("local_archive_controls.this_build_does_not_include_the_local",
            "This build does not include the Local RAR worker; ZIP and 7z still work. ")) +
            tr("local_archive_controls.approve_automatic_extraction_in_a_local_transfers",
                "Approve automatic extraction in a Local transfer’s RAR, ZIP or 7z review, or with a rule below. ") +
            tr("local_archive_controls.it_pauses_when_local_privacy_locking_is",
                "It pauses when Local privacy locking is enabled. Output goes to Downloads/Chunks Exports."),
            style = MaterialTheme.typography.bodySmall)
        if (visible && !reviewing) {
            LocalArchiveRules(settings, reviewVisible)
            RevokeArchiveApprovals(settings, reviewVisible)
        }
        if (failed) Text(tr("local_archive_controls.could_not_confirm_the_archive_settings", "Could not confirm the archive settings."),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (reviewing) {
            val report = archiveTimingReport(selected, packaged)
            val clipboard = rememberInformationClipboard(report, sensitive = true) {
                reviewVisible() && reviewing && !saving && !failed && values == selected && settings.read() == selected
            }
            SelectableInformation(clipboard) { Text(report) }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) {
                    Text(tr("local_archive_controls.copy_archive_timing_settings", "Copy archive timing settings"))
                }
                OutlinedButton(onClick = { reviewing = false }, modifier = place) {
                    Text(tr("local_archive_controls.done_reviewing_archive_timing", "Done reviewing archive timing"))
                }
            }
        } else {
            OutlinedButton(onClick = { reviewing = true }, enabled = !saving && !failed,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("local_archive_controls.review_archive_timing_settings", "Review archive timing settings"))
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
        Text(tr("local_archive_controls.clear_automatic_extraction_approvals_for_all_local",
            "Clear automatic extraction approvals for all Local transfers, including hidden transfers, and every saved rule. This " +
            "leaves timing settings and existing outputs in place. Work already publishing may finish."))
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            OutlinedButton(onClick = {
                if (visible() && confirm) {
                    confirm = false
                    revoked = null
                    scope.launch { revoked = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { settings.revokeAll() } }
                }
            }, modifier = cell) { Text(tr("local_archive_controls.clear_all_local_extraction_approvals",
                "Clear all Local extraction approvals")) }
            OutlinedButton(onClick = { confirm = false }, modifier = cell) { Text(tr("local_archive_controls.keep_approvals",
                "Keep approvals")) }
        }
    } else {
        OutlinedButton(onClick = { confirm = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("local_archive_controls.review_clearing_automatic_extraction_approvals",
                "Review clearing automatic extraction approvals"))
        }
        revoked?.let { cleared -> Text(if (cleared)
            tr("local_archive_controls.previous_approvals_cleared_approve_transfers_again_in",
                "Previous approvals cleared. Approve transfers again in Details to allow automatic extraction.")
            else tr("local_archive_controls.approvals_are_off_now_but_saved_rules",
                "Approvals are off now, but saved rules could not be confirmed cleared. Clear them again."),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

internal fun archiveTimingReport(saved: LocalArchiveAutomaticSettings.Values, workerAvailable: Boolean): String {
    val timing = when {
        !saved.enabled -> tr("common.off", "Off")
        saved.early -> tr("local_archive_controls.before_or_after_the_torrent_finishes", "Before or after the torrent finishes")
        else -> tr("local_archive_controls.after_the_torrent_finishes", "After the torrent finishes")
    }
    return listOf(
        tr("local_archive_controls.local_rar_worker_available",
            "Local RAR worker · {workerAvailable, select, yes {Available} other {Unavailable}}",
            workerAvailable),
        tr("local_archive_controls.saved_automatic_extraction_on",
            "Saved automatic extraction · {enabled, select, yes {On} other {Off}}",
            saved.enabled),
        tr("local_archive_controls.saved_early_extraction_on",
            "Saved early extraction · {early, select, yes {On} other {Off}}",
            saved.early),
        tr("local_archive_controls.saved_extraction_of_zips_inside_other_archives",
            "Saved extraction of ZIPs inside other archives · {nested, select, yes {On} other {Off}}",
            saved.nested),
        tr("local_archive_controls.saved_extraction_of_rar_and_7z_inside",
            "Saved extraction of RAR and 7z inside other archives · {nestedSets, select, yes {On} other {Off}}",
            saved.nestedSets),
        tr("local_archive_controls.timing_for_approved_transfers", "Timing for approved transfers · {timing}", timing)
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
                    message = if (inspecting) tr("local_archive_controls.archive_review_closed_no_files_were_saved",
                        "Archive review closed. No files were saved.")
                        else tr("local_archive_controls.save_interrupted_check_downloads_and_the_extraction",
                            "Save interrupted. Check Downloads and the extraction receipt before trying again.")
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
                        tr("local_archive_controls.verified_archive_entries_nothing_was_saved",
                            "Verified {choicesCount} archive entries. Nothing was saved.",
                            choices.size)
                    }
                    is LocalRarDownloadsExtraction.Outcome.Published -> tr("local_archive_controls.saved_and_verified_in_downloads_chunks_exports",
                        "Saved and verified in Downloads/Chunks Exports.")
                    is LocalRarDownloadsExtraction.Outcome.PreviouslyPublished -> tr("local_archive_controls.this_file_was_already_verified_in_downloads",
                        "This file was already verified in Downloads/Chunks Exports.")
                    is LocalRarDownloadsExtraction.Outcome.PublishedAll -> {
                        val count = result.saved + result.previously
                        tr("local_archive_controls.saved_and_verified_files_in_downloads_chunks",
                            "Saved and verified {count} files in Downloads/Chunks Exports.{detail}{detail2}{wholeArchive, select, yes " +
                            "{ Every file of this archive is extracted, so its volumes can be checked for cleanup.} other {}}",
                            count, (if (result.previously > 0) tr("local_archive_controls.were_already_saved",
                                " {previously} were already saved.",
                                result.previously) else ""), (if (result.unverified > 0) tr("local_archive_controls.saved_earlier_no_longer_verify_in_downloads",
                                " {unverified} saved earlier no longer verify in Downloads; Chunks does not save them again.",
                                result.unverified) else ""), result.wholeArchive && candidate.volumes.size >= 2)
                    }
                    is LocalRarDownloadsExtraction.Outcome.NeedsAttention -> tr("local_archive_controls.an_extraction_receipt_needs_review_chunks_kept",
                        "An extraction receipt needs review. Chunks kept the original volumes.")
                    LocalRarDownloadsExtraction.Outcome.Refused, LocalRarDownloadsExtraction.Outcome.HoldsArchives -> tr("local_archive_controls.could_not_verify_the_selection_check_the",
                        "Could not verify the selection. Check the password, volumes, format and available space.")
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
        label = if (encrypted) tr("local_archive_controls.archive_password_required", "Archive password required") else tr("common.archive_password_if_needed", "Archive password if needed"),
        isError = password.isNotEmpty() && !valid,
        modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_ARCHIVE_PASSWORD))
    Text(tr("local_archive_controls.use_1_64_printable_ascii_characters_chunks",
        "Use 1–64 printable ASCII characters. Chunks clears the field after each attempt. Enter it again to save a file."))
    Text(tr("local_archive_controls.review_up_to_files_before_saving_chunks",
        "Review up to {maxMEMBERS} files before saving. Chunks needs free space for about twice the extracted size: a private checked " +
        "copy and the saved file. Large archives can take several minutes. Original volumes stay available for seeding.",
        LocalArchiveOutputManifest.MAX_MEMBERS),
        style = MaterialTheme.typography.bodySmall)
    if (choices.isEmpty()) {
        OutlinedButton(onClick = { runReview(LocalRarDownloadsExtraction.Manual.Inspect) },
            enabled = !busy && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("local_archive_controls.review_files_inside_this_archive", "Review files inside this archive"))
        }
    } else {
        Text(tr("local_archive_controls.save_one_file_or_all_supported_files",
            "Save one file or all supported files to Downloads/Chunks Exports. Chunks checks the entire archive again, drops folders " +
            "and adds a unique suffix."))
        val supported = choices.filter { OwnedMediaStoreDocumentPublication.zipMemberMime(it.requestedName) != null }
        if (supported.isNotEmpty()) {
            Text(tr("local_archive_controls.for_all_supported_files", "For all supported files"))
            ArchiveSpaceReview(candidate.volumes.sumOf { it.file.sizeBytes }, choices.sumOf { it.member.size },
                supported.sumOf { it.member.size })
        }
        if (supported.size >= 2) {
            val label = if (supported.size == choices.size) tr("local_archive_controls.extract_all_files",
                "Extract all {choicesCount} files",
                choices.size)
                else tr("local_archive_controls.extract_all_supported_files_of",
                    "Extract all supported files · {supportedCount} of {choicesCount}",
                    supported.size, choices.size)
            OutlinedButton(onClick = {
                if (supported.all { it in choices }) runReview(LocalRarDownloadsExtraction.Manual.SaveAll(supported))
            }, enabled = !busy && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(label) }
            if (supported.size < choices.size)
                Text(tr("local_archive_controls.files_that_cannot_be_saved_stay_in",
                    "Files that cannot be saved stay in the archive, so its volumes cannot be cleaned up."),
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
                Text(tr("local_archive_controls.bytes_sha_256",
                    "{index}. {path} · {fileCount} bytes\nSHA-256 {sha256}",
                    index + 1, file.path, file.size, file.sha256))
            }
            if (OwnedMediaStoreDocumentPublication.zipMemberMime(choice.requestedName) == null) {
                Text(tr("local_archive_controls.this_file_name_or_type_cannot_be", "This file name or type cannot be saved to Downloads."))
                return@forEachIndexed
            }
            if (choice.name != choice.requestedName) {
                Text(tr("local_archive_controls.save_as_with_a_unique_suffix_commas",
                    "Save as {requestedName} with a unique suffix. Commas become underscores in Downloads.",
                    choice.requestedName))
            }
            OutlinedButton(onClick = {
                if (choice in choices) runReview(LocalRarDownloadsExtraction.Manual.Save(choice))
            }, enabled = !busy && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("local_archive_controls.extract_now_file",
                    "Extract now · file {index} · {requestedName}",
                    index + 1, choice.requestedName))
            }
        }
        MoreArchiveFiles(shown, choices.size) { shown += ARCHIVE_FILES_SHOWN }
        LocalArchivesInside(LocalArchiveRoot.Rar(review, candidate), choices.map { it.member }, !busy, engine)
        OutlinedButton(onClick = { choices = emptyList(); message = null; password = "" },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_archive_controls.close_archive_file_review",
                "Close archive file review")) }
    }
    manualTask?.takeIf { inspecting }?.let { task ->
        OutlinedButton(onClick = {
            message = tr("local_archive_controls.archive_review_cancelled_no_files_were_saved",
                "Archive review cancelled. No files were saved.")
            task.cancel()
            inspecting = false
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_archive_controls.cancel_archive_review",
            "Cancel archive review")) }
    }
    if (busy) Text(tr("local_archive_controls.checking_the_archive_operation", "Checking the archive operation…"), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    LocalArchiveAutomaticApproval(review.infoHash, review.savePath, review.nativeToken, review.full, engine,
        tr("local_archive_controls.automatic_extraction_applies_only_to_unencrypted_archive",
            "Automatic extraction applies only to unencrypted archives. It saves their top-level supported files; files in folders " +
            "stay for review."),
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
