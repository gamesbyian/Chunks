package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the Super-seeding panel read from the engine for one exact transfer. */
internal data class LocalSuperSeedingView(val on: Boolean?, val verifiedSeed: Boolean,
    val reviewed: LocalTransferStatus? = null)

/** Sample a native setting between two reads of the reviewed Details owner. */
internal fun <T : Any> LocalDetailsPort.readSeedSetting(
    hash: String, expected: UnifiedTransferObservation?, sample: (String) -> T?
): Pair<LocalTransferStatus, T>? {
    val id = expected?.key?.identity
    if (expected != null && (expected.key.environment != EnvironmentSnapshots.LOCAL ||
        expected.key.infoHash != hash || expected.localRegistration.isNullOrBlank())) return null
    fun read(): LocalTransferStatus? {
        val row = if (id?.v2 != null) exactV2Status(id) else status(hash)
        return row?.takeIf {
            !it.identityUnresolved && it.nativeReviewToken.isNotBlank() &&
                it.infoHash == (id?.legacyLocator() ?: hash) &&
                (expected == null || it.nativeReviewToken == expected.localRegistration &&
                    it.savePath == expected.reportedSaveFolder && it.verifiedV2Identity == id?.takeIf { key -> key.v2 != null })
        }
    }
    val before = read() ?: return null
    val value = sample(before.infoHash) ?: return null
    val now = read() ?: return null
    if (now.nativeReviewToken != before.nativeReviewToken || now.savePath != before.savePath ||
        now.verifiedV2Identity != before.verifiedV2Identity) return null
    return now to value
}

internal fun LocalDetailsPort.reviewSuperSeed(hash: String, expected: UnifiedTransferObservation?): LocalSuperSeedingView? {
    val (now, on) = readSeedSetting(hash, expected, ::superSeeding) ?: return null
    return LocalSuperSeedingView(on, now.state == LocalTransferState.SEEDING && now.error == null, now)
}

/**
 * O215 expert per-transfer super-seeding (BEP 16) in canonical Local Details. Collapsed by
 * default; the state is read from the engine off the main thread when opened and after every
 * settled change. Turning it on is offered only for a verified complete seed and goes through
 * the shared local change fence ([change]); the engine itself re-checks and refuses otherwise.
 */
@Composable
internal fun LocalDetailsSuperSeeding(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    expected: UnifiedTransferObservation?
) {
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
    var view by remember(infoHash) { mutableStateOf<LocalSuperSeedingView?>(null) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    LaunchedEffect(infoHash, expanded, revision) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try {
                engine()?.reviewSuperSeed(infoHash, expected)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide super-seeding" else "Super-seeding…")
    }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in localSuperSeedingLines(view)) Text(line, style = MaterialTheme.typography.bodySmall)
        val reviewed = view?.reviewed ?: return@Column
        val current = view?.on
        val canTurnOn = current == false && view?.verifiedSeed == true
        if (current != null) OutlinedButton(
            onClick = {
                val want = !current
                change { port ->
                    val fresh = port.reviewSuperSeed(infoHash, expected)
                    val row = fresh?.reviewed
                    val result = if (row != null && fresh.on == current && row.nativeReviewToken == reviewed.nativeReviewToken &&
                        row.savePath == reviewed.savePath && row.verifiedV2Identity == reviewed.verifiedV2Identity)
                        port.setSuperSeeding(reviewed, want) else LocalSuperSeedingOutcome.UNCONFIRMED
                    localSuperSeedingFeedback(result, want)
                }
            },
            enabled = !locked && (current || canTurnOn),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING_TOGGLE)
                .semantics { stateDescription = if (current) "On" else "Off" }
        ) { Text(if (current) "Turn super-seeding off" else "Turn super-seeding on") }
    }
}

internal fun localSuperSeedingLines(view: LocalSuperSeedingView?): List<String> {
    val explain = "Super-seeding offers each peer one piece at a time and waits to see it shared before " +
        "offering more, which can spread a new seed with less upload. It can be slower with few peers, and " +
        "some private trackers do not allow it; check their rules. It never changes your files."
    return when {
        view?.on == null -> listOf(explain, "The super-seeding state could not be read. The local engine may not be running.")
        view.on -> listOf(explain, "Super-seeding is on for this transfer.")
        view.verifiedSeed -> listOf(explain, "Super-seeding is off for this transfer.")
        else -> listOf(explain, "Super-seeding is off. It is available only while this transfer is a complete, " +
            "verified seed that is seeding.")
    }
}

internal fun localSuperSeedingFeedback(outcome: LocalSuperSeedingOutcome, on: Boolean): String = when (outcome) {
    LocalSuperSeedingOutcome.APPLIED -> if (on) "Super-seeding is on and saved." else "Super-seeding is off and saved."
    LocalSuperSeedingOutcome.APPLIED_NOT_SAVED -> (if (on) "Super-seeding is on" else "Super-seeding is off") +
        ", but saving it could not be confirmed. It may not be kept after a restart."
    LocalSuperSeedingOutcome.NOT_VERIFIED_SEED ->
        "Super-seeding was not turned on: this transfer is not a complete, verified seed. Nothing was changed."
    LocalSuperSeedingOutcome.UNCONFIRMED ->
        "The engine did not confirm the super-seeding change. Refresh before another change; nothing was retried."
    LocalSuperSeedingOutcome.NOT_FOUND -> "This transfer is no longer on this device. Nothing was changed."
}
