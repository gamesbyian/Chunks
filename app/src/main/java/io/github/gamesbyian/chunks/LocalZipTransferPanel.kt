package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.Units
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import io.github.gamesbyian.chunks.l10n.tr


/** ZIP files of one exact Local transfer; review and save run off the main thread on request. */
@Composable
internal fun LocalZipTransferPanel(infoHash: String, engine: () -> LocalDetailsPort?, expected: UnifiedTransferObservation?) {
    var open by remember(infoHash) { mutableStateOf(false) }
    var busy by remember(infoHash) { mutableStateOf(false) }
    var review by remember(infoHash) { mutableStateOf<LocalZipTransferExtraction.Review?>(null) }
    var index by remember(infoHash, review) { mutableStateOf(0) }
    // A review or save in progress keeps its card (job and outcome) in place until it finishes.
    var working by remember(infoHash) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(enabled = !busy && !working, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (open) {
                open = false
                review = null
            } else {
                open = true
                busy = true
                scope.launch {
                    try {
                        review = runInterruptible(Dispatchers.IO) { engine()?.zipReview(infoHash) }
                            ?.takeIf { matchesFileOwner(expected, it.hash, it.token, it.place, it.full) }
                    } finally {
                        busy = false
                    }
                }
            }
        }) { Text(if (open) tr("local_zip_transfer_panel.hide_zip_archive_review", "Hide ZIP archive review") else tr("common.review_zip_archives", "Review ZIP archives…")) }
        val current = review
        if (open) LocalZipTransferBody(current, busy, index, { index = it }, working, { working = it }, engine) {
            open && review === current
        }
    }
}

@Composable
private fun LocalZipTransferBody(current: LocalZipTransferExtraction.Review?, loading: Boolean, index: Int,
                                 select: (Int) -> Unit, working: Boolean, onWorking: (Boolean) -> Unit,
                                 engine: () -> LocalDetailsPort?, authorized: () -> Boolean) {
    val splits = remember(current) { current?.let(LocalArchiveRoot::splitZips).orEmpty() }
    val split = current?.let { splits.getOrNull(index - it.zips.size) }
    val file = current?.zips?.getOrNull(index) ?: split?.files?.first()
    val count = splits.size + (current?.zips?.size ?: 0)
    when {
        current == null -> Text(if (loading) tr("common.reading_the_transfer_inventory", "Reading the transfer inventory…") else tr("local_zip_transfer_panel.could_not_confirm_this_transfers_file_inventory",
            "Could not confirm this transfer's file inventory."),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        file == null -> Text(tr("local_zip_transfer_panel.no_zip_archives_in_this_transfer", "No ZIP archives in this transfer."), style = MaterialTheme.typography.bodySmall)
        else -> {
            androidx.compose.runtime.key(current, file) { LocalZipArchiveCard(split?.review ?: current, file, engine, onWorking, authorized) }
            androidx.compose.runtime.key(current) {
                LocalArchiveAutomaticApproval(current.hash, current.place, current.token, current.full, engine,
                    tr("local_zip_transfer_panel.automatic_extraction_saves_the_supported_files_at",
                        "Automatic extraction saves the supported files at the top level of each complete ZIP, under their exact " +
                        "names, when Auto-extract archives is on. Opening archives inside a ZIP has its own switches there. Other " +
                        "files stay available here."))
            }
            if (split == null) LocalZipPack.review(current, file)?.let { pack ->
                androidx.compose.runtime.key(pack.root) { LocalZipPackChoice(checkNotNull(pack.root), !working, engine, onWorking, authorized) }
            }
            if (count > 1) {
                Text(tr("local_zip_transfer_panel.zip_of", "ZIP {index} of {count}", index + 1, count), style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !working && index > 0, onClick = { select(index - 1) },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_zip_transfer_panel.previous_zip", "Previous ZIP")) }
                    OutlinedButton(enabled = !working && index < count - 1, onClick = { select(index + 1) },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_zip_transfer_panel.next_zip", "Next ZIP")) }
                }
            }
        }
    }
}

/** O052: offers to open all the ZIPs of one folder as the one archive whose volumes they may hold. */
@Composable
private fun LocalZipPackChoice(pack: LocalArchiveRoot, enabled: Boolean, engine: () -> LocalDetailsPort?, onWorking: (Boolean) -> Unit,
                               authorized: () -> Boolean) {
    var open by remember { mutableStateOf(false) }
    Text(tr("local_zip_transfer_panel.some_releases_spread_one_rar_7z_or",
        "Some releases spread one RAR, 7z or split ZIP archive over several ZIP files. This folder has {filesCount} ZIP files.",
        pack.files.size),
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.local.zip.pack"),
        onClick = { open = !open }) { Text(if (open) tr("local_zip_transfer_panel.close_these_zips", "Close these ZIPs") else tr("local_zip_transfer_panel.open_them_as_one_archive",
            "Open them as one archive…")) }
    if (open) LocalZipArchiveCard(pack.review, pack.files.first(), engine, onWorking) { open && authorized() }
}

/** Offers to open the archives found inside a reviewed RAR or 7z archive, with the same review and saving as for a ZIP. */
@Composable
internal fun LocalArchivesInside(root: LocalArchiveRoot, contents: List<LocalArchiveOutputManifest.Member>, enabled: Boolean,
                                 engine: () -> LocalDetailsPort?, authorized: () -> Boolean = { true }) {
    var open by remember(root) { mutableStateOf(false) }
    var working by remember(root) { mutableStateOf(false) }
    if (!open && !LocalZipInnerSets.holds(contents.map { it.path to it.size })) return
    Text(tr("local_zip_transfer_panel.this_archive_holds_other_archives", "This archive holds other archives."), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(enabled = enabled && !working, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.local.archive.inside"),
        onClick = { open = !open }) { Text(if (open) tr("local_zip_transfer_panel.close_the_archives_inside", "Close the archives inside") else tr("local_zip_transfer_panel.open_the_archives_inside",
            "Open the archives inside…")) }
    if (open) androidx.compose.runtime.key(root) {
        LocalZipArchiveCard(root.review, root.files.first(), engine, { working = it }) { open && authorized() }
    }
}

@Composable
private fun LocalZipArchiveCard(review: LocalZipTransferExtraction.Review, file: LocalTransferFile,
                                engine: () -> LocalDetailsPort?, onWorking: (Boolean) -> Unit, authorized: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    fun working(value: Boolean) { running = value; onWorking(value) }
    var checking by remember { mutableStateOf(false) }
    var inspection by remember { mutableStateOf<LocalZipTransferExtraction.Inspection?>(null) }
    var outcome by remember { mutableStateOf<LocalZipTransferExtraction.Outcome?>(null) }
    // Typed only when the ZIP asks for it, held only by this open card, and gone when it closes.
    var password by remember { mutableStateOf("") }
    val root = review.root
    val asksPassword = root != null || inspection.let { it is LocalZipTransferExtraction.Inspection.NeedsPassword ||
        it is LocalZipTransferExtraction.Inspection.Verified &&
            (it.encrypted || it.members.any { member -> member.locked || member.inner?.password == true }) }
    if (root == null) {
        Text(file.path, style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("chunks.local.zip.selected-archive"))
        Text(Units.bytes(file.sizeBytes) + if (review.ready(file)) tr("local_zip_transfer_panel.verified_complete", " · verified complete")
            else tr("local_zip_transfer_panel.needs_a_wanted_completely_verified_file_up",
                " · needs a wanted, completely verified file up to 64 GiB"), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), file.sizeBytes) })
    } else if (root is LocalArchiveRoot.SplitZip) {
        Text(root.files.last().path, style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("chunks.local.zip.selected-archive"))
        val bytes = root.files.sumOf { it.sizeBytes }
        Text(tr("local_zip_transfer_panel.one_zip_in_volumes_verified_complete_chunks",
            "One ZIP in {filesCount} volumes · {bytes}{ready, select, yes { · verified complete. Chunks joins them in one private " +
            "copy to read them. The volumes are not changed.} other { · every volume must be wanted and completely verified first, up " +
            "to 64 GiB in all}}",
            root.files.size, Units.bytes(bytes), root.ready()),
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), bytes) })
    } else if (root is LocalArchiveRoot.ZipPack) Text(if (root.ready()) tr("local_zip_transfer_panel.the_volumes_are_copied_out_of_the",
        "The volumes are copied out of the ZIPs privately and opened together, along with up to two levels of archives inside. Other " +
        "files in the ZIPs are not listed here.")
        else tr("local_zip_transfer_panel.every_zip_in_this_folder_must_be",
            "Every ZIP in this folder must be complete and verified first."), style = MaterialTheme.typography.bodySmall)
    else Text(tr("local_zip_transfer_panel.the_whole_archive_is_decoded_again_privately",
        "The whole archive is decoded again, privately, along with up to two levels of archives inside it. One password is tried for " +
        "all of them."), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(enabled = !running && review.ready(file), modifier = Modifier.heightIn(min = 48.dp), onClick = {
        working(true)
        checking = true
        inspection = null
        outcome = null
        val secret = password.toCharArray()
        scope.launch {
            try {
                inspection = runInterruptible(Dispatchers.IO) {
                    engine()?.inspectZip(context, review, file, secret, authorized)
                } ?: LocalZipTransferExtraction.Inspection.Refused(tr("common.this_transfer_is_no_longer_available",
                    "This transfer is no longer available."))
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                inspection = LocalZipTransferExtraction.Inspection.Refused(tr("local_zip_transfer_panel.the_archive_could_not_be_reviewed",
                    "The archive could not be reviewed."))
            } finally {
                secret.fill('\u0000')
                working(false)
                checking = false
            }
        }
    }) { Text(when {
        checking -> if (root == null) tr("local_zip_transfer_panel.checking_every_file_in_the_zip", "Checking every file in the ZIP…") else tr("local_zip_transfer_panel.checking_every_file_inside_and_out",
            "Checking every file, inside and out…")
        root == null -> tr("local_zip_transfer_panel.review_files_inside_this_zip", "Review files inside this ZIP")
        else -> tr("local_zip_transfer_panel.review_files_at_every_level", "Review files at every level")
    }) }
    if (asksPassword) LocalZipPassword(password, running, if (root == null) tr("local_zip_transfer_panel.zip_password", "ZIP password") else tr("common.archive_password_if_needed",
        "Archive password if needed")) { password = it }
    when (val checked = inspection) {
        null -> Unit
        is LocalZipTransferExtraction.Inspection.NeedsPassword ->
            Text(if (checked.refused) tr("local_zip_transfer_panel.that_password_is_wrong_or_a_file",
                "That password is wrong, or a file failed its integrity check. Nothing was saved. Enter the password again, then " +
                "review the ZIP.")
                else tr("local_zip_transfer_panel.this_zip_has_files_protected_by_a",
                    "This ZIP has files protected by a password. Enter it, then review the ZIP again."),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        is LocalZipTransferExtraction.Inspection.Refused ->
            Text(checked.reason, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        is LocalZipTransferExtraction.Inspection.Verified -> LocalZipMembers(checked, review.root, running, outcome) { chosen ->
            working(true)
            outcome = null
            val secret = password.toCharArray()
            scope.launch {
                try {
                    outcome = runInterruptible(Dispatchers.IO) {
                        engine()?.saveZipMembers(context, review, checked, chosen, secret, authorized)
                    } ?: LocalZipTransferExtraction.Outcome.Refused(tr("common.this_transfer_is_no_longer_available",
                        "This transfer is no longer available."))
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    outcome = LocalZipTransferExtraction.Outcome.Uncertain
                } finally {
                    secret.fill('\u0000')
                    working(false)
                }
            }
        }
    }
    if (root == null && review.ready(file))
        LocalArchiveSourceCleanupAction(LocalArchiveSourceCleanup.Origin.Zip(review, file), engine)
    if (root is LocalArchiveRoot.SplitZip && root.ready())
        LocalArchiveSourceCleanupAction(LocalArchiveSourceCleanup.Origin.SplitZip(root), engine)
}

@Composable
private fun LocalZipPassword(value: String, busy: Boolean, label: String, change: (String) -> Unit) = SecurePasswordInput(
    value = value, enabled = !busy, label = label, modifier = Modifier.testTag("chunks.local.zip.password"),
    onValueChange = { if (it.length <= LocalZipMemberSource.MAX_PASSWORD) change(it) })

@Composable
private fun LocalZipMembers(verified: LocalZipTransferExtraction.Inspection.Verified, root: LocalArchiveRoot?, busy: Boolean,
                            outcome: LocalZipTransferExtraction.Outcome?, save: (Set<String>) -> Unit) {
    val members = verified.members.filterNot { it.source }
    val supported = LocalZipTransferExtraction.outputs(verified.members) { it.supported }
    val level = if (root == null) 0 else 1
    // Everything the button saves is all there is: nothing else is unsupported, unopened or left inside an inner archive.
    val everything = LocalZipTransferExtraction.outputs(verified.members) { true } == supported
    Text(tr("local_zip_transfer_panel.file_checked_against_their_sizes_and_integrity",
        "{membersCount} file{membersCount, plural, one {} other {s}} checked against their sizes and {encrypted, select, yes " +
        "{integrity codes, } other {CRCs, }}{sumOf} in total{any, select, yes {, not counting what inner archives unpack to.} other " +
        "{.}} Saving creates new files in Downloads/Chunks Exports under each file's own name; folders inside the archive are not " +
        "recreated and the archive is kept.",
        members.size, verified.encrypted, Units.bytes(members.filter { it.archives.size == level }.sumOf { it.size }), members.any { it.archives.size > level }),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (supported.isNotEmpty()) {
        val forecast by androidx.compose.runtime.produceState<String?>(null, verified, outcome) {
            val room = kotlinx.coroutines.withContext(Dispatchers.IO) { LocalZipTransferExtraction.downloadsSpace() }
            value = LocalZipTransferExtraction.forecast(root?.files?.sumOf { it.sizeBytes } ?: verified.file.sizeBytes, supported.sumOf { it.size }, room,
                LocalZipTransferExtraction.innerStaging(verified.members, supported) + (root?.copiedBytes ?: 0L))
        }
        Text(forecast ?: tr("local_zip_transfer_panel.checking_downloads_space", "Checking Downloads space…"), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.local.zip.save-all"),
            onClick = { save(supported.map { it.key }.toSet()) }) {
            Text(if (everything) tr("local_zip_transfer_panel.extract_all_files", "Extract all {supportedCount} files", supported.size)
                else tr("local_zip_transfer_panel.extract_all_supported_files_of",
                    "Extract all supported files · {supportedCount} of {membersCount}",
                    supported.size, members.size))
        }
    } else Text(tr("local_zip_transfer_panel.none_of_these_files_is_a_supported",
        "None of these files is a supported document, video or subtitle."))
    var shown by remember(verified) { mutableIntStateOf(ARCHIVE_FILES_SHOWN) }
    members.take(shown).forEachIndexed { position, member ->
        Text((member.archives.drop(level) + member.path).joinToString(" › ") + " · " + Units.bytes(member.size), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), member.size) })
        member.inner?.let { Text(zipInsideText(it), style = MaterialTheme.typography.bodySmall) }
        member.partOf?.let { Text(tr("local_zip_transfer_panel.another_volume_of",
            "Another volume of {substringAfterLast}.",
            it.substringAfterLast('/')), style = MaterialTheme.typography.bodySmall) }
        if (member.supported) {
            if (member.requestedName != member.name) Text(tr("local_zip_transfer_panel.saved_as_commas_become_underscores",
                "Saved as {requestedName}; commas become underscores.",
                member.requestedName))
            OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp),
                onClick = { save(setOf(member.key)) }) { Text(tr("local_zip_transfer_panel.extract_now_file",
                    "Extract now · file {position} · {requestedName}",
                    position + 1, member.requestedName)) }
        }
    }
    MoreArchiveFiles(shown, members.size) { shown += ARCHIVE_FILES_SHOWN }
    outcome?.let { Text(zipOutcomeText(it), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

internal fun zipInsideText(inner: LocalZipTransferExtraction.Inner): String {
    val set = inner.set
    val kind = if (set == null) tr("local_zip_transfer_panel.a_zip", "A ZIP") else tr("local_zip_transfer_panel.a_archive",
        "A {kindLabel} archive{detail}",
        set.kind.label, if (set.volumes.size > 1) tr("local_zip_transfer_panel.in_volumes", " in {volumesCount} volumes", set.volumes.size) else "")
    return when {
        set == null && inner.password -> tr("local_zip_transfer_panel.a_zip_protected_by_a_password_enter",
            "A ZIP protected by a password. Enter it above and review again to see its files.")
        inner.problem != null -> tr("local_zip_transfer_panel.inside_this_one_enter_its_password_above",
            "{kind} inside this one. {problem}{password, select, yes { Enter its password above and review again to try it.} other " +
            "{}}",
            kind, inner.problem, inner.password)
        else -> tr("local_zip_transfer_panel.inside_this_one_file_listed_next",
            "{kind} inside this one · {files} file{files, plural, one {} other {s}}, listed next.",
            kind, inner.files)
    }
}

internal fun zipOutcomeText(outcome: LocalZipTransferExtraction.Outcome): String = when (outcome) {
    is LocalZipTransferExtraction.Outcome.Refused -> tr("local_zip_transfer_panel.nothing_new_was_saved",
        "{reason} Nothing new was saved.",
        outcome.reason)
    LocalZipTransferExtraction.Outcome.Uncertain ->
        tr("local_zip_transfer_panel.saving_stopped_unexpectedly_review_downloads_chunks_expo",
            "Saving stopped unexpectedly. Review Downloads/Chunks Exports; Chunks did not retry or remove anything.")
    is LocalZipTransferExtraction.Outcome.NeedsAttention -> buildList {
        if (outcome.saved > 0) add(tr("local_zip_transfer_panel.new_file_s_saved_and_verified",
            "{saved} new file(s) saved and verified.",
            outcome.saved))
        if (outcome.previously > 0) add(tr("local_zip_transfer_panel.already_saved_earlier",
            "{previously} already saved earlier.",
            outcome.previously))
        if (outcome.unverified > 0) add(tr("local_zip_transfer_panel.earlier_save_s_are_unconfirmed_and_were",
            "{unverified} earlier save(s) are unconfirmed and were not repeated.",
            outcome.unverified))
        add(tr("local_zip_transfer_panel.a_save_is_uncertain_review_downloads_chunks",
            "A save is uncertain: review Downloads/Chunks Exports. Chunks did not retry or remove anything."))
        val left = outcome.requested - outcome.saved - outcome.previously - outcome.unverified - 1
        if (left > 0) add(tr("local_zip_transfer_panel.more_file_s_were_not_attempted", "{left} more file(s) were not attempted.", left))
    }.joinToString(" ")
    is LocalZipTransferExtraction.Outcome.Saved -> buildList {
        if (outcome.saved > 0) add(tr("local_zip_transfer_panel.new_file_s_saved_and_verified_in",
            "{saved} new file(s) saved and verified in Downloads/Chunks Exports.",
            outcome.saved))
        if (outcome.previously > 0) add(tr("local_zip_transfer_panel.already_saved_earlier",
            "{previously} already saved earlier.",
            outcome.previously))
        if (outcome.unverified > 0) add(tr("local_zip_transfer_panel.earlier_save_s_are_unconfirmed_and_were_2",
            "{unverified} earlier save(s) are unconfirmed and were not repeated; review Downloads/Chunks Exports.",
            outcome.unverified))
        val stopped = outcome.requested - outcome.saved - outcome.previously - outcome.unverified
        if (stopped > 0) add(tr("local_zip_transfer_panel.stopped_before_file_s_because_saving_was",
            "Stopped before {stopped} file(s) because saving was cancelled or the ZIP changed.",
            stopped))
        add(if (outcome.wholeArchive) tr("local_zip_transfer_panel.every_file_in_this_zip_is_saved",
            "Every file in this ZIP is saved and verified; the ZIP was kept and can be checked for deletion below.")
            else tr("local_zip_transfer_panel.the_zip_was_kept", "The ZIP was kept."))
    }.joinToString(" ")
}

/** The transfer's automatic-extraction approval (shared with its RAR review), offered beside its ZIPs. */
@Composable
internal fun LocalArchiveAutomaticApproval(
    hash: String, place: String, token: String, full: TorrentIdentity?, engine: () -> LocalDetailsPort?, explanation: String,
    supported: Boolean = true
) {
    val app = LocalContext.current.applicationContext
    val settings = remember(app) { LocalArchiveAutomaticSettings(app) }
    val epoch = settings.revocation
    var consent by remember(epoch, hash, place, token, full) { mutableStateOf<LocalArchiveAutomaticSettings.Consent?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    androidx.compose.runtime.LaunchedEffect(settings, hash, place, token, full, epoch) {
        consent = kotlinx.coroutines.withContext(Dispatchers.IO) {
            settings.consent(hash, place, token, full, archiveRecordIdentity(engine(), hash, place, token, full))
        }
    }
    val current = consent ?: return
    Text(explanation, style = MaterialTheme.typography.bodySmall)
    ArchiveSwitch(tr("local_zip_transfer_panel.allow_automatic_extraction_for_this_transfer",
        "Allow automatic extraction for this transfer"), current.allowed, !busy && (supported || current.allowed)) { next ->
        busy = true
        failed = false
        scope.launch {
            try {
                val result = runInterruptible(Dispatchers.IO) {
                    val status = engine()?.status(hash)
                    val record = archiveRecordIdentity(engine(), hash, place, token, full)
                    val saved = (!next || (status?.nativeReviewToken == token && status.savePath == place &&
                        status.verifiedV2Identity == full)) &&
                        settings.setConsent(hash, place, token, next, full, record, epoch)
                    saved to settings.consent(hash, place, token, full, record)
                }
                failed = !result.first || result.second.allowed != next
                consent = result.second
            } finally { busy = false }
        }
    }
    val rule = current.rule
    Text(when {
        rule == null -> tr("local_zip_transfer_panel.review_automatic_extraction_again_after_the_local",
            "Review automatic extraction again after the Local engine restarts or this transfer is added again.")
        current.excluded -> tr("local_zip_transfer_panel.turned_off_for_this_transfer_your_rule",
            "Turned off for this transfer. Your rule for {archiveRuleTitle} still covers others.",
            archiveRuleTitle(rule))
        else -> tr("local_zip_transfer_panel.allowed_by_your_rule_for_also_after",
            "Allowed by your rule for {archiveRuleTitle}, also after a restart. Turning this off affects only this transfer.",
            archiveRuleTitle(rule))
    }, style = MaterialTheme.typography.bodySmall)
    if (failed) Text(tr("local_zip_transfer_panel.could_not_confirm_the_extraction_approval", "Could not confirm the extraction approval."), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

/** The private-record owner of this exact registration, or null when it is unresolved or has changed. */
private fun archiveRecordIdentity(
    engine: LocalDetailsPort?, hash: String, place: String, token: String, full: TorrentIdentity?
): String? = engine?.status(hash)?.takeIf {
    it.nativeReviewToken == token && it.savePath == place && it.verifiedV2Identity == full
}?.seedingIdentity()
