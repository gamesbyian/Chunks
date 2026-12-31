package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan
import io.github.gamesbyian.chunks.model.Units
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import androidx.compose.ui.semantics.liveRegion
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Optional "Review recovery" step inside the existing local Add review
 * (FOREIGN-PARTIAL-TORRENT-RECOVERY P1). It only describes what a read-only scan saw;
 * reuse is off until the person turns it on, and turning it on renames files only at Add.
 */
@Composable
internal fun ForeignPartialRecoveryPanel(
    offer: ForeignPartialAddPlan.Offer,
    useRecovery: Boolean,
    enabled: Boolean,
    onUseRecovery: (Boolean) -> Unit
) {
    Column(Modifier.fillMaxWidth().testTag(ChunksSemantics.ADD_FOREIGN_PARTIAL),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("foreign_partial_recovery_panel.partial_files_from_another_app", "Partial files from another app"), style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        ForeignPartialOfferFacts(offer)
        if (enabled) ForeignPartialCopyReview(offer, offer) { enabled }
        if (offer.reusable.isNotEmpty() && offer.restriction == null) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(value = useRecovery, enabled = enabled, role = Role.Switch,
                        onValueChange = onUseRecovery)
                    .testTag(ChunksSemantics.ADD_FOREIGN_PARTIAL_REUSE),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(tr("foreign_partial_recovery_panel.reuse_these_partial_files", "Reuse these partial files"), Modifier.weight(1f))
                ChunksSwitch(identity = "reuse-partial", checked = useRecovery, onCheckedChange = null, enabled = enabled)
            }
            Text(tr("foreign_partial_recovery_panel.when_you_add_chunks_renames_them_to",
                "When you add, Chunks renames them to the torrent's file names and then checks every piece. Only pieces that pass are " +
                "kept and the rest download again. Nothing is deleted, and Chunks tries to restore unchanged files if Add is refused."),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Start-time recovery inside canonical local Details for a STOPPED job with known files,
 * including a magnet whose metadata has arrived. Reading is read-only; the single button
 * renames only the reviewed set and queues libtorrent's full piece check, keeping the job
 * stopped so the person's ordinary Start verifies before any download.
 */
@Composable
internal fun LocalForeignPartialStartRecovery(infoHash: String, copyOwner: DetailCopyOwner? = null,
                                              expected: UnifiedTransferObservation? = null) {
    val generation = remember(copyOwner?.generation, infoHash, expected?.key, expected?.localRegistration,
        expected?.reportedSaveFolder) { Any() }
    val fence = LocalMutationFence.revision
    var offer by androidx.compose.runtime.remember(generation) {
        androidx.compose.runtime.mutableStateOf<ForeignPartialAddPlan.Offer?>(null)
    }
    var suffix by remember(generation) { mutableStateOf<String?>(null) }
    val cancel = remember(generation) { java.util.concurrent.atomic.AtomicBoolean(false) }
    var scannedAtRevision by remember(generation) { androidx.compose.runtime.mutableLongStateOf(-1L) }
    var busy by androidx.compose.runtime.remember(generation) { androidx.compose.runtime.mutableStateOf(false) }
    var outcome by androidx.compose.runtime.remember(generation) { androidx.compose.runtime.mutableStateOf<String?>(null) }
    var revision by androidx.compose.runtime.remember(generation) { androidx.compose.runtime.mutableIntStateOf(0) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    androidx.compose.runtime.LaunchedEffect(infoHash, generation, revision, suffix) {
        offer = null
        val sampled = fence.snapshot()
        val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            LocalEngineHolder.current()?.foreignPartialOffer(infoHash, suffix)?.takeIf {
                expected == null || it.belongsToStoppedTransfer(expected)
            }
        }
        scannedAtRevision = sampled
        offer = found
    }
    val current = offer
    val scanned = scannedAtRevision
    val pendingChange = fence.blockingState.value
    if (copyOwner != null) androidx.compose.runtime.key(generation) {
        PartialSuffixReview(suffix, !busy && !pendingChange, current != null) {
            if (copyOwner.current() && !busy) {
                offer = null
                outcome = null
                suffix = it
                revision++
            }
        }
    }
    if (current == null && outcome == null) return
    Column(Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_FOREIGN_PARTIAL),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (current != null) {
            Text(tr("foreign_partial_recovery_panel.partial_files_from_another_app", "Partial files from another app"), style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            ForeignPartialOfferFacts(current)
            if (!busy && !pendingChange && copyOwner != null) {
                if (fence.isCurrent(scanned)) ForeignPartialCopyReview(current, generation to scanned) {
                    !busy && offer == current && scannedAtRevision == scanned && fence.isCurrent(scanned) &&
                        copyOwner.current()
                } else OutlinedButton(onClick = { if (copyOwner.current()) revision++ },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("foreign_partial_recovery_panel.refresh_partial_file_scan",
                        "Refresh partial file scan")) }
            }
            if (current.reusable.isNotEmpty() && current.restriction == null) {
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(
                        onClick = {
                            if (busy || !fence.isCurrent(scanned) || copyOwner?.current?.invoke() != true) return@OutlinedButton
                            cancel.set(false)
                            busy = true
                            scope.launch {
                                val result = if (!LocalMutationFence.revision.beginMutation()) null else try {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        val engine = LocalEngineHolder.current()
                                        engine?.adoptForeignPartialsForStart(infoHash, current) {
                                            cancel.get() || !isActive || copyOwner?.current?.invoke() != true ||
                                                LocalEngineHolder.current() !== engine
                                        }
                                    }
                                } finally { LocalMutationFence.revision.settledMutation() }
                                outcome = when (result) {
                                    null -> tr("common.another_change_to_this_devices_transfers_is",
                                        "Another change to this device's transfers is in progress. Nothing was renamed.")
                                    is ForeignPartialAddPlan.Adoption.Renamed ->
                                        tr("foreign_partial_recovery_panel.renamed_partial_file_the_transfer_stays_stopped",
                                            "Renamed {receiptCount} partial {receiptCount, plural, one {file} other {files}}. The " +
                                            "transfer stays stopped; Start checks every piece before downloading what is missing.",
                                            result.receipt.count)
                                    is ForeignPartialAddPlan.Adoption.Refused -> tr("foreign_partial_recovery_panel.check_the_folder_before_trying_again",
                                        "{problem}. Check the folder before trying again.",
                                        result.problem)
                                    ForeignPartialAddPlan.Adoption.NotRequested -> null
                                }
                                busy = false
                                revision++
                            }
                        },
                        enabled = !busy && !pendingChange && fence.isCurrent(scanned) && copyOwner != null,
                        modifier = place
                            .testTag(ChunksSemantics.DETAILS_FOREIGN_PARTIAL_REUSE)
                    ) { Text(tr("foreign_partial_recovery_panel.reuse_partial_files_and_check_on_start",
                        "Reuse partial files and check on Start")) }
                    if (busy) OutlinedButton(onClick = { cancel.set(true) },
                        modifier = place) { Text(tr("foreign_partial_recovery_panel.cancel_before_piece_check", "Cancel before piece check")) }
                }
                Text(tr("foreign_partial_recovery_panel.chunks_renames_them_to_this_torrents_file",
                    "Chunks renames them to this torrent's file names; nothing is deleted. Only pieces that pass the check are kept."), style = MaterialTheme.typography.bodySmall)
            }
        }
        outcome?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics {
                liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun ForeignPartialOfferFacts(offer: ForeignPartialAddPlan.Offer) {
    foreignPartialOfferLines(offer).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}

private fun foreignPartialOfferLines(offer: ForeignPartialAddPlan.Offer): List<String> = buildList {
    offer.restriction?.let { add(it) }
    offer.suffix?.let { add(tr("foreign_partial_recovery_panel.additional_suffix_checked", "Additional suffix checked · {value}", it)) }
    val count = offer.reusable.size
    if (count > 0) add(tr("foreign_partial_recovery_panel.found_partial_file_matching_next_to_this",
        "Found {count}{count, plural, one { partial file} other { partial files}} ({reusableBytes}) matching {clients} next to this " +
        "torrent's file names.",
        count, Units.bytes(offer.reusableBytes), offer.clients.joinToString { ForeignPartialAddPlan.clientLabel(it) }))
    if (offer.ambiguousFiles > 0) add(tr("foreign_partial_recovery_panel.more_than_one_possible_partial_copy_and",
        "{ambiguousFiles} more than one possible partial copy and will be left untouched.",
        offer.ambiguousFiles.toString() +
        (if (offer.ambiguousFiles == 1) tr("foreign_partial_recovery_panel.file_has", " file has") else tr("foreign_partial_recovery_panel.files_have", " files have"))))
    if (offer.untouchedAuxiliary > 0) add(tr("foreign_partial_recovery_panel.not_supported_and_will_be_left_untouched",
        "{untouchedAuxiliary} not supported and will be left untouched.",
        offer.untouchedAuxiliary.toString() +
        (if (offer.untouchedAuxiliary == 1) tr("foreign_partial_recovery_panel.control_or_fragment_file_is", " control or fragment file is") else tr("foreign_partial_recovery_panel.control_or_fragment_files_are",
            " control or fragment files are"))))
    if (offer.partFile) add(tr("foreign_partial_recovery_panel.this_folder_also_holds_a_parts_file",
        "This folder also holds a .parts file for this torrent, with loose pieces of files that an app skipped. Chunks does not " +
        "import it. Pieces that are only there may be downloaded again."))
    if (offer.linkedFiles > 0) add(tr("foreign_partial_recovery_panel.its_data_with_another_file_name_and",
        "{linkedFiles} its data with another file name and will be left untouched, so that file cannot change.",
        offer.linkedFiles.toString() +
        (if (offer.linkedFiles == 1) tr("foreign_partial_recovery_panel.partial_file_shares", " partial file shares") else tr("foreign_partial_recovery_panel.partial_files_share",
            " partial files share"))))
    if (offer.truncated) add(tr("foreign_partial_recovery_panel.only_the_first_partial_files_were_listed",
        "Only the first partial files were listed."))
}

@Composable
private fun ForeignPartialCopyReview(offer: ForeignPartialAddPlan.Offer, generation: Any, current: () -> Boolean) {
    var reviewing by remember(offer, generation) { mutableStateOf(false) }
    if (!reviewing) {
        OutlinedButton(onClick = { if (current()) reviewing = true },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("foreign_partial_recovery_panel.review_partial_file_details",
                "Review partial file details")) }
        return
    }
    val report = remember(offer) {
        buildList {
            add(tr("foreign_partial_recovery_panel.partial_file_scan", "Partial file scan"))
            addAll(foreignPartialOfferLines(offer))
            add(tr("foreign_partial_recovery_panel.files_still_require_a_piece_check_before",
                "Files still require a piece check before reuse."))
            if (offer.reusable.isNotEmpty()) {
                add(tr("foreign_partial_recovery_panel.candidates_in_the_download_folder", "Candidates in the download folder"))
                val listed = offer.reusable.take(10)
                listed.forEach { file ->
                    if (reportablePartialPath(file.relativeCandidatePath) && reportablePartialPath(file.declaredPath)) {
                        add(tr("foreign_partial_recovery_panel.found_bytes",
                            "Found · {relativeCandidatePath} · {sizeBytes} bytes",
                            file.relativeCandidatePath, file.sizeBytes))
                        add(tr("foreign_partial_recovery_panel.torrent_path", "Torrent path · {declaredPath}", file.declaredPath))
                    } else add(tr("foreign_partial_recovery_panel.candidate_path_text_is_unavailable_bytes",
                        "Candidate path text is unavailable · {sizeBytes} bytes",
                        file.sizeBytes))
                }
                if (offer.reusable.size > listed.size) {
                    add(tr("foreign_partial_recovery_panel.showing_the_first_of_candidates",
                        "Showing the first {listedCount} of {reusableCount} candidates.",
                        listed.size, offer.reusable.size))
                }
            }
        }.joinToString("\n")
    }
    val clipboard = rememberInformationClipboard(generation to offer, sensitive = true) { reviewing && current() }
    PartBackHandler { reviewing = false }
    SelectableInformation(clipboard) { Text(report, style = MaterialTheme.typography.bodySmall) }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) {
            Text(tr("foreign_partial_recovery_panel.copy_partial_file_details", "Copy partial file details"))
        }
        OutlinedButton(onClick = { reviewing = false }, modifier = place) {
            Text(tr("foreign_partial_recovery_panel.close_partial_file_details", "Close partial file details"))
        }
    }
}

private fun reportablePartialPath(path: String): Boolean = path.length <= 512 && path.none {
    it.isISOControl() || it.isBidiFormattingOrLineSeparator() ||
        it == '\u061c' || it == '\u200e' || it == '\u200f'
}

internal fun ForeignPartialAddPlan.Offer.belongsToStoppedTransfer(expected: UnifiedTransferObservation): Boolean {
    val owner = registration ?: return false
    return expected.key.environment == EnvironmentSnapshots.LOCAL && expected.started == false &&
        !expected.localIdentityUnresolved && expected.key.identity == owner.identity &&
        owner.token.isNotBlank() && owner.token == expected.localRegistration && owner.place == expected.reportedSaveFolder
}

@Composable
internal fun PartialSuffixReview(active: String?, enabled: Boolean, found: Boolean, scan: (String?) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(active.orEmpty()) }
    if (!opened) {
        OutlinedButton({ opened = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("foreign_partial_recovery_panel.check_another_partial_file_suffix", "Check another partial file suffix"))
        }
        return
    }
    Text(tr("foreign_partial_recovery_panel.check_one_extra_suffix_next_to_missing",
        "Check one extra suffix next to missing files in this folder. Use an incomplete file marker such as .az!, .!client or " +
        ".incomplete. No folders or control files."))
    OutlinedTextField(text, { if (it.length <= 32) text = it },
        enabled = enabled, singleLine = true, label = { Text(tr("foreign_partial_recovery_panel.suffix_including_the_dot",
            "Suffix including the dot")) })
    val valid = io.github.gamesbyian.chunks.engine.ForeignPartialLayoutScanner.validSuffix(text)
    if (text.isNotEmpty() && !valid) Text(tr("foreign_partial_recovery_panel.choose_a_supported_marker_outside_the_standard",
        "Choose a supported marker outside the standard scan."))
    OutlinedButton({ scan(text) }, enabled = enabled && valid && active != text, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("foreign_partial_recovery_panel.check_standard_suffixes_and", "Check standard suffixes and {text}", text))
    }
    if (active != null && !found) Text(tr("foreign_partial_recovery_panel.no_confirmed_offer_yet_for_the_scan",
        "No confirmed offer yet for the scan including {active}.",
        active))
    OutlinedButton({
        if (active != null) scan(null)
        text = ""
        opened = false
    }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("foreign_partial_recovery_panel.use_standard_scan",
        "Use standard scan")) }
}
