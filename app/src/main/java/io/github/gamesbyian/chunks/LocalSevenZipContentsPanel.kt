package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalSevenZipContentsPanel(
    review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
    engine: () -> LocalDetailsPort?, owner: DetailCopyOwner, clipboard: InformationClipboard
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var attempt by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<List<LocalArchiveOutputManifest.Member>?>(null) }
    var refused by remember { mutableStateOf(false) }
    var reviewedMember by remember { mutableStateOf<LocalArchiveOutputManifest.Member?>(null) }
    var publication by remember { mutableStateOf<LocalSevenZipDownloadsPublication.Outcome?>(null) }
    var reviewingAll by remember { mutableStateOf(false) }
    var allSaved by remember { mutableStateOf<String?>(null) }
    fun currentReviewedMember() = reviewedMember?.takeIf { member -> result.orEmpty().any { it === member } }
    val memberToSave = currentReviewedMember()
    val allToSave = result?.takeIf { reviewingAll && memberToSave == null }
    if (!open) {
        OutlinedButton(onClick = { if (owner.current()) open = true },
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_scan, tr("local_seven_zip_contents_panel.review_7z_contents_check",
                "Review 7z contents check")) }
    } else {
        if (allToSave != null || memberToSave != null) {
            val bytes = memberToSave?.size ?: allToSave.orEmpty().sumOf { it.size }
            ArchiveSpaceReview(candidate.files.sumOf { it.sizeBytes }, bytes, bytes)
        }
        if (allToSave != null) {
            Text(tr("local_seven_zip_contents_panel.save_all_verified_files_bytes_as_new",
                "Save all {allToSaveCount} verified files ({sumOf} bytes) as new files in Downloads / Chunks Exports, one at a time? " +
                "Each is decoded and checked again before it is saved. Files already saved are not saved twice. The source volumes " +
                "will be kept.",
                allToSave.size, allToSave.sumOf { it.size }))
        } else if (memberToSave == null) {
            Text(tr("local_seven_zip_contents_panel.verify_up_to_files_in_the_current",
                "Verify up to {maxMEMBERS} files in the current archive, up to 64 GiB in total. The check decodes privately and " +
                "creates no extracted files.",
                LocalArchiveOutputManifest.MAX_MEMBERS))
        } else {
            SelectableInformation(clipboard) {
                val saveAs = LocalSevenZipDownloadsPublication.requestedName(memberToSave.path)
                Text(tr("local_seven_zip_contents_panel.save_bytes_as_a_new_file_in",
                    "Save {path} ({memberToSaveCount} bytes) as a new file in Downloads / Chunks Exports? The source volumes will be " +
                    "kept.{detail}",
                    memberToSave.path, memberToSave.size, if (saveAs != memberToSave.path) tr("local_seven_zip_contents_panel.it_is_saved_as_with_a_unique",
                        " It is saved as {saveAs} with a unique suffix if needed.",
                        saveAs) else ""))
            }
        }
        if (attempt == null) {
            SecurePasswordInput(
                value = password,
                onValueChange = { if (it.length <= LocalSevenZipWorkerService.MAX_PASSWORD) password = it },
                label = if (memberToSave == null && allToSave == null) tr("local_seven_zip_contents_panel.archive_password_optional",
                    "Archive password (optional)") else tr("local_seven_zip_contents_panel.re_enter_archive_password_if_required",
                    "Re-enter archive password if required"))
            OutlinedButton(onClick = {
                if (!open || attempt != null || !owner.current() || memberToSave !== currentReviewedMember())
                    return@OutlinedButton
                val secret = password.toCharArray()
                password = ""
                if (memberToSave == null && allToSave == null) result = null
                refused = false
                publication = null
                allSaved = null
                attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        if (allToSave != null) {
                            val outcomes = runInterruptible(Dispatchers.IO) {
                                saveAll(context, engine, review, candidate, allToSave, secret, owner.current)
                            }
                            if (owner.current()) {
                                allSaved = outcomes
                                reviewingAll = false
                            }
                        } else if (memberToSave == null) {
                            val observed = runInterruptible(Dispatchers.IO) {
                                engine()?.verifySevenZipContents(context, review, candidate, secret, owner.current)
                            }
                            if (owner.current()) {
                                result = observed
                                refused = observed == null
                            }
                        } else {
                            val saved = runInterruptible(Dispatchers.IO) {
                                engine()?.publishSevenZipMember(context, review, candidate, memberToSave, secret,
                                    owner.current) ?: LocalSevenZipDownloadsPublication.Outcome.Refused
                            }
                            if (owner.current()) {
                                publication = saved
                                reviewedMember = null
                            }
                        }
                    } finally {
                        secret.fill('\u0000')
                        attempt = null
                    }
                }
            }, modifier = Modifier.heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_archive, when {
                    allToSave != null -> tr("local_seven_zip_contents_panel.save_all_verified_files", "Save all verified files")
                    memberToSave == null -> tr("local_seven_zip_contents_panel.verify_archive_contents", "Verify archive contents")
                    else -> tr("local_seven_zip_contents_panel.save_verified_archive_file", "Save verified archive file")
                })
            }
            if (memberToSave != null || allToSave != null) {
                OutlinedButton(onClick = {
                    password = ""
                    reviewedMember = null
                    reviewingAll = false
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_seven_zip_contents_panel.cancel_save_review",
                    "Cancel save review")) }
            }
        } else {
            val progress = when {
                allToSave != null -> tr("local_seven_zip_contents_panel.saving_verified_archive_files", "Saving verified archive files…")
                memberToSave != null -> tr("local_seven_zip_contents_panel.saving_verified_archive_file", "Saving verified archive file…")
                publication != null -> tr("local_seven_zip_contents_panel.checking_save_receipt", "Checking save receipt…")
                else -> tr("local_seven_zip_contents_panel.verifying_archive_contents", "Verifying archive contents…")
            }
            Text(progress, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        OutlinedButton(onClick = {
            attempt?.cancel()
            password = ""
            result = null
            refused = false
            reviewedMember = null
            reviewingAll = false
            allSaved = null
            publication = null
            open = false
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_seven_zip_contents_panel.close_contents_check",
            "Close contents check")) }
    }
    if (refused) Text(tr("local_seven_zip_contents_panel.could_not_verify_the_exact_archive_check",
        "Could not verify the exact archive. Check the password, volumes or file format."),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val verified = result.orEmpty()
    val allSupported = verified.isNotEmpty() && verified.all {
        OwnedMediaStoreDocumentPublication.zipMemberMime(LocalSevenZipDownloadsPublication.requestedName(it.path)) != null
    }
    if (verified.size > 1 && allSupported && reviewedMember == null && !reviewingAll && attempt == null) {
        OutlinedButton(onClick = {
            if (result !== verified || !owner.current()) return@OutlinedButton
            password = ""
            publication = null
            allSaved = null
            reviewingAll = true
        }, modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_save, tr("local_seven_zip_contents_panel.review_save_of_all_files",
            "Review save of all {verifiedCount} files",
            verified.size)) }
    }
    allSaved?.let {
        SelectableInformation(clipboard) {
            Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
    var shown by remember(verified) { mutableIntStateOf(ARCHIVE_FILES_SHOWN) }
    verified.take(shown).forEach { member ->
        ArchiveMemberCard(member.path, member.size, member.sha256, clipboard) {
        OutlinedButton(
            onClick = { if (result === verified && owner.current()) clipboard.copy(member.sha256) },
            modifier = Modifier.heightIn(min = 48.dp)
        ) { GlyphLabel(R.drawable.chunks_glyph_copy, if (verified.size == 1) tr("local_seven_zip_contents_panel.copy_verified_sha_256",
            "Copy verified SHA-256") else tr("common.copy_sha_256_for",
            "Copy SHA-256 for {path}",
            member.path)) }
        if (reviewedMember == null && !reviewingAll && attempt == null) {
            if (OwnedMediaStoreDocumentPublication.zipMemberMime(LocalSevenZipDownloadsPublication.requestedName(member.path)) != null) {
                OutlinedButton(onClick = {
                    if (result !== verified || !owner.current()) return@OutlinedButton
                    password = ""
                    publication = null
                    reviewedMember = member
                }, modifier = Modifier.heightIn(min = 48.dp)) {
                    GlyphLabel(R.drawable.chunks_glyph_save, if (verified.size == 1) tr("local_seven_zip_contents_panel.review_save_to_downloads",
                        "Review save to Downloads") else tr("local_seven_zip_contents_panel.review_save_for",
                        "Review save for {path}",
                        member.path))
                }
            } else Text(tr("local_seven_zip_contents_panel.this_verified_file_type_is_unavailable_for",
                "This verified file type is unavailable for saving to Downloads."))
        }
        }
    }
    MoreArchiveFiles(shown, verified.size) { shown += ARCHIVE_FILES_SHOWN }
    if (reviewedMember == null && !reviewingAll)
        LocalArchivesInside(LocalArchiveRoot.SevenZip(review, candidate), verified, attempt == null, engine, owner.current)
    val receipt = when (val saved = publication) {
        is LocalSevenZipDownloadsPublication.Outcome.Published ->
            tr("local_seven_zip_contents_panel.saved_to_downloads_chunks_exports",
                "Saved to Downloads / Chunks Exports: {publishedName}",
                saved.receipt.publishedName)
        is LocalSevenZipDownloadsPublication.Outcome.PreviouslyPublished ->
            tr("local_seven_zip_contents_panel.this_exact_archive_file_was_already_saved", "This exact archive file was already saved.")
        is LocalSevenZipDownloadsPublication.Outcome.NeedsAttention ->
            tr("local_seven_zip_contents_panel.the_bytes_match_but_the_file_is",
                "{pendingBytesVerified, select, yes {The bytes match, but the file is still pending in Downloads.} other {Could not " +
                "confirm this save.}} Operation {operationId}.",
                saved.pendingBytesVerified, saved.operationId)
        LocalSevenZipDownloadsPublication.Outcome.Refused ->
            tr("local_seven_zip_contents_panel.could_not_save_the_exact_archive_file",
                "Could not save the exact archive file. Check the password and current source volumes.")
        null -> null
    }
    receipt?.let {
        SelectableInformation(clipboard) {
            Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
    val needsAttention = publication as? LocalSevenZipDownloadsPublication.Outcome.NeedsAttention
    if (needsAttention != null) {
        OutlinedButton(enabled = attempt == null, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (attempt != null || !owner.current()) return@OutlinedButton
            attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val checked = runInterruptible(Dispatchers.IO) {
                        LocalSevenZipDownloadsPublication.check(context, needsAttention.operationId)
                    }
                    if (owner.current()) publication = checked
                } finally {
                    attempt = null
                }
            }
        }) { Text(tr("local_seven_zip_contents_panel.check_save_receipt", "Check save receipt")) }
    }
}

/** Saves each reviewed member in turn; stops at the first save that is not confirmed. */
private fun saveAll(
    context: android.content.Context, engine: () -> LocalDetailsPort?, review: LocalSevenZipInventory.Review,
    candidate: SevenZipVolumeReview.Group, members: List<LocalArchiveOutputManifest.Member>, password: CharArray,
    authorized: () -> Boolean
): String {
    // One decode: the worker writes every file and each chosen one is saved in turn under its own receipt.
    val once = engine()?.publishSevenZipAll(context, review, candidate, members, password, authorized)
        ?: return tr("local_seven_zip_contents_panel.could_not_save_these_files_check_the",
            "Could not save these files. Check the password and current source volumes.")
    // Too large to decode whole within free space (or refused): save each file on its own instead.
    val all = if (once.decodeRefused) saveEach(context, engine, review, candidate, members, password, authorized) else once
    val saved = all.saved
    val previously = all.previously
    when (val failed = all.failed) {
        null -> Unit
        is LocalSevenZipDownloadsPublication.Outcome.NeedsAttention ->
            return tr("local_seven_zip_contents_panel.could_not_confirm_the_save_of_bytes",
                "{sevenZipAllText} Could not confirm the save of {failedPath}{pendingBytesVerified, select, yes { (bytes match, still " +
                "pending)} other {}}. Operation {operationId}.",
                sevenZipAllText(saved, previously, members.size), all.failedPath, failed.pendingBytesVerified, failed.operationId)
        else -> return tr("local_seven_zip_contents_panel.check_the_password_and_current_source_volumes",
            "{sevenZipAllText} Check the password and current source volumes.",
            sevenZipAllText(saved, previously, members.size) +
            (all.failedPath?.let { tr("local_seven_zip_contents_panel.could_not_save", " Could not save {value}.", it) } ?: tr("local_seven_zip_contents_panel.the_remaining_files_were_not_saved",
                " The remaining files were not saved.")))
    }
    // Every file was saved earlier, so no save decoded the archive here: record the whole set once.
    if (previously == members.size && authorized())
        engine()?.completeSevenZipGroup(context, review, candidate, password, authorized)
    return sevenZipAllText(saved, previously, members.size)
}

private fun saveEach(
    context: android.content.Context, engine: () -> LocalDetailsPort?, review: LocalSevenZipInventory.Review,
    candidate: SevenZipVolumeReview.Group, members: List<LocalArchiveOutputManifest.Member>, password: CharArray,
    authorized: () -> Boolean
): LocalSevenZipDownloadsPublication.AllOutcome {
    var saved = 0
    var previously = 0
    for (member in members) {
        if (!authorized()) return LocalSevenZipDownloadsPublication.AllOutcome(saved, previously,
            LocalSevenZipDownloadsPublication.Outcome.Refused, member.path)
        when (val outcome = engine()?.publishSevenZipMember(context, review, candidate, member, password, authorized)) {
            is LocalSevenZipDownloadsPublication.Outcome.Published -> saved++
            is LocalSevenZipDownloadsPublication.Outcome.PreviouslyPublished -> previously++
            else -> return LocalSevenZipDownloadsPublication.AllOutcome(saved, previously,
                outcome ?: LocalSevenZipDownloadsPublication.Outcome.Refused, member.path)
        }
    }
    return LocalSevenZipDownloadsPublication.AllOutcome(saved, previously)
}

internal fun sevenZipAllText(saved: Int, previously: Int, total: Int): String {
    val done = saved + previously
    return (if (done == total) tr("local_seven_zip_contents_panel.all_files_are_saved_and_verified_in",
        "All {total} files are saved and verified in Downloads / Chunks Exports.",
        total)
    else tr("local_seven_zip_contents_panel.of_files_are_saved_and_verified_in",
        "{done} of {total} files are saved and verified in Downloads / Chunks Exports.",
        done, total)) +
        (if (previously > 0) tr("local_seven_zip_contents_panel.had_already_been_saved",
            " {previously} had already been saved.",
            previously) else "")
}
