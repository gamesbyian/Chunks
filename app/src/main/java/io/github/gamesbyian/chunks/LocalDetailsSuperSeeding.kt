package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.tr

/** What the Super-seeding panel read from the engine for one exact transfer. */
internal data class LocalSuperSeedingView(val on: Boolean?, val verifiedSeed: Boolean,
    val reviewed: LocalTransferStatus? = null)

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
    val disclosures = LocalSeedDisclosureState.current
    val standaloneExpanded = if (disclosures == null) rememberSaveable(infoHash) { mutableStateOf(false) } else null
    val expanded = disclosures?.superSeeding ?: requireNotNull(standaloneExpanded).value
    val view = rememberLocalDetailsRead(infoHash, expected, expanded) {
        engine()?.reviewSuperSeed(infoHash, expected)
    }
    OutlinedButton(onClick = {
        if (disclosures == null) requireNotNull(standaloneExpanded).value = !expanded
        else disclosures.superSeeding = !expanded
    },
        modifier = Modifier.pairInDetails().fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING)
            .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
        Text(if (expanded) tr("local_details_super_seeding.hide_super_seeding", "Hide super-seeding") else tr("local_details_super_seeding.super_seeding", "Super-seeding…"))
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
                .semantics { stateDescription = if (current) tr("common.on", "On") else tr("common.off", "Off") }
        ) { Text(if (current) tr("local_details_super_seeding.turn_super_seeding_off", "Turn super-seeding off") else tr("local_details_super_seeding.turn_super_seeding_on", "Turn super-seeding on")) }
    }
}

internal fun localSuperSeedingLines(view: LocalSuperSeedingView?): List<String> {
    val explain = tr("local_details_super_seeding.super_seeding_offers_each_peer_one_piece",
        "Super-seeding offers each peer one piece at a time and waits to see it shared before offering more, which can spread a new " +
        "seed with less upload. It can be slower with few peers, and some private trackers do not allow it; check their rules. It " +
        "never changes your files.")
    return when {
        view?.on == null -> listOf(explain, tr("local_details_super_seeding.the_super_seeding_state_could_not_be",
            "The super-seeding state could not be read. The local engine may not be running."))
        view.on -> listOf(explain, tr("local_details_super_seeding.super_seeding_is_on_for_this_transfer",
            "Super-seeding is on for this transfer."))
        view.verifiedSeed -> listOf(explain, tr("local_details_super_seeding.super_seeding_is_off_for_this_transfer",
            "Super-seeding is off for this transfer."))
        else -> listOf(explain, tr("local_details_super_seeding.super_seeding_is_off_it_is_available",
            "Super-seeding is off. It is available only while this transfer is a complete, verified seed that is seeding."))
    }
}

internal fun localSuperSeedingFeedback(outcome: LocalSuperSeedingOutcome, on: Boolean): String = when (outcome) {
    LocalSuperSeedingOutcome.APPLIED -> if (on) tr("common.super_seeding_is_on_and_saved", "Super-seeding is on and saved.") else tr("local_details_super_seeding.super_seeding_is_off_and_saved",
        "Super-seeding is off and saved.")
    LocalSuperSeedingOutcome.APPLIED_NOT_SAVED -> tr("local_details_super_seeding.super_seeding_is_on_but_saving_it",
        "{on, select, yes {Super-seeding is on} other {Super-seeding is off}}, but saving it could not be confirmed. It may not be " +
        "kept after a restart.",
        on)
    LocalSuperSeedingOutcome.NOT_VERIFIED_SEED ->
        tr("local_details_super_seeding.super_seeding_was_not_turned_on_this",
            "Super-seeding was not turned on: this transfer is not a complete, verified seed. Nothing was changed.")
    LocalSuperSeedingOutcome.UNCONFIRMED ->
        tr("local_details_super_seeding.the_engine_did_not_confirm_the_super",
            "The engine did not confirm the super-seeding change. Refresh before another change; nothing was retried.")
    LocalSuperSeedingOutcome.NOT_FOUND -> tr("common.this_transfer_is_no_longer_on_this_2",
        "This transfer is no longer on this device. Nothing was changed.")
}
