package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingConditionInput
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingRuleEdit
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.routing.RoutingFallback
import io.github.gamesbyian.chunks.routing.canonicalHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** One configured exact environment a rule may name (Local or a saved client). */
internal data class SmartRoutingTargetChoice(val environmentId: String, val label: String)

/**
 * Options > Smart Routing. Rules map a content kind (classified offline from
 * the source's own file names) to ONE exact configured client. Rules only
 * propose a target in Add; nothing is added, moved or started from here.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SmartRoutingSettingsScreen(
    targets: List<SmartRoutingTargetChoice>,
    onBack: () -> Unit,
    storeFactory: (android.content.Context) -> SmartRoutingPolicyStore = { SmartRoutingPolicyStore(it) }
) {
    val context = LocalContext.current
    val store = remember(context) { storeFactory(context) }
    val scope = rememberCoroutineScope()
    var read by remember { mutableStateOf<SmartRoutingPolicyStore.Read?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var draftKind by remember { mutableStateOf<SmartRoutingPreview.Kind?>(null) }
    var draftConfidence by remember { mutableStateOf("60") }
    var draftTarget by remember { mutableStateOf<String?>(null) }
    var conditions by remember { mutableStateOf<List<RoutingCondition>>(emptyList()) }
    var extraCondition by remember { mutableStateOf<SmartRoutingConditionInput?>(null) }
    var extraValue by remember { mutableStateOf("") }
    var editingRuleId by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var tryText by remember { mutableStateOf("") }
    var tryAlias by remember { mutableStateOf("") }
    var tryTracker by remember { mutableStateOf("") }
    var trySize by remember { mutableStateOf("") }
    var tryPrivate by remember { mutableStateOf<Boolean?>(null) }

    fun resetDraft() {
        editingRuleId = null
        draftKind = null
        draftConfidence = "60"
        draftTarget = null
        conditions = emptyList()
        extraCondition = null
        extraValue = ""
    }

    suspend fun reload() { read = withContext(Dispatchers.IO) { store.read() } }
    LaunchedEffect(store) { reload() }

    fun save(
        onSaved: () -> Unit = {},
        transform: (SmartRoutingPolicyStore.Policy) -> SmartRoutingPolicyStore.Policy
    ) {
        // One in-flight write per screen. Otherwise rapid taps can reuse an old revision,
        // lose the second edit, and let an older completion replace newer UI state.
        if (saving) return
        val ready = read as? SmartRoutingPolicyStore.Read.Ready ?: return
        saving = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    store.save(ready.revision, transform(ready.policy))
                }
                notice = when (result) {
                    SmartRoutingPolicyStore.Save.SAVED -> null
                    SmartRoutingPolicyStore.Save.STALE_REVISION ->
                        tr("smart_routing_settings_screen.rules_changed_elsewhere_showing_the_latest",
                            "Rules changed elsewhere; showing the latest.")
                    else -> tr("smart_routing_settings_screen.could_not_save_smart_routing_rules", "Could not save Smart Routing rules.")
                }
                reload()
                if (result == SmartRoutingPolicyStore.Save.SAVED) onSaved()
            } finally {
                saving = false
            }
        }
    }

    /** Priorities follow the displayed order: first rule wins. */
    fun reprioritized(rules: List<SmartRoutingPreview.Rule>) =
        rules.mapIndexed { i, r -> r.copy(priority = rules.size - i) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
        Text(tr("common.smart_routing", "Smart Routing"), style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() })
        Text(tr("smart_routing_settings_screen.use_ordered_rules_to_suggest_a_client",
            "Use ordered rules to suggest a client from the transfer’s name and available metainfo. Add still requires your " +
            "confirmation."),
            style = MaterialTheme.typography.bodyMedium)
        when (val current = read) {
            null -> Text(tr("common.loading", "Loading…"))
            SmartRoutingPolicyStore.Read.Unavailable ->
                Text(tr("smart_routing_settings_screen.smart_routing_settings_could_not_be_read",
                    "Smart Routing settings could not be read. They were left unchanged."),
                    color = ChunksColors.Yellow)
            is SmartRoutingPolicyStore.Read.Ready -> {
                val policy = current.policy
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = policy.enabled, enabled = !saving, role = Role.Switch,
                    onValueChange = { on -> save { it.copy(enabled = on) } }
                ).testTag("chunks.smart_routing.enabled"), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("smart_routing_settings_screen.suggest_a_client_in_add", "Suggest a client in Add"), Modifier.weight(1f))
                    ChunksSwitch(identity = "routing-suggest", checked = policy.enabled, onCheckedChange = null)
                }
                // Explicit, separate opt-in. Choosing a target is a draft edit; Add
                // still needs the person's tap and re-checks the exact client.
                if (policy.enabled) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = policy.autoSelect, enabled = !saving, role = Role.Switch,
                    onValueChange = { on -> save { it.copy(autoSelect = on) } }
                ).testTag("chunks.smart_routing.auto_select"), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr("smart_routing_settings_screen.pre_select_the_suggested_client", "Pre-select the suggested client"))
                        Text(tr("smart_routing_settings_screen.add_still_waits_for_your_tap_your",
                            "Add still waits for your tap. Your own choice always wins."),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    ChunksSwitch(identity = "routing-preselect", checked = policy.autoSelect, onCheckedChange = null)
                }
                if (policy.enabled) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = policy.leaveInPlace, enabled = !saving, role = Role.Switch,
                    onValueChange = { on -> save { it.copy(leaveInPlace = on) } }
                ), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr("smart_routing_settings_screen.leave_existing_jobs_where_they_are", "Leave existing jobs where they are"))
                        Text(tr("smart_routing_settings_screen.skip_move_suggestions_when_metadata_arrives_you",
                            "Skip Move suggestions when metadata arrives. You can still move a job manually."),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    ChunksSwitch(identity = "routing-leave", checked = policy.leaveInPlace, onCheckedChange = null)
                }
                val labels = targets.associate { it.environmentId to it.label }
                StandingRouteList(labels, current.revision)
                LateRouteGrantList(labels)
                if (policy.rules.isEmpty()) Text(tr("smart_routing_settings_screen.no_rules_yet", "No rules yet."),
                    style = MaterialTheme.typography.bodySmall)
                policy.rules.forEachIndexed { index, rule ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${index + 1}. " + (rule.kind?.let(SmartRoutingAddSuggestion::kindLabel) ?: tr("common.matching_conditions",
                                "Matching conditions")) + " → " +
                                (labels[rule.targetEnvironmentId] ?: tr("smart_routing_settings_screen.a_client_that_is_no_longer_set",
                                    "A client that is no longer set up")),
                                style = MaterialTheme.typography.titleSmall)
                            if (rule.kind != null) Text(tr("smart_routing_settings_screen.minimum_classification_confidence",
                                "Minimum classification confidence · {minimumConfidence}%",
                                rule.minimumConfidence),
                                style = MaterialTheme.typography.bodySmall)
                            rule.conditions.forEach { condition ->
                                SmartRoutingConditionInput.from(condition)?.let { (type, value) ->
                                    Text("${type.label} · $value", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            ExportSmartRoutingTemplate(rule)
                            ResponsiveActionGroup { cell ->
                                OutlinedButton(onClick = {
                                    editingRuleId = rule.id
                                    draftKind = rule.kind
                                    draftConfidence = rule.minimumConfidence.toString()
                                    conditions = rule.conditions
                                    extraCondition = null
                                    extraValue = ""
                                    draftTarget = rule.targetEnvironmentId.takeIf { id ->
                                        targets.any { it.environmentId == id }
                                    }
                                    notice = null
                                }, enabled = !saving, modifier = cell.heightIn(min = 48.dp)) {
                                    Text(tr("common.edit", "Edit"))
                                }
                                OutlinedButton(onClick = { save { p ->
                                    val list = p.rules.toMutableList()
                                    if (index > 0) { list.add(index - 1, list.removeAt(index)) }
                                    p.copy(rules = reprioritized(list))
                                } }, enabled = !saving && index > 0,
                                    modifier = cell.heightIn(min = 48.dp)) { Text(tr("common.up", "Up")) }
                                OutlinedButton(onClick = { save { p ->
                                    val list = p.rules.toMutableList()
                                    if (index < list.lastIndex) { list.add(index + 1, list.removeAt(index)) }
                                    p.copy(rules = reprioritized(list))
                                } }, enabled = !saving && index < policy.rules.lastIndex,
                                    modifier = cell.heightIn(min = 48.dp)) { Text(tr("common.down", "Down")) }
                                OutlinedButton(onClick = {
                                    save(onSaved = {
                                        if (editingRuleId == rule.id) resetDraft()
                                    }) { p ->
                                        p.copy(rules = reprioritized(p.rules.filterNot { it.id == rule.id }))
                                    }
                                }, enabled = !saving,
                                    modifier = cell.heightIn(min = 48.dp)) { Text(tr("common.remove", "Remove")) }
                            }
                        }
                    }
                }
                Text(tr("smart_routing_settings_screen.when_no_rule_matches", "When no rule matches"), style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = policy.fallback == RoutingFallback.Ask,
                        onClick = { save { it.copy(fallback = RoutingFallback.Ask) } }, enabled = !saving,
                        label = { Text(tr("smart_routing_settings_screen.ask_in_add", "Ask in Add")) }, modifier = Modifier.heightIn(min = 48.dp))
                    targets.forEach { target ->
                        FilterChip(selected = policy.fallbackEnvironmentId == target.environmentId,
                            onClick = { save { it.copy(fallback = RoutingFallback.Target(EnvironmentId(target.environmentId))) } },
                            enabled = !saving, label = { Text(tr("smart_routing_settings_screen.use", "Use {targetLabel}", target.label)) }, modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
                if (policy.fallbackEnvironmentId?.let { it !in labels } == true) {
                    Text(tr("smart_routing_settings_screen.the_saved_fallback_client_is_unavailable_add",
                        "The saved fallback client is unavailable. Add will ask."), style = MaterialTheme.typography.bodySmall)
                }
                // Test/explain: pure and offline, it never adds, moves or saves anything.
                Text(tr("smart_routing_settings_screen.try_a_name", "Try a name"), style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(value = tryText, onValueChange = { tryText = it.take(20_001) },
                    label = { Text(tr("smart_routing_settings_screen.torrent_name_then_file_names_one_per",
                        "Torrent name, then file names (one per line)")) },
                    minLines = 2, modifier = Modifier.fillMaxWidth().testTag("chunks.smart_routing.try"))
                if (conditions.any { it is RoutingCondition.DisplayName } ||
                    policy.rules.any { it.conditions.any { c -> c is RoutingCondition.DisplayName } }) {
                    OutlinedTextField(value = tryAlias, onValueChange = { tryAlias = it }, singleLine = true,
                        label = { Text(tr("smart_routing_settings_screen.add_display_name_for_preview_case_sensitive",
                            "Add display name for preview (case-sensitive)")) }, modifier = Modifier.fillMaxWidth(),
                        isError = !validUniversalAddAlias(tryAlias))
                }
                if ((conditions + policy.rules.flatMap { it.conditions }).any { it is RoutingCondition.TrackerHost ||
                        it is RoutingCondition.AnyOf && it.options.first() is RoutingCondition.TrackerHost }) {
                    OutlinedTextField(value = tryTracker, onValueChange = { tryTracker = it.take(253) }, singleLine = true,
                        label = { Text(tr("smart_routing_settings_screen.tracker_hostname_for_preview", "Tracker hostname for preview")) }, modifier = Modifier.fillMaxWidth(),
                        isError = tryTracker.isNotBlank() && canonicalHost(tryTracker.trim()) == null)
                }
                if (conditions.any { it is RoutingCondition.MinimumBytes || it is RoutingCondition.MaximumBytes } ||
                    policy.rules.any { it.conditions.any { c -> c is RoutingCondition.MinimumBytes || c is RoutingCondition.MaximumBytes } }) {
                    OutlinedTextField(value = trySize, onValueChange = { trySize = it.filter(Char::isDigit).take(19) }, singleLine = true,
                        label = { Text(tr("smart_routing_settings_screen.torrent_size_in_bytes_for_preview",
                            "Torrent size in bytes for preview")) }, modifier = Modifier.fillMaxWidth(),
                        isError = trySize.isNotBlank() && trySize.toLongOrNull() == null)
                }
                if ((conditions + policy.rules.flatMap { it.conditions }).any { it is RoutingCondition.PrivateTorrent }) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(null to tr("smart_routing_settings_screen.privacy_not_known", "Privacy not known"), true to tr("smart_routing_settings_screen.try_as_private", "Try as private"), false to tr("smart_routing_settings_screen.try_as_public",
                            "Try as public")).forEach { (value, label) ->
                            FilterChip(selected = tryPrivate == value, onClick = { tryPrivate = value },
                                label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                }
                SmartRoutingAddSuggestion.explain(policy, tryText, targets.map { it.environmentId to it.label },
                    trackerHosts = canonicalHost(tryTracker.trim())?.let(::listOf), sizeBytes = trySize.toLongOrNull(),
                    displayName = tryAlias, privateTorrent = tryPrivate)?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("chunks.smart_routing.try_result"))
                }
                if (tryText.isNotBlank() && tryText.length <= 20_000 && policy.rules.isNotEmpty())
                    RoutingRuleReasons(policy, tryText, labels, tryTracker, trySize, tryAlias, tryPrivate)
                Text(if (editingRuleId == null) tr("common.new_rule", "New rule") else tr("smart_routing_settings_screen.edit_rule", "Edit rule"),
                    style = MaterialTheme.typography.titleMedium)
                if (editingRuleId != null || draftKind != null || draftTarget != null || conditions.isNotEmpty() || extraCondition != null) {
                    OutlinedButton(onClick = ::resetDraft, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (editingRuleId == null) tr("smart_routing_settings_screen.discard_draft", "Discard draft") else tr("common.cancel_edit", "Cancel edit"))
                    }
                }
                PasteSmartRoutingTemplate(enabled = !saving && editingRuleId == null && draftKind == null &&
                    draftTarget == null && conditions.isEmpty() && extraCondition == null) { template ->
                    resetDraft()
                    draftKind = template.kind
                    conditions = template.conditions
                    draftConfidence = template.minimumConfidence.toString()
                    notice = null
                }
                Text(tr("smart_routing_settings_screen.content", "Content"), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = draftKind == null, onClick = { draftKind = null }, enabled = !saving,
                        label = { Text(tr("smart_routing_settings_screen.any_with_matching_conditions", "Any with matching conditions")) }, modifier = Modifier.heightIn(min = 48.dp))
                    SmartRoutingPreview.Kind.entries.forEach { kind ->
                        FilterChip(selected = draftKind == kind, onClick = { draftKind = kind },
                            enabled = !saving,
                            label = { Text(SmartRoutingAddSuggestion.kindLabel(kind)) },
                            modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                conditions.forEachIndexed { index, condition ->
                    SmartRoutingConditionInput.from(condition)?.let { (type, value) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${type.label} · $value", modifier = Modifier.weight(1f))
                            OutlinedButton(onClick = { conditions = conditions.filterIndexed { i, _ -> i != index } },
                                enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("smart_routing_settings_screen.remove_condition",
                                    "Remove condition")) }
                        }
                    }
                }
                if (conditions.size < 16) {
                    Text(tr("smart_routing_settings_screen.all_conditions_must_match", "All conditions must match"), style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmartRoutingConditionInput.entries.forEach { input ->
                            FilterChip(selected = extraCondition == input, onClick = {
                                extraCondition = if (extraCondition == input) null else input
                                extraValue = ""
                            },
                                enabled = !saving, label = { Text(input.label) }, modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                    extraCondition?.let { input ->
                        val parsed = input.parse(extraValue)
                        if (input == SmartRoutingConditionInput.PRIVATE_TORRENT) {
                            Text(tr("smart_routing_settings_screen.known_when_you_add_a_torrent_file",
                                "Known when you add a torrent file. A magnet does not say, so the rule does not match one."),
                                style = MaterialTheme.typography.bodySmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("yes" to tr("smart_routing_settings_screen.private", "Private"), "no" to tr("smart_routing_settings_screen.not_private", "Not private")).forEach { (value, label) ->
                                    FilterChip(selected = extraValue == value, onClick = { extraValue = value }, enabled = !saving,
                                        label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
                                }
                            }
                        } else OutlinedTextField(value = extraValue, onValueChange = { extraValue = it.take(256) },
                            label = { Text(if (input.takesSeveral) tr("smart_routing_settings_screen.separate_with_commas",
                                "{inputLabel} (separate with commas)",
                                input.label) else input.label) },
                            singleLine = true, isError = extraValue.isNotBlank() && parsed == null,
                            enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("chunks.smart_routing.condition_value"))
                        OutlinedButton(onClick = {
                            if (parsed != null) { conditions = conditions + parsed; extraCondition = null; extraValue = "" }
                        }, enabled = !saving && parsed != null && parsed !in conditions,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("smart_routing_settings_screen.add_condition",
                                "Add condition")) }
                    }
                }
                val threshold = draftConfidence.toIntOrNull()?.takeIf { it in 0..100 }
                if (draftKind != null) {
                    OutlinedTextField(draftConfidence, { value ->
                        if (value.length <= 3 && value.all { it in '0'..'9' }) draftConfidence = value
                    }, enabled = !saving, singleLine = true, isError = threshold == null,
                        label = { Text(tr("smart_routing_settings_screen.minimum_classification_confidence_2",
                            "Minimum classification confidence (%)")) },
                        supportingText = { Text(tr("smart_routing_settings_screen.enter_0_to_100_the_content_type",
                            "Enter 0 to 100. The content type must still match.")) },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth().testTag("chunks.smart_routing.confidence"))
                }
                Text(tr("smart_routing_settings_screen.send_to", "Send to"), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    targets.forEach { target ->
                        FilterChip(selected = draftTarget == target.environmentId,
                            onClick = { draftTarget = target.environmentId }, enabled = !saving,
                            label = { Text(target.label) }, modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                val newId = remember(policy, editingRuleId, draftTarget, draftKind, conditions, draftConfidence) {
                    "rule-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
                }
                val draftRules = remember(policy, editingRuleId, newId, draftKind, draftTarget, conditions, extraValue, draftConfidence) {
                    draftTarget?.takeIf { extraValue.isBlank() && (draftKind == null || threshold != null) }?.let { target ->
                        SmartRoutingRuleEdit.draft(policy.rules, editingRuleId, newId, draftKind, target, conditions, threshold)
                    }
                }
                if (draftRules != null && tryText.isNotBlank()) {
                    val comparison = remember(policy, draftRules, targets, tryText, tryTracker, trySize, tryAlias, tryPrivate) {
                        val destinations = targets.map { it.environmentId to it.label }
                        val hosts = canonicalHost(tryTracker.trim())?.let(::listOf)
                        fun result(rules: List<SmartRoutingPreview.Rule>) = SmartRoutingAddSuggestion.explain(
                            policy.copy(enabled = true, rules = rules), tryText, destinations, hosts, trySize.toLongOrNull(), tryAlias, tryPrivate)
                        result(policy.rules) to result(draftRules)
                    }
                    Text(tr("smart_routing_settings_screen.test_before_saving", "Test before saving"), style = MaterialTheme.typography.titleSmall)
                    Text(tr("smart_routing_settings_screen.using_the_sample_above_with_routing_enabled",
                        "Using the sample above with routing enabled and configured clients assumed available. No connection or " +
                        "setting changes."))
                    Text(tr("smart_routing_settings_screen.saved_rules", "Saved rules · {comparisonFirst}", comparison.first.orEmpty()))
                    Text(tr("smart_routing_settings_screen.with_this_draft", "With this draft · {second}", comparison.second.orEmpty()),
                        modifier = Modifier.testTag("chunks.smart_routing.draft_result"))
                } else if (draftRules != null) {
                    Text(tr("smart_routing_settings_screen.enter_a_sample_under_try_a_name",
                        "Enter a sample under Try a name to compare the draft with your saved rules."))
                }
                Button(onClick = {
                    val updated = draftRules ?: return@Button
                    if (read !== current) return@Button
                    save(transform = { it.copy(rules = updated) }, onSaved = ::resetDraft)
                }, enabled = !saving && draftRules != null && targets.any { it.environmentId == draftTarget },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (editingRuleId == null) tr("smart_routing_settings_screen.add_rule", "Add rule") else tr("common.save_changes", "Save changes"))
                }
            }
        }
        ConfigureWithAgent(tr("common.smart_routing", "Smart Routing"), "Write routing rules for Chunks. Ask which torrents should go to which client.",
            tr("agent.rules", "Write rules with your agent"))
        notice?.let { Text(it, color = ChunksColors.Yellow) }
    }
}

@Composable
private fun RoutingRuleReasons(policy: SmartRoutingPolicyStore.Policy, text: String, labels: Map<String, String>,
                               tracker: String, size: String, alias: String, private: Boolean?) {
    var start by remember(policy, text, tracker, size, alias, private) { mutableStateOf(-1) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { start = if (start < 0) 0 else -1 }, modifier = button) {
        Text(if (start < 0) tr("smart_routing_settings_screen.explain_each_saved_rule", "Explain each saved rule") else tr("smart_routing_settings_screen.hide_rule_explanations",
            "Hide rule explanations"))
    }
    if (start < 0) return
    Text(tr("smart_routing_settings_screen.in_priority_order_assuming_routing_is_on",
        "In priority order, assuming routing is on. Client availability is not checked."))
    val reasons = remember(policy, text, labels, start, tracker, size, alias, private) {
        SmartRoutingAddSuggestion.ruleReasons(policy, text, labels, start, tracker, size.toLongOrNull(), alias, private)
    }
    if (start > 0) OutlinedButton(onClick = { start -= 8 }, modifier = button) { Text(tr("smart_routing_settings_screen.previous_rules",
        "Previous rules")) }
    reasons.forEach { Text(it) }
    if (start + reasons.size < policy.rules.size && reasons.isNotEmpty())
        OutlinedButton(onClick = { start += 8 }, modifier = button) { Text(tr("smart_routing_settings_screen.next_rules", "Next rules")) }
}
