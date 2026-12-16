package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What one tap reads: the transfer's frozen assignment, whether rules act here, and the client's own limits. */
internal data class ProtocolSeedingFacts(
    val assignment: SeedingController.Assignment?,
    val enforced: Boolean,
    val limits: NativeSeedingLimits?,
    val bandwidth: NativeBandwidth?,
    /** False where the client has no native seeding limits at all (rTorrent), so none is "missing". */
    val limitsSupported: Boolean = true
)

/**
 * Transfer Details (MF31): which seeding limits govern this exact remote transfer, combining the
 * policy Smart Seeding froze for it with the client's own limits. Nothing is read until the person
 * asks, and nothing is ever changed here.
 */
@Composable
internal fun ProtocolSeedingExplanation(hash: String, clientLabel: String, load: suspend () -> ProtocolSeedingFacts?) {
    var open by remember(hash) { mutableStateOf(false) }
    var loading by remember(hash) { mutableStateOf(false) }
    var facts by remember(hash) { mutableStateOf<ProtocolSeedingFacts?>(null) }
    var failed by remember(hash) { mutableStateOf(false) }
    LaunchedEffect(open, hash) {
        if (!open) return@LaunchedEffect
        loading = true
        failed = false
        facts = try {
            withTimeoutOrNull(45_000) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        failed = facts == null
        loading = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (open) "Hide seeding limits" else "Why these seeding limits?")
        }
        if (!open) return@Column
        Text(when {
            loading -> "Reading this transfer's seeding limits…"
            failed -> "Could not confirm the seeding limits for this transfer."
            else -> "Seeding limits for this transfer on $clientLabel."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = facts ?: return@Column
        protocolSeedingLines(clientLabel, current).forEach { (warning, text) ->
            Text(text, style = MaterialTheme.typography.bodySmall,
                color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Pure presentation of [facts]; the Boolean marks a warning. */
internal fun protocolSeedingLines(clientLabel: String, facts: ProtocolSeedingFacts): List<Pair<Boolean, String>> = buildList {
    val assignment = facts.assignment
    val policy = assignment?.policy
    if (!facts.enforced) add(false to "Smart Seeding is off for $clientLabel, so Chunks does not stop this transfer.")
    if (policy == null) {
        add(false to if (assignment == null) "Smart Seeding has not chosen a policy for this transfer yet."
            else "This transfer was here before Smart Seeding started, so no Chunks rule manages it.")
        // The client's own limits still apply to it.
        val clientOnly = EffectiveSeedingExplanation.explain(
            SeedingResolution(io.github.gamesbyian.chunks.seeding.SeedingPolicy(), SeedingResolution.Source.DEFAULT, null,
                emptyList()), clientLabel, facts.limits, facts.bandwidth)
        clientOnly.lines.filter { it.source == EffectiveSeedingExplanation.Source.CLIENT_LIMIT }.forEach { add(false to it.text) }
        clientOnly.findings.filter { it.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION }
            .forEach { add(true to "Warning: " + it.text) }
        return@buildList
    }
    val explanation = EffectiveSeedingExplanation.explain(
        SeedingResolution(policy, assignment.source ?: SeedingResolution.Source.DEFAULT, assignment.ruleId, assignment.reasons,
            assignment.conflicts),
        clientLabel, facts.limits, facts.bandwidth)
    explanation.lines.forEach { add(false to it.text) }
    explanation.findings.forEach { finding ->
        val unsafe = finding.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION
        add(unsafe to (if (unsafe) "Warning: " else "Note: ") + finding.text)
    }
    assignment.reasons.forEach { add(false to "Why: $it") }
    if (assignment.capPending) add(true to "Upload limit unconfirmed. Chunks will check it without resending it.")
    assignment.stoppedByRule?.let { add(false to "Stopped by its Chunks rule ($it).") }
    if (!facts.limitsSupported) add(false to "$clientLabel has no seeding limits of its own; only Chunks rules stop seeding here.")
    else if (facts.limits == null) add(false to "$clientLabel's own limits could not be read, so only Chunks' side is shown.")
}

/** Reads for one exact remote profile and transfer, off the main thread. */
internal suspend fun loadProtocolSeedingFacts(
    context: android.content.Context, profileId: String, hash: String, client: io.github.gamesbyian.chunks.rpc.TorrentClient
): ProtocolSeedingFacts = loadSeedingFacts(context,
    io.github.gamesbyian.chunks.seeding.RemoteSeeding.protocolEnvironment(profileId), hash, client)

/** Reads for one exact Smart Seeding [environment] (protocol profile or authenticated rTorrent account). */
internal suspend fun loadSeedingFacts(
    context: android.content.Context, environment: String, hash: String, client: io.github.gamesbyian.chunks.rpc.TorrentClient,
    limitsSupported: Boolean = true
): ProtocolSeedingFacts {
    val (assignment, enforced) = withContext(Dispatchers.IO) {
        io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore(context, environment).get(hash.lowercase()) to
            io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch(context).enabled(environment)
    }
    suspend fun <T> optional(read: suspend () -> T): T? = try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null // Each client read is optional; the explanation says what is missing.
    }
    return ProtocolSeedingFacts(assignment, enforced,
        if (limitsSupported) optional { client.nativeSeedingLimits() } else null,
        optional { client.nativeBandwidth() }, limitsSupported)
}
