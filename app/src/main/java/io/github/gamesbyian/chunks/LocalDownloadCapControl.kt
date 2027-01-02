package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCapResult
import io.github.gamesbyian.chunks.engine.LocalTransferCap
import io.github.gamesbyian.chunks.engine.LocalRecoveryRates
import io.github.gamesbyian.chunks.engine.reviewStoppedRates
import io.github.gamesbyian.chunks.engine.checkpointRates
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalDownloadCapControl(expected: UnifiedTransferObservation, detail: DetailCopyOwner) {
    if (expected.key.environment != EnvironmentSnapshots.LOCAL) return
    val token = expected.localRegistration?.takeIf { it.isNotBlank() }
    val place = expected.reportedSaveFolder?.takeIf { it.startsWith("/") }
    val engine = LocalEngineHolder.current()
    if (expected.metadataPending == true || expected.localIdentityUnresolved || token == null || place == null || engine == null) {
        Text(if (expected.metadataPending == true)
            tr("local_download_cap_control.wait_for_metadata_before_changing_limits",
                "You can change speed limits after this transfer gets its file list.")
        else tr("local_download_cap_control.confirm_transfer_before_changing_limits",
            "Chunks needs to confirm this transfer before you can change its speed limits."))
        return
    }
    val owner = LocalFolderOwner(expected.key.identity, token, place)
    key(owner, engine, detail.generation) {
        TransferCapEditor(expected, owner, engine, detail, upload = false)
        TransferCapEditor(expected, owner, engine, detail, upload = true)
    }
}

private fun rateDescription(bytes: Int) = when {
    bytes == 0 -> tr("common.no_cap", "no cap")
    bytes % 1024 == 0 -> tr("local_download_cap_control.kib_s", "{bytes} KiB/s", bytes / 1024)
    else -> tr("local_download_cap_control.b_s", "{bytes} B/s", bytes)
}

@Composable
private fun TransferCapEditor(
    expected: UnifiedTransferObservation, owner: LocalFolderOwner,
    engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine, detail: DetailCopyOwner, upload: Boolean
) {
    val direction = if (upload) tr("common.upload_2", "upload") else tr("common.download_2", "download")
    val title = if (upload) tr("common.upload", "Upload") else tr("common.download", "Download")
    val touch = Modifier.heightIn(min = 48.dp)
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = !open }, touch) {
        Text(if (open) tr("local_download_cap_control.close_limit", "Close {direction} limit", direction) else tr("local_download_cap_control.limit_for_this_transfer",
            "{title} limit for this transfer…",
            title))
    }
    if (!open) return
    var revision by remember { mutableIntStateOf(0) }
    var reading by remember(revision) { mutableStateOf(true) }
    var sample by remember(revision) { mutableStateOf<LocalTransferCap?>(null) }
    var rates by remember(revision) { mutableStateOf<LocalRecoveryRates?>(null) }
    var input by remember(revision) { mutableStateOf("") }
    var proposed by remember(revision) { mutableStateOf<Int?>(null) }
    val active by rememberUpdatedState(detail.current)
    val key = ProtocolOperationReceiptOwner.Key(EnvironmentSnapshots.LOCAL.value, expected.key.storedIdentity())
    val current = { active() && LocalEngineHolder.current() === engine && !ProtocolOperationReceipts.owner.blocksWrite(key) }
    val context = androidx.compose.ui.platform.LocalContext.current
    // Called on IO only. An absent assignment may still be awaiting policy resolution.
    fun manual() = !upload || allowsManualUpload(
        io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore(context).get(expected.key.storedIdentity()))
    var writable by remember(revision) { mutableStateOf(false) }
    LaunchedEffect(revision) {
        val read = withContext(Dispatchers.IO) {
            try { engine.transferCap(owner, upload)?.let {
                Triple(it, if (upload) null else engine.reviewStoppedRates(owner), manual())
            } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (read != null && current()) {
            sample = read.first
            rates = read.second
            writable = read.third
            if (read.first.bytes % 1024 == 0) input = (read.first.bytes / 1024).toString()
        }
        reading = false
    }
    OutlinedButton({ revision++ }, touch, enabled = !reading) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_download_cap_control.refresh_limits",
        "Refresh {direction} limits",
        direction)) }
    val reviewed = sample
    if (reviewed == null) {
        Text(if (reading) tr("local_download_cap_control.reading_limits", "Reading limits…") else tr("local_download_cap_control.could_not_confirm_this_transfer_and_its",
            "Could not confirm this transfer and its {direction} limit.",
            direction))
        return
    }
    Text(tr("local_download_cap_control.this", "This {direction} · {rateDescription}", direction, rateDescription(reviewed.bytes)))
    Text(tr("local_download_cap_control.shared_session_limit_network_conditions_schedules_and",
        "Shared session limit · {rateDescription}. Network conditions, schedules and other jobs can limit speed further.",
        rateDescription(reviewed.sessionBytes)))
    if (!writable) {
        Text(tr("local_download_cap_control.manual_upload_changes_require_a_confirmed_smart",
            "Manual upload changes require a confirmed Smart Seeding assignment with no managed upload limit or pending warning. " +
            "Check Smart Seeding and refresh."))
        return
    }
    val target = proposed
    if (target == null) {
        val comparison = rates
        if (comparison != null && comparison.live.downloadBytesPerSecond == reviewed.bytes) {
            Text(comparison.describe())
            if (comparison.live != comparison.saved) {
                Text(tr("local_download_cap_control.save_the_stopped_transfers_current_resume_data",
                    "Save the stopped transfer’s current resume data, including both limits and file priorities. No limits will be " +
                    "applied again."))
                OutlinedButton({
                    if (current()) LocalDetailsRuns.run(expected.key.infoHash, expected.key.storedIdentity()) {
                        when (engine.checkpointRates(owner, comparison, current)) {
                            LocalCapResult.SAVED -> tr("local_download_cap_control.saved_resume_data_both_transfer_limits_match",
                                "Saved resume data. Both transfer limits match the current engine.")
                            LocalCapResult.REFUSED -> tr("local_download_cap_control.the_stopped_transfer_or_its_limits_changed",
                                "The stopped transfer or its limits changed. Refresh before saving.")
                            else -> tr("local_download_cap_control.could_not_confirm_the_saved_limits_check",
                                "Could not confirm the saved limits. Check the recovery record before another save.")
                        }
                    }
                }, touch, enabled = current()) { Text(tr("local_download_cap_control.save_current_resume_data", "Save current resume data")) }
            }
        }
        val range = 0..LocalTransferCap.MAX / 1024
        NativeSettingNumber(tr("local_download_cap_control.limit_kib_s", "{title} limit (KiB/s)", title), input, range, true) { input = it }
        Text(tr("local_download_cap_control.zero_removes_only_this_transfers_cap_other",
            "Zero removes only this transfer’s {direction} cap. Other limits stay unchanged.",
            direction))
        val bytes = input.validNativeNumber(range)?.times(1024)
        OutlinedButton({ proposed = bytes }, touch, enabled = bytes != null && bytes != reviewed.bytes) {
            Text(tr("local_download_cap_control.review_limit", "Review {direction} limit", direction))
        }
    } else {
        Text(tr("local_download_cap_control.this_transfer",
            "This transfer · {rateDescription} → {rateDescription2}",
            rateDescription(reviewed.bytes), rateDescription(target)))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({
                if (current()) LocalDetailsRuns.run(expected.key.infoHash, expected.key.storedIdentity()) {
                    when (engine.applyTransferCap(reviewed, target) { manual() && current() }) {
                        LocalCapResult.SAVED -> tr("local_download_cap_control.limit_verified_and_saved",
                            "{title} limit verified and saved · {rateDescription}.",
                            title, rateDescription(target))
                        LocalCapResult.LIVE -> tr("local_download_cap_control.limit_verified_saving_for_restart_was_not",
                            "{title} limit verified · {rateDescription}. Saving for restart was not confirmed.",
                            title, rateDescription(target))
                        LocalCapResult.UNCHANGED -> tr("local_download_cap_control.the_transfer_already_has_this_limit",
                            "The transfer already has this limit.")
                        LocalCapResult.REFUSED -> tr("local_download_cap_control.the_transfer_or_its_limits_changed_refresh",
                            "The transfer or its limits changed. Refresh before applying.")
                        LocalCapResult.UNKNOWN -> tr("local_download_cap_control.could_not_confirm_the_limit_refresh_before",
                            "Could not confirm the {direction} limit. Refresh before another change.",
                            direction)
                    }
                }
            }, place, enabled = current()) { Text(tr("local_download_cap_control.apply_limit", "Apply {direction} limit", direction)) }
            OutlinedButton({ proposed = null }, place) { Text(tr("local_download_cap_control.edit_limit", "Edit limit")) }
        }
    }
}

internal fun allowsManualUpload(assignment: io.github.gamesbyian.chunks.seeding.SeedingController.Assignment?) =
    assignment != null && !assignment.capPending && assignment.note == null && assignment.policy?.uploadLimit == null
