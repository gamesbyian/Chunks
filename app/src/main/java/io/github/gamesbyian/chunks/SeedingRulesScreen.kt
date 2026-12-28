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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import io.github.gamesbyian.chunks.model.EnvironmentId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.seeding.RateLimit
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import io.github.gamesbyian.chunks.seeding.SeedingDurationInput
import io.github.gamesbyian.chunks.seeding.SeedingRuleDryRun
import java.math.BigDecimal
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingLastKnown
import io.github.gamesbyian.chunks.seeding.SeedingRuleApply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One environment a seeding rule can apply to: the local device, or one saved server profile. */
internal data class SeedingEnvironment(
    val id: String, val label: String, val server: Boolean,
    /** False for rTorrent: it has only shared throttles, and a rule's cap is never emulated with one. */
    val perTransferUploadCap: Boolean = true,
    /** Current-job previews cannot be turned into assignments on these clients. */
    val previewOnly: Boolean = false,
    val ariaCapAuthority: String? = null
) {
    companion object {
        const val LOCAL_ID = "local"
        fun local() = SeedingEnvironment(LOCAL_ID, LOCAL_ENVIRONMENT_LABEL, server = false)
        /** An rTorrent account. */
        fun server(endpoint: String, username: String) = SeedingEnvironment(
            "remote:" + RememberedRemoteProfileRoster.identityOf(endpoint, username),
            serverEnvironmentLabel(endpoint + "\u0000" + username), server = true, perTransferUploadCap = false)
    }
}

/**
 * Smart Seeding Rules list and editor (SMART-SEEDING-RULES). Rules are saved
 * for future use only: this version does not apply them to transfers, and the
 * screen says so. Every rule shows exactly which environments it applies to.
 */
@Composable
internal fun SeedingRulesScreen(
    environments: List<SeedingEnvironment>,
    dryRun: SeedingDryRunSource? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var colours by remember { mutableStateOf<Map<String, Color>>(emptyMap()) }
    androidx.compose.runtime.LaunchedEffect(context, environments, EnvironmentColourStore.revision) {
        colours = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val saved = EnvironmentColourStore(context)
                if (!saved.showEnvironmentColours()) return@withContext emptyMap<String, Color>()
                val palette = saved.load()
                environments.mapNotNull { env ->
                    val id = env.id.removePrefix("remote:").takeIf { TransferListSortStore.validEnvironment(it) }
                    id?.let { palette.hueOf(EnvironmentId(it)) }?.let { env.id to it.displayColor }
                }.toMap()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyMap()
        }
    }
    val source = dryRun ?: remember { LocalOnlySeedingDryRunSource(context) }
    val store = remember { SeedingRuleStore(context) }
    var snapshot by remember { mutableStateOf(store.load()) }
    var editing by remember { mutableStateOf<SeedingRule?>(null) }
    var editingDefault by remember { mutableStateOf<SeedingEnvironment?>(null) }
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    var pendingResetDefault by remember { mutableStateOf<String?>(null) }
    var ruleSearch by rememberSaveable { mutableStateOf("") }
    // A view-only filter over the same default editors, not a second settings system.
    var defaultEnvironmentSearch by rememberSaveable { mutableStateOf("") }
    var explanationOpen by rememberSaveable { mutableStateOf(false) }
    val enforcement = remember { io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch(context) }
    var defaultsOpen by rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val labels = environments.associate { it.id to it.label }
    val screenScope = rememberCoroutineScope()

    fun persist(next: SeedingRuleStore.Snapshot, replaceUnreadable: Boolean = false): Boolean {
        val ok = store.save(next, replaceUnreadable)
        if (ok) snapshot = next.copy(unreadable = false)
        message = if (ok) "Saved." else "The rules could not be saved. Nothing changed."
        return ok
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Seeding rules", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Rules apply only to new transfers. On a remote client they apply only after you turn them on for it.",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedButton(
            onClick = { explanationOpen = !explanationOpen },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics {
                    stateDescription = if (explanationOpen) "Expanded" else "Collapsed"
                }
        ) { Text(if (explanationOpen) "Hide rule explanation" else "What these rules do today") }
        if (explanationOpen) {
            ChunksBanner("What these rules do today",
                "New transfers on this device get any matching upload limit while Chunks is running. " +
                    "When a stop condition is reached, Chunks pauses the transfer once. " +
                    "Existing transfers won't change when you edit a rule. " +
                    "On a remote client, rules apply only if you turn on \"Apply while Chunks is open\" for it, and only to " +
                    "transfers added after that, while Chunks is open and connected. Each remote client's own counters are used: " +
                    "rTorrent has no seeding-time counter, and other clients may count seeding time only while a " +
                    "transfer is active. A rule's upload limit is set on each matching transfer on Transmission, " +
                    "qBittorrent and Deluge (checked by reading it back); rTorrent has no per-transfer limit. " +
                    "aria2 supports opted-in upload limits only. BiglyBT previews tracker matches only. Nothing is deleted.", ChunksTone.PAUSED)
        }
        if (snapshot.quarantinedRemoteRules.isNotEmpty() ||
            snapshot.quarantinedRemoteDefaults.isNotEmpty()) {
            ChunksBanner("Older remote client assignments need review",
                "Older remote client rules are saved but turned off because they may now refer to a different account. " +
                    "Choose the right remote client for each rule before using it. Local rules are unchanged.",
                ChunksTone.PAUSED)
        }
        if (snapshot.unreadable) {
            ChunksBanner("Saved rules could not be read",
                "Your saved rules are unchanged. Starting over will replace them.", ChunksTone.ERROR)
            OutlinedButton(onClick = { persist(SeedingRuleStore.Snapshot(emptyList(), emptyMap()), replaceUnreadable = true) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Start over with no rules") }
        }
        val rule = editing
        val defaultFor = editingDefault
        // System Back leaves an open editor as its Cancel does, before it leaves this screen.
        androidx.activity.compose.BackHandler(rule != null || defaultFor != null) { editing = null; editingDefault = null }
        when {
            rule != null -> SeedingRuleEditor(rule, environments, snapshot.rules,
                snapshot.defaults, source, colours, onCancel = { editing = null },
                onSaveAndApply = { saved, plan, assignments ->
                    // Save first: the existing transfers are changed only to a rule that is saved.
                    if (persist(snapshot.copy(rules = SeedingRuleDryRun.rulesAfterSave(saved, snapshot.rules)))) {
                        editing = null
                        val where = labels[plan.environment] ?: plan.environment
                        screenScope.launch {
                            val receipt = try {
                                withContext(Dispatchers.IO) {
                                    // The rule as stored now; a different one means the preview is stale.
                                    val stored = SeedingRuleStore(context).load().takeUnless { it.unreadable }
                                        ?.rules?.firstOrNull { it.id == saved.id }
                                    SeedingRuleApply.apply(plan, stored, assignments)
                                }
                            } catch (e: CancellationException) { throw e
                            } catch (_: Exception) { null }
                            message = applyReceiptMessage(receipt, plan.changes.size, where)
                        }
                    }
                }) { saved ->
                val rules = SeedingRuleDryRun.rulesAfterSave(saved, snapshot.rules)
                if (persist(snapshot.copy(rules = rules))) editing = null
            }
            defaultFor != null -> {
                Text("When no rule matches on ${defaultFor.label}", fontWeight = FontWeight.Bold)
                SeedingPolicyEditor(snapshot.defaults[defaultFor.id] ?: SeedingPolicy(), onCancel = { editingDefault = null }) { policy ->
                    if (persist(snapshot.copy(defaults = snapshot.defaults + (defaultFor.id to policy)))) editingDefault = null
                }
            }
            else -> {
                if (snapshot.rules.isEmpty()) Text("No rules yet. Open defaults below to review each client's policy.",
                    style = MaterialTheme.typography.bodyMedium)
                if (snapshot.rules.isNotEmpty()) {
                    ClearableTransferSearchField(
                        value = ruleSearch, onValueChange = { ruleSearch = it },
                        label = "Find seeding rules"
                    )
                }
                val visibleRules = matchingSeedingRules(snapshot.rules, ruleSearch, labels)
                if (ruleSearch.isNotBlank()) {
                    Text("Showing ${visibleRules.size} of ${snapshot.rules.size} saved rules",
                        style = MaterialTheme.typography.bodySmall)
                    if (visibleRules.isEmpty()) Text("No rules match this search. Saved rules are unchanged.",
                        style = MaterialTheme.typography.bodySmall)
                }
                val priorityById = snapshot.rules.mapIndexed { i, item -> item.id to (i + 1) }.toMap()
                visibleRules.forEach { r ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${priorityById[r.id] ?: 0}. ${r.name}", fontWeight = FontWeight.Bold)
                            Text("Trackers: " + r.trackerDomains.sorted().joinToString(", ") +
                                when (r.privateOnly) { true -> " · private torrents only"; false -> " · public torrents only"; null -> "" },
                                style = MaterialTheme.typography.bodySmall)
                            Text(appliesTo(r, labels, colours), style = MaterialTheme.typography.bodySmall)
                            // Keep actual application separate from a saved remote
                            // preference. The same rule may target both environments.
                            val scopeOutcomes = buildList {
                                if (SeedingEnvironment.LOCAL_ID in r.environments)
                                    add("Local: matching future additions only")
                                if (r.environments.any { it.startsWith("remote:") })
                                    add("Remote enforcement depends on each client’s settings.")
                                if (environments.any { it.previewOnly && r.appliesTo(it.id) })
                                    add("aria2 can apply upload limits only. BiglyBT supports previews only.")
                            }
                            if (scopeOutcomes.isNotEmpty()) Text(
                                scopeOutcomes.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(r.policy.describe(), style = MaterialTheme.typography.bodySmall)
                            ExportSeedingRuleTemplate(r)
                            if (pendingDelete == r.id) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { pendingDelete = null; persist(snapshot.copy(rules = snapshot.rules - r)) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Delete rule") }
                                OutlinedButton(onClick = { pendingDelete = null },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Keep") }
                            } else ResponsiveActionGroup(maxColumns = 2) { place ->
                                OutlinedButton(onClick = { editing = r; message = null },
                                    modifier = place) { GlyphLabel(R.drawable.chunks_glyph_rename, "Edit") }
                                OutlinedButton(onClick = { pendingDelete = r.id },
                                    modifier = place) { GlyphLabel(R.drawable.chunks_glyph_remove, "Delete…") }
                            }
                        }
                    }
                }
                ActionTile("New rule", ChunksColors.Green, {
                    message = null
                    ruleSearch = ""
                    editing = SeedingRule(java.util.UUID.randomUUID().toString(), SeedingRule.suggestedName(emptySet(), SeedingPolicy()),
                        false, emptySet(), policy = SeedingPolicy(), environments = environments.map { it.id }.toSet(),
                        knownEnvironments = environments.map { it.id }.toSet())
                }, Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_add, stacked = false)
                ExportSeedingRules(snapshot.rules)
                ImportSeedingRules(enabled = !snapshot.unreadable, saved = snapshot.rules) { entries ->
                    val current = store.load()
                    val known = environments.map { it.id }.toSet()
                    val added = entries.filterNot { entry -> current.rules.any(entry::matches) }.map {
                        it.rule(known).copy(environments = emptySet(), includeFutureEnvironments = false)
                    }
                    if (persist(current.copy(rules = current.rules + added)))
                        message = "Added ${added.size} rules. Edit each one to choose its clients."
                }
                PasteSeedingRuleTemplate(enabled = !snapshot.unreadable) { template ->
                    message = null
                    ruleSearch = ""
                    editing = template.draft(environments.map { it.id }.toSet())
                }
                OutlinedButton(
                    onClick = { defaultsOpen = !defaultsOpen },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .semantics {
                            stateDescription = if (defaultsOpen) "Expanded" else "Collapsed"
                        }
                ) {
                    val overrides = environments.count { snapshot.defaults.containsKey(it.id) }
                    Text(
                        (if (defaultsOpen) "Hide" else "Review") + " defaults · " +
                            environments.size + (if (environments.size == 1) " client · " else " clients · ") + overrides + " saved"
                    )
                }
                if (defaultsOpen) {
                    Text("Defaults", style = MaterialTheme.typography.titleMedium)
                    if (environments.size > 1 || defaultEnvironmentSearch.isNotBlank()) ClearableTransferSearchField(
                        value = defaultEnvironmentSearch,
                        onValueChange = { defaultEnvironmentSearch = it },
                        label = "Find client defaults"
                    )
                    val visibleDefaults = matchingSeedingEnvironments(
                        environments, defaultEnvironmentSearch)
                    if (defaultEnvironmentSearch.isNotBlank()) {
                        Text("Showing ${visibleDefaults.size} of ${environments.size} client defaults",
                            style = MaterialTheme.typography.bodySmall)
                        if (visibleDefaults.isEmpty())
                            Text("No client defaults match this search. Saved defaults are unchanged.",
                                style = MaterialTheme.typography.bodySmall)
                    }
                    visibleDefaults.forEach { env ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        EnvironmentBadge(env.label, env.server, environment = env.id.removePrefix("remote:")
                            .takeIf { TransferListSortStore.validEnvironment(it) }
                            ?.let { io.github.gamesbyian.chunks.model.EnvironmentId(it) })
                        if (env.previewOnly) {
                            if (env.ariaCapAuthority != null) {
                                AriaLimitEnforcement(env.ariaCapAuthority, enforcement)
                            } else Text("Preview only. Check tracker matches in the rule editor. Chunks cannot apply seeding limits here.")
                            SavedRulePreview(env, snapshot.rules, source)
                            return@Column
                        }
                        val explicitDefault = snapshot.defaults[env.id]
                        Text((if (explicitDefault == null) "Automatic default" else "Using your saved preference") +
                            " · " + (explicitDefault ?: SeedingPolicy()).describe(),
                            style = MaterialTheme.typography.bodySmall)
                        if (env.server) RemoteSeedingEnforcementRow(env, enforcement)
                        else Text("Applies to new transfers on this device. Existing downloads won't change.",
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = {
                            editingDefault = env; pendingResetDefault = null; message = null
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Change default") }
                        if (explicitDefault != null) {
                            if (pendingResetDefault == env.id) {
                                Text("Restore the automatic default for ${env.label}? Existing transfers stay unchanged.",
                                    style = MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        pendingResetDefault = null
                                        persist(snapshot.copy(defaults = snapshot.defaults - env.id))
                                    }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                        Text("Confirm reset")
                                    }
                                    OutlinedButton(onClick = { pendingResetDefault = null },
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                        Text("Keep default")
                                    }
                                }
                            } else OutlinedButton(onClick = { pendingResetDefault = env.id },
                                modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("Reset to automatic")
                            }
                        }
                    }
                }
                }
            }
        }
        message?.let { Text(it) }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Back") }
    }
}

/** Read-only search: never edits stored defaults, rules or environment identity. */
internal fun matchingSeedingEnvironments(
    environments: List<SeedingEnvironment>, query: String
): List<SeedingEnvironment> {
    val text = query.trim()
    return if (text.isEmpty()) environments
    else environments.filter {
        it.label.contains(text, ignoreCase = true) ||
            // "On this device" is also what people call their local or tablet.
            (!it.server && listOf("local", "tablet", "device", "local").any { word ->
                (text.length >= 3 && word.startsWith(text, ignoreCase = true)) ||
                    text.contains(word, ignoreCase = true) })
    }
}

/** Search is read-only; never updates rule scopes or persisted policies. */
internal fun matchingSeedingRules(
    rules: List<SeedingRule>, query: String, labels: Map<String, String>
): List<SeedingRule> {
    val needle = query.trim()
    if (needle.isEmpty()) return rules
    return rules.filter { rule ->
        rule.name.contains(needle, ignoreCase = true) ||
            rule.trackerDomains.any { it.contains(needle, ignoreCase = true) } ||
            rule.environments.any { labels[it]?.contains(needle, ignoreCase = true) == true }
    }
}

/** Append by identity so duplicate labels and overlapping names retain independent colours. */
internal fun AnnotatedString.Builder.appendRuleClients(
    ids: Collection<String>, labels: Map<String, String>, colours: Map<String, Color>
) {
    ids.forEachIndexed { index, id ->
        if (index > 0) append(", ")
        val start = length
        append(labels[id] ?: "a remote client not saved on this device")
        colours[id]?.let { addStyle(SpanStyle(color = it), start, length) }
    }
}

private fun appliesTo(rule: SeedingRule, labels: Map<String, String>, colours: Map<String, Color>) =
    buildAnnotatedString {
        append("Applies to: ")
        if (rule.environments.isEmpty()) append("no client")
        else appendRuleClients(rule.environments.sortedBy { labels[it] ?: "a remote client not saved on this device" },
            labels, colours)
        if (rule.includeFutureEnvironments) append(", and remote clients added later")
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeedingRuleEditor(
    initial: SeedingRule, environments: List<SeedingEnvironment>, savedRules: List<SeedingRule>,
    defaults: Map<String, SeedingPolicy>, source: SeedingDryRunSource, colours: Map<String, Color>,
    onCancel: () -> Unit,
    onSaveAndApply: (SeedingRule, SeedingRuleApply.Plan, SeedingController.AssignmentStore) -> Unit,
    onSave: (SeedingRule) -> Unit
) {
    var trackers by remember { mutableStateOf(initial.trackerDomains.sorted().joinToString(", ")) }
    var privateOnly by remember { mutableStateOf(initial.privateOnly) }
    var selected by remember { mutableStateOf(initial.environments) }
    var future by remember { mutableStateOf(initial.includeFutureEnvironments) }
    var name by remember { mutableStateOf(initial.name) }
    var nameIsCustom by remember { mutableStateOf(initial.nameIsCustom) }
    var policy by remember { mutableStateOf<SeedingPolicy?>(initial.policy) }
    val domains = trackers.split(',', ' ', '\n').map { it.trim().lowercase().trimEnd('.') }.filter { it.isNotEmpty() }.toSet()
    val domainError = domains.firstOrNull { d -> d.any { it == '/' || it == ':' || it == '?' || it == '@' } || '.' !in d }
        ?.let { "\"$it\" is not a tracker domain. Enter only the host name, such as tracker.example.org." }
    val suggested = policy?.let { SeedingRule.suggestedName(domains, it) }
    if (!nameIsCustom && suggested != null && suggested != name) name = suggested

    Text("When a torrent's tracker is", fontWeight = FontWeight.Bold)
    OutlinedTextField(trackers, { trackers = it }, label = { Text("Tracker domains (comma separated)") },
        modifier = Modifier.fillMaxWidth(), isError = domainError != null)
    Text(domainError ?: "Also matches subdomains, but not similar-looking domains.", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(null to "Any torrent", true to "Private only", false to "Public only").forEach { (value, label) ->
            FilterChip(privateOnly == value, { privateOnly = value }, { Text(label) }, Modifier.heightIn(min = 48.dp))
        }
    }
    Text("Then", fontWeight = FontWeight.Bold)
    SeedingPolicyEditor(initial.policy, onChange = { policy = it }, onCancel = null, onSave = null)
    trackerRequirementNote(privateOnly, policy)?.let {
        Text("Tracker requirements", fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
    Text("Applies to", fontWeight = FontWeight.Bold)
    uploadLimitScopeNote(policy, environments.filter { it.id in selected && !it.previewOnly })?.let {
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
    environments.forEach { env ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(env.id in selected, role = Role.Checkbox) {
            selected = if (it) selected + env.id else selected - env.id }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("SeedingRulesScreen.1", env.id in selected, null)
            Text(if (env.ariaCapAuthority != null) "${env.label} · upload limits only" else if (env.previewOnly) "${env.label} · preview only" else env.label, Modifier.padding(start = 8.dp),
                color = colours[env.id] ?: Color.Unspecified)
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(future, role = Role.Checkbox) { future = it },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("SeedingRulesScreen.2", future, null); Text("Also apply to remote clients added later", Modifier.padding(start = 8.dp))
    }
    OutlinedTextField(name, { name = it; nameIsCustom = true }, label = { Text("Rule name") }, modifier = Modifier.fillMaxWidth())
    if (nameIsCustom && suggested != null) OutlinedButton(onClick = { nameIsCustom = false; name = suggested },
        modifier = Modifier.heightIn(min = 48.dp)) { Text("Use suggested name: $suggested") }
    val current = policy
    val ready = current != null && domainError == null && domains.isNotEmpty() && selected.isNotEmpty() && name.isNotBlank()
    if (domains.isEmpty()) Text("Add at least one tracker domain.", style = MaterialTheme.typography.bodySmall)
    if (selected.isEmpty()) Text("Choose at least one client.", style = MaterialTheme.typography.bodySmall)
    // Exactly the rule Save stores: previews, the current-transfer check and Apply all use it.
    val candidate = current?.let {
        initial.copy(name = name.trim(), nameIsCustom = nameIsCustom, trackerDomains = domains,
            privateOnly = privateOnly, policy = it, environments = selected, includeFutureEnvironments = future,
            knownEnvironments = initial.knownEnvironments + environments.map { env -> env.id })
    }
    if (candidate != null && domainError == null && domains.isNotEmpty())
        RuleOverlapPreview(candidate, savedRules, environments, defaults, source, colours, canSave = ready) { plan, store ->
            onSaveAndApply(candidate, plan, store)
        }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionTile("Save rule", ChunksColors.Green, {
            if (candidate != null) onSave(candidate)
        }, Modifier.weight(1f), enabled = ready, stacked = false)
        OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Cancel") }
    }
}

/**
 * MF31 "Try a change": what saved order would do with this draft where it overlaps other rules.
 * Pure over the rules in memory; nothing is saved or sent, and existing transfers never change.
 */
@Composable
private fun RuleOverlapPreview(
    draft: SeedingRule, savedRules: List<SeedingRule>, environments: List<SeedingEnvironment>,
    defaults: Map<String, SeedingPolicy>, source: SeedingDryRunSource, colours: Map<String, Color>, canSave: Boolean,
    onSaveAndApply: (SeedingRuleApply.Plan, SeedingController.AssignmentStore) -> Unit
) {
    val overlaps = io.github.gamesbyian.chunks.seeding.SeedingRuleOverlap.preview(draft, savedRules, environments.map { it.id })
    val labels = environments.associate { it.id to it.label }
    Text("If saved", fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
    if (overlaps.isEmpty()) {
        Text("No other rule matches these trackers on these clients with different limits.",
            style = MaterialTheme.typography.bodySmall)
    }
    overlaps.forEach { o ->
        val trackers = o.domains.joinToString(", ")
        Text(buildAnnotatedString {
            append(if (o.otherWins) "“${o.otherName}” is earlier in your saved order and also matches $trackers on "
                else "This rule is earlier in your saved order than “${o.otherName}”, which also matches $trackers on ")
            appendRuleClients(o.environments, labels, colours)
            if (o.futureClients) {
                if (o.environments.isNotEmpty()) append(", ")
                append("remote clients added later")
            }
            append(if (o.otherWins) " with different limits, so it applies there instead of this rule."
                else " with different limits, so this rule applies there.")
        }, style = MaterialTheme.typography.bodySmall)
    }
    Text("When you save, existing transfers keep the limits they were given. Preview-only clients never receive these limits.",
        style = MaterialTheme.typography.bodySmall)
    // Each exact client in scope whose current transfers can be read now gets its own check.
    val inScope = environments.filter { draft.appliesTo(it.id) }
    inScope.filter { source.checkable(it.id) }.forEach { env ->
        if (env.previewOnly) {
            androidx.compose.runtime.key(source, env, draft, savedRules,
                io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision,
                io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision) {
                Text("Check reported tracker hosts on ${env.label}. Missing trackers or privacy information may leave matches unknown. No limits will be applied.")
                CurrentTransfersCheck(draft, savedRules, SeedingPolicy(), env, source, false, onSaveAndApply)
            }
        } else CurrentTransfersCheck(draft, savedRules, defaults[env.id] ?: SeedingPolicy(), env, source, canSave, onSaveAndApply)
    }
    val unconnected = inScope.filterNot { source.checkable(it.id) }
    val unread = unconnected.map { it.label }
    if (unread.isNotEmpty()) Text("Current transfers on ${unread.joinToString(", ")} can't be checked until Chunks " +
        "is connected to ${if (unread.size == 1) "it" else "them"}.", style = MaterialTheme.typography.bodySmall)
    // An edited rule may already have been given to transfers there: Chunks' own record, never a live read.
    if (savedRules.any { it.id == draft.id }) unconnected.forEach { LastKnownCheck(draft, it, source) }
}

/**
 * MF31 acceptance 6: for a client that isn't connected, what Chunks last recorded for this saved
 * rule there, only on an explicit tap and off the main thread. It is labelled as a record, not the
 * client's current state, and nothing is sent to that client or applied anywhere else.
 */
@Composable
private fun LastKnownCheck(draft: SeedingRule, environment: SeedingEnvironment, source: SeedingDryRunSource) {
    val scope = rememberCoroutineScope()
    var lines by remember(draft, environment.id) { mutableStateOf<List<String>?>(null) }
    var reading by remember(draft, environment.id) { mutableStateOf(false) }
    OutlinedButton(onClick = {
        reading = true
        scope.launch {
            lines = try {
                lastKnownLines(source.lastKnown(environment.id, draft.id), draft.policy, environment.label)
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) { listOf("Chunks' records for ${environment.label} couldn't be read. Nothing was changed.") }
            reading = false
        }
    }, enabled = !reading, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("Show last known for ${environment.label}")
    }
    lines?.let { result ->
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            result.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/**
 * MF31 "Check conflicts": a read-only dry run of this draft against This device's current
 * transfers, only on an explicit tap. A changed draft clears the result rather than showing a
 * stale one. Nothing is saved, written or paused.
 */
@Composable
private fun CurrentTransfersCheck(
    draft: SeedingRule, savedRules: List<SeedingRule>, default: SeedingPolicy, environment: SeedingEnvironment,
    source: SeedingDryRunSource, canSave: Boolean,
    onSaveAndApply: (SeedingRuleApply.Plan, SeedingController.AssignmentStore) -> Unit
) {
    val scope = rememberCoroutineScope()
    var lines by remember(draft, savedRules, default, environment.id) { mutableStateOf<List<String>?>(null) }
    var checking by remember(draft, savedRules, default, environment.id) { mutableStateOf(false) }
    // The plan is exactly what the check found; a changed draft or saved order discards it.
    var plan by remember(draft, savedRules, default, environment.id) { mutableStateOf<SeedingRuleApply.Plan?>(null) }
    var applyStore by remember(draft, savedRules, default, environment.id) {
        mutableStateOf<SeedingController.AssignmentStore?>(null) }
    var confirming by remember(draft, savedRules, default, environment.id) { mutableStateOf(false) }
    val label = environment.label
    OutlinedButton(onClick = {
        checking = true
        confirming = false
        scope.launch {
            plan = null
            lines = try {
                when (val read = source.read(environment.id)) {
                    is SeedingDryRunRead.Unavailable -> listOf(read.message)
                    is SeedingDryRunRead.Ready -> {
                        if (!environment.previewOnly) {
                            plan = SeedingRuleApply.plan(draft, savedRules, environment.id, default,
                                read.snapshot.transfers, read.snapshot.assignment)
                            applyStore = read.snapshot.applyStore
                        }
                        currentTransferLines(draft, savedRules, default, environment, read.snapshot)
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) {
                listOf("Current transfers on $label couldn't be read. Nothing was changed.")
            }
            checking = false
        }
    }, enabled = !checking, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (checking) "Checking current transfers on $label\u2026" else "Check current transfers on $label")
    }
    lines?.let { result ->
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            result.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
    val found = plan?.takeIf { it.changes.isNotEmpty() } ?: return
    val n = found.changes.size
    val store = applyStore
    Text("Apply to existing transfers on $label", fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
    if (store == null) {
        Text("Smart Seeding isn't applying rules on $label, so these limits can't be applied to its existing " +
            "transfers. Turn on \"Apply while Chunks is open\" for it first.", style = MaterialTheme.typography.bodySmall)
        return
    }
    Text("${if (n == 1) "1 transfer this rule matches has" else "$n transfers this rule matches have"} different " +
        "limits. You can change ${if (n == 1) "it" else "them"} to this rule's limits.", style = MaterialTheme.typography.bodySmall)
    SeedingRuleApply.consequences(found, label).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (!confirming) {
        OutlinedButton(onClick = { confirming = true }, enabled = canSave,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Review applying to ${if (n == 1) "1 transfer" else "$n transfers"} on $label")
        }
        if (!canSave) Text("Finish the rule before applying it.", style = MaterialTheme.typography.bodySmall)
    } else {
        Text("Save this rule and change the limits of ${if (n == 1) "1 existing transfer" else "$n existing transfers"} " +
            "on $label?", fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionTile("Save and apply", ChunksColors.Green, { onSaveAndApply(found, store) },
                Modifier.weight(1f), enabled = canSave, stacked = false)
            OutlinedButton(onClick = { confirming = false }, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                Text("Don't apply")
            }
        }
    }
}

/**
 * MF31 acceptance 8: a private tracker's own seeding requirement is external and unverified. When a
 * rule that can stop seeding may match private torrents, say so separately and promise nothing.
 */
internal fun trackerRequirementNote(privateOnly: Boolean?, policy: SeedingPolicy?): String? {
    if (privateOnly == false || policy == null || policy.seedsForever) return null
    return (if (privateOnly == true) "This rule is for private torrents. " else "This rule can match private torrents. ") +
        "Private trackers often require a minimum ratio or seeding time of their own. Chunks can't read or check " +
        "those requirements, so it can't promise this rule meets them. Check your tracker's rules before relying on it."
}

/**
 * MF31 acceptance 3: a rule's upload limit is for each matching transfer, never a total shared by
 * them, and a client without a per-transfer limit is named rather than given a shared throttle.
 */
internal fun uploadLimitScopeNote(policy: SeedingPolicy?, selected: List<SeedingEnvironment>): String? {
    if (selected.isEmpty()) return null
    val cap = policy?.uploadLimit ?: return null
    val without = selected.filterNot { it.perTransferUploadCap }.map { it.label }
    return "The upload limit is ${cap.describe()} for each matching transfer, not a total shared by them." +
        if (without.isEmpty()) "" else " ${without.joinToString(", ")} " +
            "${if (without.size == 1) "has" else "have"} no per-transfer upload limit, so it isn't applied there. " +
            "Chunks never turns it into a shared limit for all transfers."
}

/** Last-known wording: counts and the owner's own limits only, always marked as a record, not a reading. */
internal fun lastKnownLines(known: SeedingLastKnown?, draftPolicy: SeedingPolicy, label: String): List<String> {
    val tail = "This is from Chunks' own records, not read from $label now, which may have changed since. " +
        "Nothing is sent to $label, and no other client is changed."
    if (known == null) return listOf("Chunks has no records for $label it can show. $tail")
    val lines = mutableListOf<String>()
    val n = known.transfers
    if (n == 0) lines += "Chunks hasn't recorded this rule being given to any transfer on $label."
    else {
        lines += "Last known: ${if (n == 1) "1 transfer" else "$n transfers"} on $label ${if (n == 1) "was" else "were"} " +
            "given this rule's limits."
        val different = known.policies.filterKeys { it != draftPolicy }.values.sum()
        if (different > 0) lines += "$different ${if (different == 1) "has" else "have"} different limits than this edit. " +
            "If saved, ${if (different == 1) "it keeps" else "they keep"} them. Applying to existing transfers is " +
            "offered only after a check while $label is connected."
        if (known.stoppedByRule > 0) lines += "${known.stoppedByRule} ${if (known.stoppedByRule == 1) "was" else "were"} paused by this rule."
        if (known.uncertainStops > 0) lines += "${known.uncertainStops} ${if (known.uncertainStops == 1) "has" else "have"} " +
            "a Pause that was sent but never confirmed. Whether ${if (known.uncertainStops == 1) "it is" else "they are"} " +
            "paused is uncertain, and Chunks won't send it again."
    }
    if (known.unreadable > 0) lines += "${known.unreadable} saved ${if (known.unreadable == 1) "record" else "records"} " +
        "couldn't be read and ${if (known.unreadable == 1) "was" else "were"} left out."
    if (!known.complete) lines += "Not every record was read, so there may be more."
    lines += tail
    return lines
}

/** What happened, per transfer count; never one combined success when some were left alone. */
internal fun applyReceiptMessage(receipt: SeedingRuleApply.Receipt?, planned: Int, label: String): String {
    if (receipt == null) return "Saved. The existing transfers on $label couldn't be updated, so they keep their limits."
    val parts = mutableListOf("Saved.")
    if (receipt.applied > 0) parts += "Changed the limits of ${if (receipt.applied == 1) "1 existing transfer" else
        "${receipt.applied} existing transfers"} on $label; Smart Seeding applies them at its next check while Chunks is running."
    if (receipt.changedSinceCheck > 0) parts += "${receipt.changedSinceCheck} changed after the check and " +
        "${if (receipt.changedSinceCheck == 1) "was" else "were"} left alone; check again to include " +
        "${if (receipt.changedSinceCheck == 1) "it" else "them"}."
    if (receipt.notSaved > 0) parts += "${receipt.notSaved} couldn't be updated and " +
        "${if (receipt.notSaved == 1) "keeps its" else "keep their"} previous limits."
    if (receipt.applied == 0 && receipt.changedSinceCheck == 0 && receipt.notSaved == 0 && planned > 0)
        parts += "No existing transfers were changed."
    return parts.joinToString(" ")
}

internal fun currentTransferLines(
    draft: SeedingRule, savedRules: List<SeedingRule>, default: SeedingPolicy, environment: SeedingEnvironment,
    snapshot: SeedingDryRunSnapshot
): List<String> {
    val result = SeedingRuleDryRun.evaluate(draft, savedRules, environment.id, default,
        snapshot.transfers, snapshot.assignment)
    val lines = if (environment.previewOnly) mutableListOf(
        "Preview on ${environment.label} · ${result.checked} transfers checked",
        "Matching this rule · ${result.matching} · First in rule order · ${result.wouldApply}",
        "Unknown · ${result.pending} · No match · ${result.checked - result.pending - result.matching}",
        if (environment.ariaCapAuthority != null) "Nothing was changed by this preview. Only opted-in upload limits can apply."
        else "Nothing was changed. Automatic seeding rules are unavailable on this client."
    ) else SeedingRuleDryRun.describe(result, environment.label).toMutableList()
    if (environment.previewOnly) {
        result.takenBy.forEach { (name, count) ->
            lines.add(lines.lastIndex, "Matches won by earlier rule “$name” · $count")
        }
        // Reuse the exact same admitted snapshot. An unknown private flag may block a
        // later rule even when the draft itself needs only the tracker host.
        if (savedRules.takeWhile { it.id != draft.id }.any { it.appliesTo(environment.id) }) {
            val first = listOf(draft) + savedRules.filterNot { it.id == draft.id }
            val alternative = SeedingRuleDryRun.evaluate(draft, first, environment.id, default,
                snapshot.transfers) { null }
            lines.add(lines.lastIndex, "If placed first, this rule would win ${alternative.wouldApply} " +
                "instead of ${result.wouldApply}. Unknown results would change from ${result.pending} to ${alternative.pending}.")
        }
    }
    val notes = mutableListOf<String>()
    if (snapshot.listed > snapshot.transfers.size + snapshot.unreadable) notes += "Only the first " +
        "${snapshot.transfers.size + snapshot.unreadable} of ${snapshot.listed} transfers were checked."
    if (snapshot.unreadable > 0) notes += "${snapshot.unreadable} " +
        "${if (snapshot.unreadable == 1) "transfer's" else "transfers'"} tracker details couldn't be read, so " +
        "${if (snapshot.unreadable == 1) "it wasn't" else "they weren't"} checked."
    // Keep "Nothing was changed" last.
    lines.addAll(lines.size - 1, notes)
    return lines
}

/**
 * Ratio, time and upload cap, each independent. Units are shown exactly
 * (kbit/s and KiB/s differ); invalid input blocks saving with a reason.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeedingPolicyEditor(
    initial: SeedingPolicy,
    onChange: (SeedingPolicy?) -> Unit = {},
    onCancel: (() -> Unit)?,
    onSave: ((SeedingPolicy) -> Unit)?
) {
    var ratio by remember { mutableStateOf(initial.ratioGoal?.toPlainString().orEmpty()) }
    var maxDays by remember { mutableStateOf(initial.maxSeedSeconds?.let { (it / 86_400).toString() }.orEmpty()) }
    var minHours by remember { mutableStateOf(initial.minSeedSeconds?.let { (it / 3_600).toString() }.orEmpty()) }
    var upload by remember { mutableStateOf(initial.uploadLimit?.let {
        BigDecimal(it.bytesPerSecond).divide(it.unit.bytes).stripTrailingZeros().toPlainString() + " " + it.unit.label }.orEmpty()) }
    var combine by remember { mutableStateOf(initial.combine) }

    val ratioValue = ratio.trim().takeIf { it.isNotEmpty() }?.toBigDecimalOrNull()
    val ratioError = if (ratio.isNotBlank() && (ratioValue == null || ratioValue.signum() <= 0)) "Enter a ratio above zero, such as 1.00" else null
    val days = maxDays.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
    val maxSeconds = SeedingDurationInput.maxDaysInSeconds(days)
    val daysError = if (maxDays.isNotBlank() && maxSeconds == null)
        "Enter whole days above zero within the supported range" else null
    val hours = minHours.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
    val minSeconds = SeedingDurationInput.minimumHoursInSeconds(hours)
    val hoursError = if (minHours.isNotBlank() && minSeconds == null)
        "Enter whole hours within the supported range" else null
    val parsedUpload = upload.trim().takeIf { it.isNotEmpty() }?.let { RateLimit.parse(it) }
    val uploadError = parsedUpload?.exceptionOrNull()?.message
    val policy = if (listOf(ratioError, daysError, hoursError, uploadError).all { it == null }) SeedingPolicy(
        ratioGoal = ratioValue, minSeedSeconds = minSeconds, maxSeedSeconds = maxSeconds,
        uploadLimit = parsedUpload?.getOrNull(), combine = combine) else null
    onChange(policy)

    OutlinedTextField(ratio, { ratio = it }, label = { Text("Stop at ratio (blank: no ratio limit)") },
        modifier = Modifier.fillMaxWidth(), isError = ratioError != null, supportingText = ratioError?.let { { Text(it) } })
    OutlinedTextField(maxDays, { maxDays = it }, label = { Text("Stop after days of seeding (blank: no time limit)") },
        modifier = Modifier.fillMaxWidth(), isError = daysError != null, supportingText = daysError?.let { { Text(it) } })
    OutlinedTextField(minHours, { minHours = it }, label = { Text("Seed at least, in hours (optional)") },
        modifier = Modifier.fillMaxWidth(), isError = hoursError != null, supportingText = hoursError?.let { { Text(it) } })
    OutlinedTextField(upload, { upload = it }, label = { Text("Upload limit per transfer (blank: none), e.g. 24 KiB/s") },
        modifier = Modifier.fillMaxWidth(), isError = uploadError != null,
        supportingText = { Text(uploadError ?: parsedUpload?.getOrNull()?.describe() ?: "kbit/s are bits; KiB/s and kB/s are bytes.") })
    if (ratioValue != null && days != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(combine == SeedingPolicy.Combine.ANY, { combine = SeedingPolicy.Combine.ANY },
            { Text("Stop at whichever comes first") }, Modifier.heightIn(min = 48.dp))
        FilterChip(combine == SeedingPolicy.Combine.ALL, { combine = SeedingPolicy.Combine.ALL },
            { Text("Stop only when both are reached") }, Modifier.heightIn(min = 48.dp))
    }
    policy?.let { p ->
        Text(p.describe(), style = MaterialTheme.typography.bodyMedium)
        p.warnings().forEach { ChunksBanner("Check this rule", it, ChunksTone.PAUSED) }
    }
    if (onSave != null && onCancel != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionTile("Save default", ChunksColors.Green, { policy?.let(onSave) }, Modifier.weight(1f), enabled = policy != null, stacked = false)
        OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Cancel") }
    }
}

/**
 * The explicit per-server opt-in for remote Smart Seeding (default off). The
 * switch shows only the saved value; a failed save is reported, never assumed.
 */
@Composable
private fun RemoteSeedingEnforcementRow(
    env: SeedingEnvironment,
    enforcement: io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch
) {
    var on by remember(env.id) { mutableStateOf(enforcement.enabled(env.id)) }
    var failed by remember(env.id) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = on, role = Role.Switch) { wanted ->
                failed = !enforcement.set(env.id, wanted)
                on = enforcement.enabled(env.id)
            }
            .testTag(ChunksSemantics.SEEDING_REMOTE_ENFORCEMENT),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Apply while Chunks is open", modifier = Modifier.weight(1f))
        ChunksSwitch(identity = "seeding-remote", checked = on, onCheckedChange = null)
    }
    Text(if (on) "Transfers added to this remote client from now on follow these rules while Chunks is open and " +
            "connected. Chunks stops a transfer at most once and never deletes anything."
        else "Off: nothing is sent to this remote client.", style = MaterialTheme.typography.bodySmall)
    if (failed) Text("The setting could not be saved; it is unchanged.",
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun AriaLimitEnforcement(
    authority: String, enforcement: io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch
) {
    val scope = rememberCoroutineScope()
    var on by remember(authority) { mutableStateOf<Boolean?>(null) }
    var failed by remember(authority) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(authority) {
        on = withContext(Dispatchers.IO) { (enforcement.ariaActivation(authority) != null) }
    }
    Text("After the first inventory each time you enable this, matching tracker rules can set upload limits on new aria2 transfers while Chunks is open. " +
        "A changed limit can be set again. Turning this off leaves current limits in place. No automatic Stop or deletion.")
    Text("A daemon restart needs a new baseline. Rules wait for pending magnets. For resolved magnets only the linked payload can receive a limit. " +
        "Rules requiring a private or public flag cannot be confirmed.")
    val active = on
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = active == true, enabled = active != null, role = Role.Switch) { wanted ->
            if (on == null) return@toggleable
            on = null
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    enforcement.setAriaCaps(authority, wanted) to (enforcement.ariaActivation(authority) != null)
                }
                failed = !result.first || result.second != wanted
                on = result.second
            }
        }.testTag(ChunksSemantics.SEEDING_REMOTE_ENFORCEMENT), verticalAlignment = Alignment.CenterVertically) {
        Text("Apply aria2 upload limits while Chunks is open", modifier = Modifier.weight(1f))
        ChunksSwitch(identity = "seeding-aria2", checked = active == true, enabled = active != null, onCheckedChange = null)
    }
    if (failed) Text("Could not confirm the saved switch. Check it again.", color = MaterialTheme.colorScheme.error)
}
