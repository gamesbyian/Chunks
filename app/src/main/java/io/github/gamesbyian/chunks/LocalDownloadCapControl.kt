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

@Composable
internal fun LocalDownloadCapControl(expected: UnifiedTransferObservation, detail: DetailCopyOwner) {
    if (expected.key.environment != EnvironmentSnapshots.LOCAL || expected.localIdentityUnresolved ||
        expected.metadataPending == true) return
    val token = expected.localRegistration?.takeIf { it.isNotBlank() } ?: return
    val place = expected.reportedSaveFolder?.takeIf { it.startsWith("/") } ?: return
    val owner = LocalFolderOwner(expected.key.identity, token, place)
    val engine = LocalEngineHolder.current() ?: return
    key(owner, engine, detail.generation) {
        TransferCapEditor(expected, owner, engine, detail, upload = false)
        TransferCapEditor(expected, owner, engine, detail, upload = true)
    }
}

private fun rateDescription(bytes: Int) = when {
    bytes == 0 -> "no cap"
    bytes % 1024 == 0 -> "${bytes / 1024} KiB/s"
    else -> "$bytes B/s"
}

@Composable
private fun TransferCapEditor(
    expected: UnifiedTransferObservation, owner: LocalFolderOwner,
    engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine, detail: DetailCopyOwner, upload: Boolean
) {
    val direction = if (upload) "upload" else "download"
    val title = if (upload) "Upload" else "Download"
    val touch = Modifier.heightIn(min = 48.dp)
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = !open }, touch) {
        Text(if (open) "Close $direction limit" else "$title limit for this transfer…")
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
    OutlinedButton({ revision++ }, touch, enabled = !reading) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh $direction limits") }
    val reviewed = sample
    if (reviewed == null) {
        Text(if (reading) "Reading limits…" else "Could not confirm this transfer and its $direction limit.")
        return
    }
    Text("This $direction · ${rateDescription(reviewed.bytes)}")
    Text("Shared session limit · ${rateDescription(reviewed.sessionBytes)}. Network conditions, schedules and other jobs can limit speed further.")
    if (!writable) {
        Text("Manual upload changes require a confirmed Smart Seeding assignment with no managed upload limit or pending warning. Check Smart Seeding and refresh.")
        return
    }
    val target = proposed
    if (target == null) {
        val comparison = rates
        if (comparison != null && comparison.live.downloadBytesPerSecond == reviewed.bytes) {
            Text(comparison.describe())
            if (comparison.live != comparison.saved) {
                Text("Save the stopped transfer’s current resume data, including both limits and file priorities. No limits will be applied again.")
                OutlinedButton({
                    if (current()) LocalDetailsRuns.run(expected.key.infoHash, expected.key.storedIdentity()) {
                        when (engine.checkpointRates(owner, comparison, current)) {
                            LocalCapResult.SAVED -> "Saved resume data. Both transfer limits match the current engine."
                            LocalCapResult.REFUSED -> "The stopped transfer or its limits changed. Refresh before saving."
                            else -> "Could not confirm the saved limits. Check the recovery record before another save."
                        }
                    }
                }, touch, enabled = current()) { Text("Save current resume data") }
            }
        }
        val range = 0..LocalTransferCap.MAX / 1024
        NativeSettingNumber("$title limit (KiB/s)", input, range, true) { input = it }
        Text("Zero removes only this transfer’s $direction cap. Other limits stay unchanged.")
        val bytes = input.validNativeNumber(range)?.times(1024)
        OutlinedButton({ proposed = bytes }, touch, enabled = bytes != null && bytes != reviewed.bytes) {
            Text("Review $direction limit")
        }
    } else {
        Text("This transfer · ${rateDescription(reviewed.bytes)} → ${rateDescription(target)}")
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({
                if (current()) LocalDetailsRuns.run(expected.key.infoHash, expected.key.storedIdentity()) {
                    when (engine.applyTransferCap(reviewed, target) { manual() && current() }) {
                        LocalCapResult.SAVED -> "$title limit verified and saved · ${rateDescription(target)}."
                        LocalCapResult.LIVE -> "$title limit verified · ${rateDescription(target)}. Saving for restart was not confirmed."
                        LocalCapResult.UNCHANGED -> "The transfer already has this limit."
                        LocalCapResult.REFUSED -> "The transfer or its limits changed. Refresh before applying."
                        LocalCapResult.UNKNOWN -> "Could not confirm the $direction limit. Refresh before another change."
                    }
                }
            }, place, enabled = current()) { Text("Apply $direction limit") }
            OutlinedButton({ proposed = null }, place) { Text("Edit limit") }
        }
    }
}

internal fun allowsManualUpload(assignment: io.github.gamesbyian.chunks.seeding.SeedingController.Assignment?) =
    assignment != null && !assignment.capPending && assignment.note == null && assignment.policy?.uploadLimit == null
