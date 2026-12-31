package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome
import io.github.gamesbyian.chunks.model.Units
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/**
 * What the Upload-only panel read for one exact transfer: libtorrent's flag (any owner), the
 * person's own choice, and the wanted bytes still missing (null when unknown).
 */
internal data class LocalUploadOnlyView(
    val flag: Boolean, val chosen: Boolean, val metadataKnown: Boolean, val missingBytes: Long?,
    val registration: io.github.gamesbyian.chunks.engine.LocalTransferStatus
)

internal fun LocalDetailsPort.reviewUploadOnly(hash: String, expected: UnifiedTransferObservation?): LocalUploadOnlyView? {
    val (status, flags) = readSeedSetting(hash, expected, ::uploadOnlyFlags) ?: return null
    val missing = if (status.metadataKnown && status.doneBytes in 0..status.wantedBytes)
        status.wantedBytes - status.doneBytes else null
    return LocalUploadOnlyView(flags.first, flags.second, status.metadataKnown, missing, status)
}

/**
 * O216 per-transfer upload-only in canonical Local Details. Collapsed by default; read off the
 * main thread when opened and after every settled change, through the shared local change fence.
 * The person's choice is shown apart from the engine's own path or error hold, which this panel
 * never clears.
 */
@Composable
internal fun LocalDetailsUploadOnly(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    expected: UnifiedTransferObservation?
) {
    val disclosures = LocalSeedDisclosureState.current
    val standaloneExpanded = if (disclosures == null) rememberSaveable(infoHash) { mutableStateOf(false) } else null
    val expanded = disclosures?.uploadOnly ?: requireNotNull(standaloneExpanded).value
    var view by remember(infoHash) { mutableStateOf<LocalUploadOnlyView?>(null) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    LaunchedEffect(infoHash, expanded, revision) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try {
                engine()?.reviewUploadOnly(infoHash, expected)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    OutlinedButton(onClick = {
        if (disclosures == null) requireNotNull(standaloneExpanded).value = !expanded
        else disclosures.uploadOnly = !expanded
    },
        modifier = Modifier.pairInDetails().fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide upload only" else "Upload only…")
    }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in localUploadOnlyLines(view)) Text(line, style = MaterialTheme.typography.bodySmall)
        val current = view ?: return@Column
        OutlinedButton(
            onClick = {
                val want = !current.chosen
                change { port -> localUploadOnlyFeedback(port.setReviewedUploadOnly(current.registration, want), want) }
            },
            enabled = !locked && (current.chosen || current.metadataKnown),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY_TOGGLE)
                .semantics { stateDescription = if (current.chosen) "On" else "Off" }
        ) { Text(if (current.chosen) "Turn upload only off" else "Turn upload only on") }
    }
}

internal fun localUploadOnlyLines(view: LocalUploadOnlyView?): List<String> {
    val explain = "Upload only keeps sharing the pieces this device has already verified, but asks peers for " +
        "nothing new, so no more of this transfer is downloaded or written. It never changes or removes files."
    if (view == null) return listOf(explain, "The upload-only state could not be read. Check the engine, full identity and any earlier saved choice before changing it.")
    val missing = view.missingBytes?.let { if (it > 0) Units.bytes(it) + " of wanted data is still missing." else "All wanted data is here." }
    val held = "The engine is also holding this transfer upload-only on its own, until Start checks its files " +
        "again or a storage error is resolved. That hold is not this choice, and turning this off does not clear it."
    return buildList {
        add(explain)
        add(if (view.chosen) "Upload only is on (your choice)." else "Upload only is off.")
        if (view.chosen && missing != null) add("$missing It will not download while upload only is on.")
        if (!view.chosen && view.flag) add(held)
        if (!view.chosen && !view.metadataKnown) add("Upload only is available once the transfer's file information has arrived.")
    }
}

internal fun localUploadOnlyFeedback(outcome: LocalUploadOnlyOutcome, on: Boolean): String = when (outcome) {
    LocalUploadOnlyOutcome.APPLIED -> if (on) "Upload only is on and saved. No new pieces will be requested."
        else "Upload only is off and saved. Downloading can continue."
    LocalUploadOnlyOutcome.APPLIED_NOT_SAVED -> if (on)
        "Upload only is on. Your choice is saved, but the engine's own save was not confirmed; it is applied again " +
            "when the engine next starts."
        else "Upload only is off, but the engine's own save was not confirmed. After a restart this transfer may " +
            "stay upload-only until you Start it."
    LocalUploadOnlyOutcome.OFF_HELD -> "Your upload-only choice is off. This transfer stays upload-only until Start " +
        "checks its files again or a storage error is resolved. Nothing else was changed."
    LocalUploadOnlyOutcome.NO_METADATA ->
        "Upload only needs the transfer's file information, which has not arrived yet. Nothing was changed."
    LocalUploadOnlyOutcome.NOT_SAVED -> "The choice could not be saved, so nothing was changed."
    LocalUploadOnlyOutcome.UNCONFIRMED ->
        "The engine did not confirm the upload-only change. Refresh before another change; nothing was retried."
    LocalUploadOnlyOutcome.NOT_FOUND -> "This transfer is no longer on this device. Nothing was changed."
}
