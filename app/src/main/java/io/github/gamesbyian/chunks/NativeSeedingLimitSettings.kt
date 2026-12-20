package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import io.github.gamesbyian.chunks.rpc.SeedingLimitField
import io.github.gamesbyian.chunks.rpc.SeedingLimitTarget
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation
import java.math.BigDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The client's own seeding limits and the action it takes at them. A limit can always be turned
 * off; it can be set or tightened only when the client's action does not remove transfers.
 */
@Composable
internal fun NativeSeedingLimitSettings(
    label: String, kind: String, editor: ClientSeedingLimitEditor,
    /** MF31: how the confirmed client limits combine with Chunks Smart Seeding here; null when not offered. */
    explain: (suspend (NativeSeedingLimits) -> EffectiveSeedingExplanation.Explanation?)? = null,
    ownerCurrent: () -> Boolean = { true },
    load: suspend () -> NativeSeedingLimits?
) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var limits by remember(editor) { mutableStateOf<NativeSeedingLimits?>(null) }
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    var reviewedAuthority by remember(editor) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    var imported by remember(editor) { mutableStateOf<SeedingLimitTarget?>(null) }
    var editing by remember(editor) { mutableStateOf<SeedingLimitField?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    var explanation by remember(editor) { mutableStateOf<EffectiveSeedingExplanation.Explanation?>(null) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    LaunchedEffect(editor, refresh) {
        loading = true
        limits = null
        reviewedAuthority = null
        editing = null
        imported = null
        explanation = null
        try {
            val witness = guard.capture()
            limits = withTimeoutOrNull(45_000) { load() }?.takeIf { witness.current() }
            reviewedAuthority = witness
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            limits = null // The reply may contain private account information.
        } finally {
            loading = false
        }
        val confirmed = limits ?: return@LaunchedEffect
        explanation = try {
            explain?.let { withTimeoutOrNull(45_000) { it(confirmed) } }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null // An explanation is optional; the confirmed limits above stay shown.
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$kind · Seeding limits", style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> "Changing this client's seeding limit…"
            loading -> "Reading this client's seeding limits…"
            limits != null && reviewedAuthority?.current() == true -> "Seeding limits confirmed by this client."
            else -> "Could not confirm seeding limits for this client."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = limits?.takeIf { reviewedAuthority?.current() == true }
        current?.let {
            CopyableClientSettingValues(editor, seedingLimitLines(it), "Copy seeding limits") {
                reviewedAuthority?.current() == true && limits === current && !loading && !applying
            }
        }
        if (current != null) Text("Chunks Smart Seeding rules are separate. When both apply, whichever limit is " +
            "reached first acts.", style = MaterialTheme.typography.bodySmall)
        if (current != null) explanation?.let { combined ->
            Text("With the Chunks default for this client", style = MaterialTheme.typography.titleSmall)
            combined.lines.forEach { Text(it.text, style = MaterialTheme.typography.bodySmall) }
            combined.findings.forEach { finding ->
                Text((if (finding.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION) "Warning: " else "Note: ") +
                    finding.text, style = MaterialTheme.typography.bodySmall,
                    color = if (finding.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
            Text("Seeding rules matched by tracker can differ per transfer.", style = MaterialTheme.typography.bodySmall)
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        if (current != null && !loading && !applying) {
            if (field == null) {
                PortableSeedingLimits.client(kind)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableSeedingLimits.capture(current),
                        transferLabel = "Transfer seeding limits",
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableSeedingLimits.review(current, key, value) != null },
                        onReview = { draft ->
                            PortableSeedingLimits.review(current, draft.key, draft.value)?.let { (choice, target) ->
                                result = null
                                imported = target
                                editing = choice
                            }
                        }) { reviewedAuthority?.current() == true && limits === current && editing == null && !loading && !applying }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SeedingLimitField.entries.filter { ClientSeedingLimitEditor.present(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; imported = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${seedingFieldName(candidate)}") }
                    }
                }
            } else {
                SeedingLimitReview(label, current, field, imported, explain, onCancel = { editing = null }) { target ->
                    guard.start(scope, reviewedAuthority,
                        stillReviewed = { !applying && !loading && limits === current && editing == field },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            result = seedingOutcomeText(seedingFieldName(field), outcome)
                            editing = null
                            imported = null
                            loading = true
                            refresh++
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh seeding limits") }
    }
}

@Composable
private fun SeedingLimitReview(
    label: String, reviewed: NativeSeedingLimits, field: SeedingLimitField, imported: SeedingLimitTarget?,
    explain: (suspend (NativeSeedingLimits) -> EffectiveSeedingExplanation.Explanation?)?,
    onCancel: () -> Unit, onApply: (SeedingLimitTarget) -> Unit
) {
    var draft by remember(field) { mutableStateOf("") }
    var target by remember(reviewed, field, imported) { mutableStateOf(imported) }
    val chosen = target
    if (chosen == null) {
        val proposed: SeedingLimitTarget? = if (field == SeedingLimitField.RATIO)
            draft.toBigDecimalOrNull()?.let { SeedingLimitTarget.Ratio(it) }
        else draft.toLongOrNull()?.let { SeedingLimitTarget.Minutes(it) }
        val refusal = proposed?.let { ClientSeedingLimitEditor.representable(reviewed, field, it) }
        if (reviewed.action.removes) {
            Text("This client removes transfers that reach a limit, so Chunks only offers turning this limit off. " +
                "Change the client's action in the client first to set a limit here.")
        } else {
            OutlinedTextField(value = draft,
                onValueChange = { value ->
                    draft = if (field == SeedingLimitField.RATIO) value.filter { it.isDigit() || it == '.' }.take(7)
                        else value.filter(Char::isDigit).take(6)
                },
                label = { Text(if (field == SeedingLimitField.RATIO) "New ratio limit (for example 1.5)"
                    else "New ${seedingFieldName(field)} (minutes)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType =
                    if (field == SeedingLimitField.RATIO) KeyboardType.Decimal else KeyboardType.Number),
                modifier = Modifier.fillMaxWidth())
            if (proposed != null && refusal != null) Text(refusal, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!reviewed.action.removes) Button(onClick = { target = proposed }, enabled = proposed != null && refusal == null,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Review limit") }
            if (reviewed.storesDisabledLimits && !reviewed.action.removes &&
                ClientSeedingLimitEditor.satisfies(reviewed, field, SeedingLimitTarget.Off)) {
                val stored = when (proposed) {
                    is SeedingLimitTarget.Ratio -> proposed.copy(keepOff = true)
                    is SeedingLimitTarget.Minutes -> proposed.copy(keepOff = true)
                    else -> null
                }
                OutlinedButton(onClick = { target = stored }, enabled = stored != null &&
                    ClientSeedingLimitEditor.representable(reviewed, field, stored) == null &&
                    !ClientSeedingLimitEditor.satisfies(reviewed, field, stored),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review value and keep off") }
            }
            OutlinedButton(onClick = { target = SeedingLimitTarget.Off },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Review off") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    } else {
        val value = when (chosen) {
            SeedingLimitTarget.Off -> "off"
            is SeedingLimitTarget.Ratio -> chosen.value.stripTrailingZeros().toPlainString()
            is SeedingLimitTarget.Minutes -> "${chosen.minutes} minutes"
        }
        val consequence = if (chosen == SeedingLimitTarget.Off) "" else
            " The client ${actionVerb(reviewed.action)} any transfer that has already reached it."
        if (chosen.keepOff) Text("Store $value for the ${seedingFieldName(field)} on $label? The limit will stay off.")
        else Text("Set the ${seedingFieldName(field)} on $label to $value? This changes the client itself and applies to " +
            "every transfer on it, not only those added with Chunks.$consequence")
        // Try a change: the combined explanation as it would read after this edit; nothing is sent.
        var preview by remember(chosen) { mutableStateOf<EffectiveSeedingExplanation.Explanation?>(null) }
        LaunchedEffect(chosen) {
            preview = try {
                explain?.invoke(ClientSeedingLimitEditor.simulate(reviewed, field, chosen))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
        preview?.let { after ->
            Text("If applied, with the Chunks default for this client", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            after.lines.forEach { Text(it.text, style = MaterialTheme.typography.bodySmall) }
            after.findings.forEach { finding ->
                val unsafe = finding.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION
                Text((if (unsafe) "Warning: " else "Note: ") + finding.text, style = MaterialTheme.typography.bodySmall,
                    color = if (unsafe) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

internal fun seedingLimitLines(limits: NativeSeedingLimits): List<String> = buildList {
    limits.ratio?.let { add(if (it.enabled) "Ratio limit · ${ratioText(it.value)}"
        else if (it.value.signum() > 0) "Ratio limit off (saved ${ratioText(it.value)})" else "Ratio limit off") }
    fun minutes(name: String, value: NativeSeedingLimits.Minutes) = when {
        value.enabled -> "$name · ${value.minutes} min"
        value.minutes > 0 -> "$name off (saved ${value.minutes} min)"
        else -> "$name off"
    }
    limits.seedingMinutes?.let { add(minutes("Seeding time limit", it)) }
    limits.idleMinutes?.let { add(minutes("Inactive seeding limit", it)) }
    add("At a limit the client " + when (limits.action) {
        SeedLimitAction.STOP -> "stops the transfer"
        SeedLimitAction.SUPER_SEED -> "switches the transfer to super-seeding"
        SeedLimitAction.REMOVE_JOB -> "removes the transfer (files kept)"
        SeedLimitAction.REMOVE_JOB_AND_DATA -> "removes the transfer and its files"
        SeedLimitAction.UNKNOWN -> "takes an action Chunks does not recognise"
    })
}

private fun ratioText(value: BigDecimal) = value.stripTrailingZeros().toPlainString()

private fun actionVerb(action: SeedLimitAction) = when (action) {
    SeedLimitAction.STOP -> "stops"
    SeedLimitAction.SUPER_SEED -> "switches to super-seeding"
    else -> "acts on"
}

private fun seedingFieldName(field: SeedingLimitField): String = when (field) {
    SeedingLimitField.RATIO -> "ratio limit"
    SeedingLimitField.SEEDING_TIME -> "seeding time limit"
    SeedingLimitField.IDLE_TIME -> "inactive seeding limit"
}

private fun seedingOutcomeText(name: String, outcome: SettingEditOutcome<NativeSeedingLimits>): String = when (outcome) {
    is SettingEditOutcome.Verified -> "Changed: the client now reports the new $name."
    is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that $name."
    is SettingEditOutcome.ChangedSinceReview ->
        "No change sent: the client's seeding limits changed since you reviewed them. Check the current values."
    is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
    is SettingEditOutcome.Pending ->
        "The client accepted the request but does not yet report exactly the new $name. Check before trying again."
    is SettingEditOutcome.Uncertain ->
        "Not confirmed: the client may have changed the $name. Check the current values before trying again."
}
