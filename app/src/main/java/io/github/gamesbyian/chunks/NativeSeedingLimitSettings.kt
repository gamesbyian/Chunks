package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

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
        Text(tr("native_seeding_limit_settings.seeding_limits", "{kind} · Seeding limits", kind), style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> tr("native_seeding_limit_settings.changing_this_clients_seeding_limit", "Changing this client's seeding limit…")
            loading -> tr("native_seeding_limit_settings.reading_this_clients_seeding_limits", "Reading this client's seeding limits…")
            limits != null && reviewedAuthority?.current() == true -> tr("native_seeding_limit_settings.seeding_limits_confirmed_by_this_client",
                "Seeding limits confirmed by this client.")
            else -> tr("native_seeding_limit_settings.could_not_confirm_seeding_limits_for_this",
                "Could not confirm seeding limits for this client.")
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = limits?.takeIf { reviewedAuthority?.current() == true }
        current?.let {
            CopyableClientSettingValues(editor, seedingLimitLines(it), tr("native_seeding_limit_settings.copy_seeding_limits",
                "Copy seeding limits")) {
                reviewedAuthority?.current() == true && limits === current && !loading && !applying
            }
        }
        if (current != null) Text(tr("native_seeding_limit_settings.chunks_smart_seeding_rules_are_separate_when",
            "Chunks Smart Seeding rules are separate. When both apply, whichever limit is reached first acts."), style = MaterialTheme.typography.bodySmall)
        if (current != null) explanation?.let { combined ->
            Text(tr("native_seeding_limit_settings.with_the_chunks_default_for_this_client", "With the Chunks default for this client"), style = MaterialTheme.typography.titleSmall)
            combined.lines.forEach { Text(it.text, style = MaterialTheme.typography.bodySmall) }
            combined.findings.forEach { finding ->
                Text((if (finding.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION) tr("common.warning",
                    "Warning: ") else tr("common.note",
                    "Note: ")) +
                    finding.text, style = MaterialTheme.typography.bodySmall,
                    color = if (finding.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
            Text(tr("native_seeding_limit_settings.seeding_rules_matched_by_tracker_can_differ",
                "Seeding rules matched by tracker can differ per transfer."), style = MaterialTheme.typography.bodySmall)
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        if (current != null && !loading && !applying) {
            if (field == null) {
                NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.SEEDING)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableSeedingLimits.capture(current),
                        transferLabel = tr("native_seeding_limit_settings.transfer_seeding_limits", "Transfer seeding limits"),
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
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_seeding_limit_settings.change",
                                "Change {seedingFieldName}",
                                seedingFieldName(candidate))) }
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
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("common.refresh_seeding_limits",
                "Refresh seeding limits")) }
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
            Text(tr("native_seeding_limit_settings.this_client_removes_transfers_that_reach_a",
                "This client removes transfers that reach a limit, so Chunks only offers turning this limit off. Change the client's " +
                "action in the client first to set a limit here."))
        } else {
            OutlinedTextField(value = draft,
                onValueChange = { value ->
                    draft = if (field == SeedingLimitField.RATIO) value.filter { it.isDigit() || it == '.' }.take(7)
                        else value.filter(Char::isDigit).take(6)
                },
                label = { Text(if (field == SeedingLimitField.RATIO) tr("native_seeding_limit_settings.new_ratio_limit_for_example_1_5",
                    "New ratio limit (for example 1.5)")
                    else tr("native_seeding_limit_settings.new_minutes", "New {seedingFieldName} (minutes)", seedingFieldName(field))) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType =
                    if (field == SeedingLimitField.RATIO) KeyboardType.Decimal else KeyboardType.Number),
                modifier = Modifier.fillMaxWidth())
            if (proposed != null && refusal != null) Text(refusal, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!reviewed.action.removes) Button(onClick = { target = proposed }, enabled = proposed != null && refusal == null,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_limit", "Review limit")) }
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
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_seeding_limit_settings.review_value_and_keep_off",
                        "Review value and keep off")) }
            }
            OutlinedButton(onClick = { target = SeedingLimitTarget.Off },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_seeding_limit_settings.review_off", "Review off")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    } else {
        val value = when (chosen) {
            SeedingLimitTarget.Off -> tr("common.off_2", "off")
            is SeedingLimitTarget.Ratio -> chosen.value.stripTrailingZeros().toPlainString()
            is SeedingLimitTarget.Minutes -> tr("native_seeding_limit_settings.minutes", "{minutes} minutes", chosen.minutes)
        }
        val consequence = if (chosen == SeedingLimitTarget.Off) "" else
            tr("native_seeding_limit_settings.the_client_any_transfer_that_has_already",
                " The client {actionVerb} any transfer that has already reached it.",
                actionVerb(reviewed.action))
        if (chosen.keepOff) Text(tr("native_seeding_limit_settings.store_for_the_on_the_limit_will",
            "Store {value} for the {seedingFieldName} on {label}? The limit will stay off.",
            value, seedingFieldName(field), label))
        else Text(tr("native_seeding_limit_settings.set_the_on_to_this_changes_the",
            "Set the {seedingFieldName} on {label} to {value}? This changes the client itself and applies to every transfer on it, " +
            "not only those added with Chunks.{consequence}",
            seedingFieldName(field), label, value, consequence))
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
            Text(tr("native_seeding_limit_settings.if_applied_with_the_chunks_default_for",
                "If applied, with the Chunks default for this client"), style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            after.lines.forEach { Text(it.text, style = MaterialTheme.typography.bodySmall) }
            after.findings.forEach { finding ->
                val unsafe = finding.conflict == EffectiveSeedingExplanation.Conflict.UNSAFE_SEEDING_REDUCTION
                Text((if (unsafe) tr("common.warning", "Warning: ") else tr("common.note", "Note: ")) + finding.text, style = MaterialTheme.typography.bodySmall,
                    color = if (unsafe) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_change",
                "Apply change")) }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}

internal fun seedingLimitLines(limits: NativeSeedingLimits): List<String> = buildList {
    limits.ratio?.let { add(if (it.enabled) tr("native_seeding_limit_settings.ratio_limit",
        "Ratio limit · {ratioText}",
        ratioText(it.value))
        else if (it.value.signum() > 0) tr("native_seeding_limit_settings.ratio_limit_off_saved",
            "Ratio limit off (saved {ratioText})",
            ratioText(it.value)) else tr("native_seeding_limit_settings.ratio_limit_off",
            "Ratio limit off")) }
    fun minutes(name: String, value: NativeSeedingLimits.Minutes) = when {
        value.enabled -> "$name · ${value.minutes} min"
        value.minutes > 0 -> tr("native_seeding_limit_settings.off_saved_min", "{name} off (saved {minutes} min)", name, value.minutes)
        else -> tr("native_seeding_limit_settings.off", "{name} off", name)
    }
    limits.seedingMinutes?.let { add(minutes(tr("common.seeding_time_limit", "Seeding time limit"), it)) }
    limits.idleMinutes?.let { add(minutes(tr("native_seeding_limit_settings.inactive_seeding_limit", "Inactive seeding limit"), it)) }
    add(tr("native_seeding_limit_settings.at_a_limit_the_client", "At a limit the client {action}", when (limits.action) {
        SeedLimitAction.STOP -> tr("native_seeding_limit_settings.stops_the_transfer", "stops the transfer")
        SeedLimitAction.SUPER_SEED -> tr("native_seeding_limit_settings.switches_the_transfer_to_super_seeding",
            "switches the transfer to super-seeding")
        SeedLimitAction.REMOVE_JOB -> tr("native_seeding_limit_settings.removes_the_transfer_files_kept",
            "removes the transfer (files kept)")
        SeedLimitAction.REMOVE_JOB_AND_DATA -> tr("native_seeding_limit_settings.removes_the_transfer_and_its_files",
            "removes the transfer and its files")
        SeedLimitAction.UNKNOWN -> tr("native_seeding_limit_settings.takes_an_action_chunks_does_not_recognise",
            "takes an action Chunks does not recognise")
    }))
}

private fun ratioText(value: BigDecimal) = value.stripTrailingZeros().toPlainString()

private fun actionVerb(action: SeedLimitAction) = when (action) {
    SeedLimitAction.STOP -> tr("common.stops", "stops")
    SeedLimitAction.SUPER_SEED -> tr("common.switches_to_super_seeding", "switches to super-seeding")
    else -> tr("native_seeding_limit_settings.acts_on", "acts on")
}

private fun seedingFieldName(field: SeedingLimitField): String = when (field) {
    SeedingLimitField.RATIO -> tr("native_seeding_limit_settings.ratio_limit_2", "ratio limit")
    SeedingLimitField.SEEDING_TIME -> tr("native_seeding_limit_settings.seeding_time_limit", "seeding time limit")
    SeedingLimitField.IDLE_TIME -> tr("native_seeding_limit_settings.inactive_seeding_limit_2", "inactive seeding limit")
}

private fun seedingOutcomeText(name: String, outcome: SettingEditOutcome<NativeSeedingLimits>): String = when (outcome) {
    is SettingEditOutcome.Verified -> tr("common.changed_the_client_now_reports_the_new",
        "Changed: the client now reports the new {name}.",
        name)
    is SettingEditOutcome.Unchanged -> tr("common.no_change_sent_the_client_already_reports",
        "No change sent: the client already reports that {name}.",
        name)
    is SettingEditOutcome.ChangedSinceReview ->
        tr("native_seeding_limit_settings.no_change_sent_the_clients_seeding_limits",
            "No change sent: the client's seeding limits changed since you reviewed them. Check the current values.")
    is SettingEditOutcome.Refused -> tr("common.no_change_sent", "No change sent: {removeSuffix}.", outcome.reason.removeSuffix("."))
    is SettingEditOutcome.Pending ->
        tr("common.the_client_accepted_the_request_but_does",
            "The client accepted the request but does not yet report exactly the new {name}. Check before trying again.",
            name)
    is SettingEditOutcome.Uncertain ->
        tr("common.not_confirmed_the_client_may_have_changed",
            "Not confirmed: the client may have changed the {name}. Check the current values before trying again.",
            name)
}
