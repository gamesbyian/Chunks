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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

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
        const val LOCAL_ID = EnvironmentId.LOCAL_VALUE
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
    val appearance = LocalEnvironmentAppearance.current
    val palette = ChunksColors.palette
    val colours = remember(environments, appearance, palette) {
        buildMap {
            if (appearance.shown) for (environment in environments) {
                val id = environment.id.removePrefix("remote:")
                if (!EnvironmentId.isStoredKey(id)) continue
                appearance.displayedHue(EnvironmentId(id))?.let { put(environment.id, palette.hue(it)) }
            }
        }
    }
    val source = dryRun ?: remember { LocalOnlySeedingDryRunSource(context) }
    val store = remember { SeedingRuleStore(context) }
    var snapshot by remember { mutableStateOf(store.load()) }
    var unconfirmed by remember { mutableStateOf(store.unconfirmed()) }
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

    /** Saves off the main thread and finishes even when this screen is left; [then] runs only after a confirmed save. */
    fun persist(save: () -> Boolean, then: suspend () -> Unit = {}) {
        screenScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val saved = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { save() }
            snapshot = store.load()
            unconfirmed = store.unconfirmed()
            message = if (saved) tr("common.saved", "Saved.") else tr("seeding_rules_screen.the_rules_could_not_be_saved_nothing",
                "The rules could not be saved. Nothing changed.")
            if (saved) then()
        }
    }
    fun change(then: suspend () -> Unit = {}, edit: (SeedingRuleStore.Snapshot) -> SeedingRuleStore.Snapshot) =
        persist({ store.update { saved -> saved.takeUnless { it.unreadable }?.let(edit) } }, then)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(tr("common.seeding_rules_2", "Seeding rules"), style = MaterialTheme.typography.headlineSmall)
        Text(
            tr("seeding_rules_screen.rules_apply_only_to_new_transfers_on",
                "Rules apply only to new transfers. On a remote client they apply only after you turn them on for it."),
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedButton(
            onClick = { explanationOpen = !explanationOpen },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics {
                    stateDescription = if (explanationOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                }
        ) { Text(if (explanationOpen) tr("seeding_rules_screen.hide_rule_explanation", "Hide rule explanation") else tr("seeding_rules_screen.what_these_rules_do_today",
            "What these rules do today")) }
        if (explanationOpen) {
            ChunksBanner(tr("seeding_rules_screen.what_these_rules_do_today", "What these rules do today"),
                tr("seeding_rules_screen.new_transfers_on_this_device_get_any",
                    "New transfers on this device get any matching upload limit while Chunks is running. When a stop condition is " +
                    "reached, Chunks pauses the transfer once. Existing transfers won't change when you edit a rule. On a remote " +
                    "client, rules apply only if you turn on \"Apply while Chunks is open\" for it, and only to transfers added after " +
                    "that, while Chunks is open and connected. Each remote client's own counters are used: rTorrent has no " +
                    "seeding-time counter, and other clients may count seeding time only while a transfer is active. A rule's upload " +
                    "limit is set on each matching transfer on Transmission, qBittorrent and Deluge (checked by reading it back); " +
                    "rTorrent has no per-transfer limit. aria2 supports opted-in upload limits only. BiglyBT previews tracker matches " +
                    "only. Nothing is deleted."), ChunksTone.PAUSED)
        }
        if (snapshot.quarantinedRemoteRules.isNotEmpty() ||
            snapshot.quarantinedRemoteDefaults.isNotEmpty()) {
            ChunksBanner(tr("seeding_rules_screen.older_remote_client_assignments_need_review",
                "Older remote client assignments need review"),
                tr("seeding_rules_screen.older_remote_client_rules_are_saved_but",
                    "Older remote client rules are saved but turned off because they may now refer to a different account. Choose the " +
                    "right remote client for each rule before using it. Local rules are unchanged."),
                ChunksTone.PAUSED)
        }
        if (snapshot.unreadable) {
            ChunksBanner(tr("seeding_rules_screen.saved_rules_could_not_be_read", "Saved rules could not be read"),
                tr("seeding_rules_screen.your_saved_rules_are_unchanged_starting_over",
                    "Your saved rules are unchanged. Starting over will replace them."), ChunksTone.ERROR)
            OutlinedButton(onClick = { persist({ store.save(SeedingRuleStore.Snapshot(emptyList(), emptyMap()), replaceUnreadable = true) }) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("seeding_rules_screen.start_over_with_no_rules",
                    "Start over with no rules")) }
        }
        if (unconfirmed) {
            ChunksBanner(tr("seeding_rules_screen.rules_are_waiting", "Rules are waiting"),
                tr("seeding_rules_screen.the_last_change_could_not_be_saved",
                    "The last change could not be saved, so no rule acts on any transfer until it is. Closing Chunks could keep " +
                    "either version."), ChunksTone.ERROR)
            OutlinedButton(onClick = { persist(store::retry) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("seeding_rules_screen.save_the_last_change_again", "Save the last change again"))
            }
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
                    change(then = {
                        editing = null
                        val where = labels[plan.environment] ?: plan.environment
                        val receipt = try {
                            withContext(Dispatchers.IO) {
                                // The rule as stored now; a different one means the preview is stale.
                                val stored = store.load().takeUnless { it.unreadable }
                                    ?.rules?.firstOrNull { it.id == saved.id }
                                SeedingRuleApply.apply(plan, stored, assignments)
                            }
                        } catch (e: CancellationException) { throw e
                        } catch (_: Exception) { null }
                        message = applyReceiptMessage(receipt, plan.changes.size, where)
                    }) { it.copy(rules = saved.inSavedOrder(it.rules)) }
                }) { saved ->
                change(then = { editing = null }) { it.copy(rules = saved.inSavedOrder(it.rules)) }
            }
            defaultFor != null -> {
                Text(tr("seeding_rules_screen.when_no_rule_matches_on", "When no rule matches on {defaultForLabel}", defaultFor.label), fontWeight = FontWeight.Bold)
                SeedingPolicyEditor(snapshot.defaults[defaultFor.id] ?: SeedingPolicy(), onCancel = { editingDefault = null }) { policy ->
                    change(then = { editingDefault = null }) { it.copy(defaults = it.defaults + (defaultFor.id to policy)) }
                }
            }
            else -> {
                if (snapshot.rules.isEmpty()) Text(tr("seeding_rules_screen.no_rules_yet_open_defaults_below_to",
                    "No rules yet. Open defaults below to review each client's policy."),
                    style = MaterialTheme.typography.bodyMedium)
                if (snapshot.rules.isNotEmpty()) {
                    ClearableTransferSearchField(
                        value = ruleSearch, onValueChange = { ruleSearch = it },
                        label = tr("seeding_rules_screen.find_seeding_rules", "Find seeding rules")
                    )
                }
                val visibleRules = matchingSeedingRules(snapshot.rules, ruleSearch, labels)
                if (ruleSearch.isNotBlank()) {
                    Text(tr("seeding_rules_screen.showing_of_saved_rules",
                        "Showing {visibleRulesCount} of {rulesCount} saved rules",
                        visibleRules.size, snapshot.rules.size),
                        style = MaterialTheme.typography.bodySmall)
                    if (visibleRules.isEmpty()) Text(tr("seeding_rules_screen.no_rules_match_this_search_saved_rules",
                        "No rules match this search. Saved rules are unchanged."),
                        style = MaterialTheme.typography.bodySmall)
                }
                val priorityById = snapshot.rules.mapIndexed { i, item -> item.id to (i + 1) }.toMap()
                visibleRules.forEach { r ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${priorityById[r.id] ?: 0}. ${r.name}", fontWeight = FontWeight.Bold)
                            Text(tr("seeding_rules_screen.trackers",
                                "Trackers: {trackerDomains}{privateOnly}",
                                r.trackerDomains.sorted().joinToString(", "), when (r.privateOnly) { true -> tr("seeding_rules_screen.private_torrents_only", " · private torrents only"); false -> tr("seeding_rules_screen.public_torrents_only",
                                    " · public torrents only"); null -> "" }),
                                style = MaterialTheme.typography.bodySmall)
                            Text(appliesTo(r, labels, colours), style = MaterialTheme.typography.bodySmall)
                            // Keep actual application separate from a saved remote
                            // preference. The same rule may target both environments.
                            val scopeOutcomes = buildList {
                                if (SeedingEnvironment.LOCAL_ID in r.environments)
                                    add(tr("seeding_rules_screen.local_matching_future_additions_only",
                                        "Local: matching future additions only"))
                                if (r.environments.any { it.startsWith("remote:") })
                                    add(tr("seeding_rules_screen.remote_enforcement_depends_on_each_clients_settings",
                                        "Remote enforcement depends on each client’s settings."))
                                if (environments.any { it.previewOnly && r.appliesTo(it.id) })
                                    add(tr("seeding_rules_screen.aria2_can_apply_upload_limits_only_biglybt",
                                        "aria2 can apply upload limits only. BiglyBT supports previews only."))
                            }
                            if (scopeOutcomes.isNotEmpty()) Text(
                                scopeOutcomes.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(r.policy.describe(), style = MaterialTheme.typography.bodySmall)
                            ExportSeedingRuleTemplate(r)
                            if (pendingDelete == r.id) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { pendingDelete = null; change { it.copy(rules = it.rules - r) } },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("seeding_rules_screen.delete_rule",
                                        "Delete rule")) }
                                OutlinedButton(onClick = { pendingDelete = null },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.keep", "Keep")) }
                            } else ResponsiveActionGroup(maxColumns = 2) { place ->
                                OutlinedButton(onClick = { editing = r; message = null },
                                    modifier = place) { GlyphLabel(R.drawable.chunks_glyph_rename, tr("common.edit", "Edit")) }
                                OutlinedButton(onClick = { pendingDelete = r.id },
                                    modifier = place) { GlyphLabel(R.drawable.chunks_glyph_remove, tr("seeding_rules_screen.delete",
                                        "Delete…")) }
                            }
                        }
                    }
                }
                ActionTile(tr("common.new_rule", "New rule"), ChunksColors.Green, {
                    message = null
                    ruleSearch = ""
                    editing = SeedingRule(java.util.UUID.randomUUID().toString(), SeedingRule.suggestedName(emptySet(), SeedingPolicy()),
                        false, emptySet(), policy = SeedingPolicy(), environments = environments.map { it.id }.toSet(),
                        knownEnvironments = environments.map { it.id }.toSet())
                }, Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_add, stacked = false)
                ExportSeedingRules(snapshot.rules)
                ImportSeedingRules(enabled = !snapshot.unreadable, saved = snapshot.rules) { entries ->
                    val known = environments.map { it.id }.toSet()
                    var added = 0
                    change(then = {
                        message = tr("seeding_rules_screen.added_rules_edit_each_one_to_choose",
                            "Added {addedCount} rules. Edit each one to choose its clients.",
                            added)
                    }) { current ->
                        val new = entries.filterNot { entry -> current.rules.any(entry::matches) }.map {
                            it.rule(known).copy(environments = emptySet(), includeFutureEnvironments = false)
                        }
                        added = new.size
                        current.copy(rules = current.rules + new)
                    }
                }
                ConfigureWithAgent(tr("common.smart_seeding", "Smart Seeding"), "Write seeding rules for Chunks. Ask which trackers and what limits I want.",
                    tr("agent.rules", "Write rules with your agent"))
                PasteSeedingRuleTemplate(enabled = !snapshot.unreadable) { template ->
                    message = null
                    ruleSearch = ""
                    editing = template.draft(environments.map { it.id }.toSet())
                }
                OutlinedButton(
                    onClick = { defaultsOpen = !defaultsOpen },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .semantics {
                            stateDescription = if (defaultsOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                        }
                ) {
                    val overrides = environments.count { snapshot.defaults.containsKey(it.id) }
                    Text(
                        tr("seeding_rules_screen.hide_defaults_client_saved",
                            "{defaultsOpen, select, yes {Hide} other {Review}} defaults · {environmentsCount}{environmentsCount, " +
                            "plural, one { client · } other { clients · }}{overrides} saved",
                            defaultsOpen, environments.size, overrides)
                    )
                }
                if (defaultsOpen) {
                    Text(tr("seeding_rules_screen.defaults", "Defaults"), style = MaterialTheme.typography.titleMedium)
                    if (environments.size > 1 || defaultEnvironmentSearch.isNotBlank()) ClearableTransferSearchField(
                        value = defaultEnvironmentSearch,
                        onValueChange = { defaultEnvironmentSearch = it },
                        label = tr("seeding_rules_screen.find_client_defaults", "Find client defaults")
                    )
                    val visibleDefaults = matchingSeedingEnvironments(
                        environments, defaultEnvironmentSearch)
                    if (defaultEnvironmentSearch.isNotBlank()) {
                        Text(tr("seeding_rules_screen.showing_of_client_defaults",
                            "Showing {visibleDefaultsCount} of {environmentsCount} client defaults",
                            visibleDefaults.size, environments.size),
                            style = MaterialTheme.typography.bodySmall)
                        if (visibleDefaults.isEmpty())
                            Text(tr("seeding_rules_screen.no_client_defaults_match_this_search_saved",
                                "No client defaults match this search. Saved defaults are unchanged."),
                                style = MaterialTheme.typography.bodySmall)
                    }
                    visibleDefaults.forEach { env ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        EnvironmentBadge(env.label, env.server, environment = env.id.removePrefix("remote:")
                            .takeIf { EnvironmentId.isStoredKey(it) }
                            ?.let { io.github.gamesbyian.chunks.model.EnvironmentId(it) })
                        if (env.previewOnly) {
                            if (env.ariaCapAuthority != null) {
                                AriaLimitEnforcement(env.ariaCapAuthority, enforcement)
                            } else Text(tr("seeding_rules_screen.preview_only_check_tracker_matches_in_the",
                                "Preview only. Check tracker matches in the rule editor. Chunks cannot apply seeding limits here."))
                            SavedRulePreview(env, snapshot.rules, source)
                            return@Column
                        }
                        val explicitDefault = snapshot.defaults[env.id]
                        Text(tr("seeding_rules_screen.automatic_default",
                            "{explicitDefault, select, yes {Automatic default} other {Using your saved preference}} · " +
                            "{explicitDefaultDescribe}",
                            explicitDefault == null, (explicitDefault ?: SeedingPolicy()).describe()),
                            style = MaterialTheme.typography.bodySmall)
                        if (env.server) RemoteSeedingEnforcementRow(env, enforcement)
                        else Text(tr("seeding_rules_screen.applies_to_new_transfers_on_this_device",
                            "Applies to new transfers on this device. Existing downloads won't change."),
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = {
                            editingDefault = env; pendingResetDefault = null; message = null
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("seeding_rules_screen.change_default", "Change default")) }
                        if (explicitDefault != null) {
                            if (pendingResetDefault == env.id) {
                                Text(tr("seeding_rules_screen.restore_the_automatic_default_for_existing_transfers",
                                    "Restore the automatic default for {envLabel}? Existing transfers stay unchanged.",
                                    env.label),
                                    style = MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        pendingResetDefault = null
                                        change { it.copy(defaults = it.defaults - env.id) }
                                    }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                        Text(tr("seeding_rules_screen.confirm_reset", "Confirm reset"))
                                    }
                                    OutlinedButton(onClick = { pendingResetDefault = null },
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                        Text(tr("seeding_rules_screen.keep_default", "Keep default"))
                                    }
                                }
                            } else OutlinedButton(onClick = { pendingResetDefault = env.id },
                                modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(tr("common.reset_to_automatic", "Reset to automatic"))
                            }
                        }
                    }
                }
                }
            }
        }
        message?.let { Text(it) }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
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
        append(labels[id] ?: tr("seeding_rules_screen.a_remote_client_not_saved_on_this", "a remote client not saved on this device"))
        colours[id]?.let { addStyle(SpanStyle(color = it), start, length) }
    }
}

private fun appliesTo(rule: SeedingRule, labels: Map<String, String>, colours: Map<String, Color>) =
    buildAnnotatedString {
        append(tr("seeding_rules_screen.applies_to", "Applies to: "))
        if (rule.environments.isEmpty()) append(tr("seeding_rules_screen.no_client", "no client"))
        else appendRuleClients(rule.environments.sortedBy { labels[it] ?: tr("seeding_rules_screen.a_remote_client_not_saved_on_this",
            "a remote client not saved on this device") },
            labels, colours)
        if (rule.includeFutureEnvironments) append(tr("seeding_rules_screen.and_remote_clients_added_later",
            ", and remote clients added later"))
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
        ?.let { tr("seeding_rules_screen.is_not_a_tracker_domain_enter_only",
            "\"{value}\" is not a tracker domain. Enter only the host name, such as tracker.example.org.",
            it) }
    val suggested = policy?.let { SeedingRule.suggestedName(domains, it) }
    if (!nameIsCustom && suggested != null && suggested != name) name = suggested

    Text(tr("seeding_rules_screen.when_a_torrents_tracker_is", "When a torrent's tracker is"), fontWeight = FontWeight.Bold)
    OutlinedTextField(trackers, { trackers = it }, label = { Text(tr("seeding_rules_screen.tracker_domains_comma_separated",
        "Tracker domains (comma separated)")) },
        modifier = Modifier.fillMaxWidth(), isError = domainError != null)
    Text(domainError ?: tr("seeding_rules_screen.also_matches_subdomains_but_not_similar_looking",
        "Also matches subdomains, but not similar-looking domains."), style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(null to tr("seeding_rules_screen.any_torrent", "Any torrent"), true to tr("seeding_rules_screen.private_only", "Private only"), false to tr("seeding_rules_screen.public_only", "Public only")).forEach { (value, label) ->
            FilterChip(privateOnly == value, { privateOnly = value }, { Text(label) }, Modifier.heightIn(min = 48.dp))
        }
    }
    Text(tr("seeding_rules_screen.then", "Then"), fontWeight = FontWeight.Bold)
    SeedingPolicyEditor(initial.policy, onChange = { policy = it }, onCancel = null, onSave = null)
    trackerRequirementNote(privateOnly, policy)?.let {
        Text(tr("seeding_rules_screen.tracker_requirements", "Tracker requirements"), fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
    Text(tr("seeding_rules_screen.applies_to_2", "Applies to"), fontWeight = FontWeight.Bold)
    uploadLimitScopeNote(policy, environments.filter { it.id in selected && !it.previewOnly })?.let {
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
    environments.forEach { env ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(env.id in selected, role = Role.Checkbox) {
            selected = if (it) selected + env.id else selected - env.id }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("SeedingRulesScreen.1", env.id in selected, null)
            Text(if (env.ariaCapAuthority != null) tr("seeding_rules_screen.upload_limits_only",
                "{envLabel} · upload limits only",
                env.label) else if (env.previewOnly) tr("seeding_rules_screen.preview_only",
                "{envLabel} · preview only",
                env.label) else env.label, Modifier.padding(start = 8.dp),
                color = colours[env.id] ?: Color.Unspecified)
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(future, role = Role.Checkbox) { future = it },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("SeedingRulesScreen.2", future, null); Text(tr("seeding_rules_screen.also_apply_to_remote_clients_added_later",
            "Also apply to remote clients added later"), Modifier.padding(start = 8.dp))
    }
    OutlinedTextField(name, { name = it; nameIsCustom = true }, label = { Text(tr("common.rule_name", "Rule name")) }, modifier = Modifier.fillMaxWidth())
    if (nameIsCustom && suggested != null) OutlinedButton(onClick = { nameIsCustom = false; name = suggested },
        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("seeding_rules_screen.use_suggested_name",
            "Use suggested name: {suggested}",
            suggested)) }
    val current = policy
    val ready = current != null && domainError == null && domains.isNotEmpty() && selected.isNotEmpty() && name.isNotBlank()
    if (domains.isEmpty()) Text(tr("seeding_rules_screen.add_at_least_one_tracker_domain", "Add at least one tracker domain."), style = MaterialTheme.typography.bodySmall)
    if (selected.isEmpty()) Text(tr("seeding_rules_screen.choose_at_least_one_client", "Choose at least one client."), style = MaterialTheme.typography.bodySmall)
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
        ActionTile(tr("common.save_rule", "Save rule"), ChunksColors.Green, {
            if (candidate != null) onSave(candidate)
        }, Modifier.weight(1f), enabled = ready, stacked = false)
        OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text(tr("common.cancel", "Cancel")) }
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
    Text(tr("seeding_rules_screen.if_saved", "If saved"), fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
    if (overlaps.isEmpty()) {
        Text(tr("seeding_rules_screen.no_other_rule_matches_these_trackers_on",
            "No other rule matches these trackers on these clients with different limits."),
            style = MaterialTheme.typography.bodySmall)
    }
    overlaps.forEach { o ->
        val trackers = o.domains.joinToString(", ")
        Text(buildAnnotatedString {
            append(if (o.otherWins) tr("seeding_rules_screen.is_earlier_in_your_saved_order_and",
                "“{otherName}” is earlier in your saved order and also matches {trackers} on ",
                o.otherName, trackers)
                else tr("seeding_rules_screen.this_rule_is_earlier_in_your_saved",
                    "This rule is earlier in your saved order than “{otherName}”, which also matches {trackers} on ",
                    o.otherName, trackers))
            appendRuleClients(o.environments, labels, colours)
            if (o.futureClients) {
                if (o.environments.isNotEmpty()) append(", ")
                append(tr("seeding_rules_screen.remote_clients_added_later", "remote clients added later"))
            }
            append(if (o.otherWins) tr("seeding_rules_screen.with_different_limits_so_it_applies_there",
                " with different limits, so it applies there instead of this rule.")
                else tr("seeding_rules_screen.with_different_limits_so_this_rule_applies",
                    " with different limits, so this rule applies there."))
        }, style = MaterialTheme.typography.bodySmall)
    }
    Text(tr("seeding_rules_screen.when_you_save_existing_transfers_keep_the",
        "When you save, existing transfers keep the limits they were given. Preview-only clients never receive these limits."),
        style = MaterialTheme.typography.bodySmall)
    // Each exact client in scope whose current transfers can be read now gets its own check.
    val inScope = environments.filter { draft.appliesTo(it.id) }
    inScope.filter { source.checkable(it.id) }.forEach { env ->
        if (env.previewOnly) {
            androidx.compose.runtime.key(source, env, draft, savedRules,
                io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision,
                io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision) {
                Text(tr("seeding_rules_screen.check_reported_tracker_hosts_on_missing_trackers",
                    "Check reported tracker hosts on {envLabel}. Missing trackers or privacy information may leave matches unknown. " +
                    "No limits will be applied.",
                    env.label))
                CurrentTransfersCheck(draft, savedRules, SeedingPolicy(), env, source, false, onSaveAndApply)
            }
        } else CurrentTransfersCheck(draft, savedRules, defaults[env.id] ?: SeedingPolicy(), env, source, canSave, onSaveAndApply)
    }
    val unconnected = inScope.filterNot { source.checkable(it.id) }
    val unread = unconnected.map { it.label }
    if (unread.isNotEmpty()) Text(tr("seeding_rules_screen.current_transfers_on_cant_be_checked_until",
        "Current transfers on {unread} can't be checked until Chunks is connected to {unreadCount, plural, one {it} other {them}}.",
        unread.joinToString(", "), unread.size), style = MaterialTheme.typography.bodySmall)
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
            } catch (_: Exception) { listOf(tr("seeding_rules_screen.chunks_records_for_couldnt_be_read_nothing",
                "Chunks' records for {environmentLabel} couldn't be read. Nothing was changed.",
                environment.label)) }
            reading = false
        }
    }, enabled = !reading, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("seeding_rules_screen.show_last_known_for", "Show last known for {environmentLabel}", environment.label))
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
                            plan = SeedingRuleApply.plan(draft, savedRules, environment.id,
                                read.snapshot.transfers, read.snapshot.assignment)
                            applyStore = read.snapshot.applyStore
                        }
                        currentTransferLines(draft, savedRules, environment, read.snapshot)
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) {
                listOf(tr("seeding_rules_screen.current_transfers_on_couldnt_be_read_nothing",
                    "Current transfers on {label} couldn't be read. Nothing was changed.",
                    label))
            }
            checking = false
        }
    }, enabled = !checking, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (checking) tr("seeding_rules_screen.checking_current_transfers_on", "Checking current transfers on {label}…", label) else tr("seeding_rules_screen.check_current_transfers_on",
            "Check current transfers on {label}",
            label))
    }
    lines?.let { result ->
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            result.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
    val found = plan?.takeIf { it.changes.isNotEmpty() } ?: return
    val n = found.changes.size
    val store = applyStore
    Text(tr("seeding_rules_screen.apply_to_existing_transfers_on", "Apply to existing transfers on {label}", label), fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
    if (store == null) {
        Text(tr("seeding_rules_screen.smart_seeding_isnt_applying_rules_on_so",
            "Smart Seeding isn't applying rules on {label}, so these limits can't be applied to its existing transfers. Turn on " +
            "\"Apply while Chunks is open\" for it first.",
            label), style = MaterialTheme.typography.bodySmall)
        return
    }
    Text(tr("seeding_rules_screen.different_limits_you_can_change_it_to",
        "{detail} different limits. You can change {n, plural, one {it} other {them}} to this rule's limits.",
        if (n == 1) tr("seeding_rules_screen.1_transfer_this_rule_matches_has", "1 transfer this rule matches has") else tr("seeding_rules_screen.transfers_this_rule_matches_have",
        "{n} transfers this rule matches have",
        n), n), style = MaterialTheme.typography.bodySmall)
    SeedingRuleApply.consequences(found, label).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (!confirming) {
        OutlinedButton(onClick = { confirming = true }, enabled = canSave,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("seeding_rules_screen.review_applying_to_on",
                "Review applying to {detail} on {label}",
                if (n == 1) tr("seeding_rules_screen.1_transfer", "1 transfer") else tr("seeding_rules_screen.transfers", "{n} transfers", n), label))
        }
        if (!canSave) Text(tr("seeding_rules_screen.finish_the_rule_before_applying_it", "Finish the rule before applying it."), style = MaterialTheme.typography.bodySmall)
    } else {
        Text(tr("seeding_rules_screen.save_this_rule_and_change_the_limits",
            "Save this rule and change the limits of {detail} on {label}?",
            if (n == 1) tr("seeding_rules_screen.1_existing_transfer", "1 existing transfer") else tr("seeding_rules_screen.existing_transfers",
            "{n} existing transfers",
            n), label), fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionTile(tr("seeding_rules_screen.save_and_apply", "Save and apply"), ChunksColors.Green, { onSaveAndApply(found, store) },
                Modifier.weight(1f), enabled = canSave, stacked = false)
            OutlinedButton(onClick = { confirming = false }, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                Text(tr("seeding_rules_screen.dont_apply", "Don't apply"))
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
    return tr("seeding_rules_screen.those_requirements_so_it_cant_promise_this",
        "{detail}those requirements, so it can't promise this rule meets them. Check your tracker's rules before relying on it.",
        (if (privateOnly == true) tr("seeding_rules_screen.this_rule_is_for_private_torrents", "This rule is for private torrents. ") else tr("seeding_rules_screen.this_rule_can_match_private_torrents",
        "This rule can match private torrents. ")) +
        tr("seeding_rules_screen.private_trackers_often_require_a_minimum_ratio",
            "Private trackers often require a minimum ratio or seeding time of their own. Chunks can't read or check "))
}

/**
 * MF31 acceptance 3: a rule's upload limit is for each matching transfer, never a total shared by
 * them, and a client without a per-transfer limit is named rather than given a shared throttle.
 */
internal fun uploadLimitScopeNote(policy: SeedingPolicy?, selected: List<SeedingEnvironment>): String? {
    if (selected.isEmpty()) return null
    val cap = policy?.uploadLimit ?: return null
    val without = selected.filterNot { it.perTransferUploadCap }.map { it.label }
    return tr("seeding_rules_screen.the_upload_limit_is_for_each_matching",
        "The upload limit is {capDescribe} for each matching transfer, not a total shared by them.{detail}",
        cap.describe(), if (without.isEmpty()) "" else tr("seeding_rules_screen.has_no_per_transfer_upload_limit_so",
            " {without} {withoutCount, plural, one {has} other {have}} no per-transfer upload limit, so it isn't applied there. " +
            "Chunks never turns it into a shared limit for all transfers.",
            without.joinToString(", "), without.size))
}

/** Last-known wording: counts and the owner's own limits only, always marked as a record, not a reading. */
internal fun lastKnownLines(known: SeedingLastKnown?, draftPolicy: SeedingPolicy, label: String): List<String> {
    val tail = tr("seeding_rules_screen.this_is_from_chunks_own_records_not",
        "This is from Chunks' own records, not read from {label} now, which may have changed since. Nothing is sent to {label}, and " +
        "no other client is changed.",
        label)
    if (known == null) return listOf(tr("seeding_rules_screen.chunks_has_no_records_for_it_can",
        "Chunks has no records for {label} it can show. {tail}",
        label, tail))
    val lines = mutableListOf<String>()
    val n = known.transfers
    if (n == 0) lines += tr("seeding_rules_screen.chunks_hasnt_recorded_this_rule_being_given",
        "Chunks hasn't recorded this rule being given to any transfer on {label}.",
        label)
    else {
        lines += tr("seeding_rules_screen.last_known_on_was_given_this_rules",
            "Last known: {detail} on {label} {n, plural, one {was} other {were}} given this rule's limits.",
            if (n == 1) tr("seeding_rules_screen.1_transfer", "1 transfer") else tr("seeding_rules_screen.transfers", "{n} transfers", n), label, n)
        val different = known.policies.filterKeys { it != draftPolicy }.values.sum()
        if (different > 0) lines += tr("seeding_rules_screen.has_different_limits_than_this_edit_if",
            "{different} {different, plural, one {has} other {have}} different limits than this edit. If saved, {different, plural, " +
            "one {it keeps} other {they keep}} them. Applying to existing transfers is offered only after a check while {label} is " +
            "connected.",
            different, label)
        if (known.stoppedByRule > 0) lines += tr("seeding_rules_screen.was_paused_by_this_rule",
            "{stoppedByRule} {stoppedByRule, plural, one {was} other {were}} paused by this rule.",
            known.stoppedByRule)
        if (known.uncertainStops > 0) lines += tr("seeding_rules_screen.has_a_pause_that_was_sent_but",
            "{uncertainStops} {uncertainStops, plural, one {has} other {have}} a Pause that was sent but never confirmed. Whether " +
            "{uncertainStops, plural, one {it is} other {they are}} paused is uncertain, and Chunks won't send it again.",
            known.uncertainStops)
    }
    if (known.unreadable > 0) lines += tr("seeding_rules_screen.saved_record_couldnt_be_read_and_was",
        "{unreadable} saved {unreadable, plural, one {record} other {records}} couldn't be read and {unreadable, plural, one {was} " +
        "other {were}} left out.",
        known.unreadable)
    if (!known.complete) lines += tr("seeding_rules_screen.not_every_record_was_read_so_there",
        "Not every record was read, so there may be more.")
    lines += tail
    return lines
}

/** What happened, per transfer count; never one combined success when some were left alone. */
internal fun applyReceiptMessage(receipt: SeedingRuleApply.Receipt?, planned: Int, label: String): String {
    if (receipt == null) return tr("seeding_rules_screen.saved_the_existing_transfers_on_couldnt_be",
        "Saved. The existing transfers on {label} couldn't be updated, so they keep their limits.",
        label)
    val parts = mutableListOf(tr("common.saved", "Saved."))
    if (receipt.applied > 0) parts += tr("seeding_rules_screen.changed_the_limits_of_on_smart_seeding",
        "Changed the limits of {detail} on {label}; Smart Seeding applies them at its next check while Chunks is running.",
        if (receipt.applied == 1) tr("seeding_rules_screen.1_existing_transfer",
        "1 existing transfer") else
        tr("seeding_rules_screen.existing_transfers_2", "{applied} existing transfers", receipt.applied), label)
    if (receipt.changedSinceCheck > 0) parts += tr("seeding_rules_screen.changed_after_the_check_and_was_left",
        "{changedSinceCheck} changed after the check and {changedSinceCheck, plural, one {was} other {were}} left alone; check again " +
        "to include {changedSinceCheck, plural, one {it} other {them}}.",
        receipt.changedSinceCheck)
    if (receipt.notSaved > 0) parts += tr("seeding_rules_screen.couldnt_be_updated_and_keeps_its_previous",
        "{notSaved} couldn't be updated and {notSaved, plural, one {keeps its} other {keep their}} previous limits.",
        receipt.notSaved)
    if (receipt.applied == 0 && receipt.changedSinceCheck == 0 && receipt.notSaved == 0 && planned > 0)
        parts += tr("seeding_rules_screen.no_existing_transfers_were_changed", "No existing transfers were changed.")
    return parts.joinToString(" ")
}

internal fun currentTransferLines(
    draft: SeedingRule, savedRules: List<SeedingRule>, environment: SeedingEnvironment,
    snapshot: SeedingDryRunSnapshot
): List<String> {
    val result = SeedingRuleDryRun.evaluate(draft, savedRules, environment.id,
        snapshot.transfers, snapshot.assignment)
    val lines = if (environment.previewOnly) mutableListOf(
        tr("seeding_rules_screen.preview_on_transfers_checked",
            "Preview on {environmentLabel} · {checked} transfers checked",
            environment.label, result.checked),
        tr("seeding_rules_screen.matching_this_rule_first_in_rule_order",
            "Matching this rule · {matching} · First in rule order · {wouldApply}",
            result.matching, result.wouldApply),
        tr("seeding_rules_screen.unknown_no_match",
            "Unknown · {pending} · No match · {checked}",
            result.pending, result.checked - result.pending - result.matching),
        if (environment.ariaCapAuthority != null) tr("seeding_rules_screen.nothing_was_changed_by_this_preview_only",
            "Nothing was changed by this preview. Only opted-in upload limits can apply.")
        else tr("seeding_rules_screen.nothing_was_changed_automatic_seeding_rules_are",
            "Nothing was changed. Automatic seeding rules are unavailable on this client.")
    ) else SeedingRuleDryRun.describe(result, environment.label).toMutableList()
    if (environment.previewOnly) {
        result.takenBy.forEach { (name, count) ->
            lines.add(lines.lastIndex, tr("seeding_rules_screen.matches_won_by_earlier_rule",
                "Matches won by earlier rule “{name}” · {count}",
                name, count))
        }
        // Reuse the exact same admitted snapshot. An unknown private flag may block a
        // later rule even when the draft itself needs only the tracker host.
        if (savedRules.takeWhile { it.id != draft.id }.any { it.appliesTo(environment.id) }) {
            val first = listOf(draft) + savedRules.filterNot { it.id == draft.id }
            val alternative = SeedingRuleDryRun.evaluate(draft, first, environment.id,
                snapshot.transfers) { null }
            lines.add(lines.lastIndex, tr("seeding_rules_screen.if_placed_first_this_rule_would_win",
                "If placed first, this rule would win {wouldApply} instead of {wouldApply2}. Unknown results would change from " +
                "{pending} to {pending2}.",
                alternative.wouldApply, result.wouldApply, result.pending, alternative.pending))
        }
    }
    val notes = mutableListOf<String>()
    if (snapshot.listed > snapshot.transfers.size + snapshot.unreadable) notes += tr("seeding_rules_screen.only_the_first_of_transfers_were_checked",
        "Only the first {transfersCount} of {listed} transfers were checked.",
        snapshot.transfers.size + snapshot.unreadable, snapshot.listed)
    if (snapshot.unreadable > 0) notes += tr("seeding_rules_screen.transfers_tracker_details_couldnt_be_read_so",
        "{unreadable} {unreadable, plural, one {transfer's} other {transfers'}} tracker details couldn't be read, so {unreadable, " +
        "plural, one {it wasn't} other {they weren't}} checked.",
        snapshot.unreadable)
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
    val ratioError = if (ratio.isNotBlank() && (ratioValue == null || ratioValue.signum() <= 0)) tr("seeding_rules_screen.enter_a_ratio_above_zero_such_as",
        "Enter a ratio above zero, such as 1.00") else null
    val days = maxDays.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
    val maxSeconds = SeedingDurationInput.maxDaysInSeconds(days)
    val daysError = if (maxDays.isNotBlank() && maxSeconds == null)
        tr("seeding_rules_screen.enter_whole_days_above_zero_within_the", "Enter whole days above zero within the supported range") else null
    val hours = minHours.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
    val minSeconds = SeedingDurationInput.minimumHoursInSeconds(hours)
    val hoursError = if (minHours.isNotBlank() && minSeconds == null)
        tr("seeding_rules_screen.enter_whole_hours_within_the_supported_range", "Enter whole hours within the supported range") else null
    val parsedUpload = upload.trim().takeIf { it.isNotEmpty() }?.let { RateLimit.parse(it) }
    val uploadError = parsedUpload?.exceptionOrNull()?.message
    val policy = if (listOf(ratioError, daysError, hoursError, uploadError).all { it == null }) SeedingPolicy(
        ratioGoal = ratioValue, minSeedSeconds = minSeconds, maxSeedSeconds = maxSeconds,
        uploadLimit = parsedUpload?.getOrNull(), combine = combine) else null
    onChange(policy)

    OutlinedTextField(ratio, { ratio = it }, label = { Text(tr("seeding_rules_screen.stop_at_ratio_blank_no_ratio_limit",
        "Stop at ratio (blank: no ratio limit)")) },
        modifier = Modifier.fillMaxWidth(), isError = ratioError != null, supportingText = ratioError?.let { { Text(it) } })
    OutlinedTextField(maxDays, { maxDays = it }, label = { Text(tr("seeding_rules_screen.stop_after_days_of_seeding_blank_no",
        "Stop after days of seeding (blank: no time limit)")) },
        modifier = Modifier.fillMaxWidth(), isError = daysError != null, supportingText = daysError?.let { { Text(it) } })
    OutlinedTextField(minHours, { minHours = it }, label = { Text(tr("seeding_rules_screen.seed_at_least_in_hours_optional",
        "Seed at least, in hours (optional)")) },
        modifier = Modifier.fillMaxWidth(), isError = hoursError != null, supportingText = hoursError?.let { { Text(it) } })
    OutlinedTextField(upload, { upload = it }, label = { Text(tr("seeding_rules_screen.upload_limit_per_transfer_blank_none_e",
        "Upload limit per transfer (blank: none), e.g. 24 KiB/s")) },
        modifier = Modifier.fillMaxWidth(), isError = uploadError != null,
        supportingText = { Text(uploadError ?: parsedUpload?.getOrNull()?.describe() ?: tr("seeding_rules_screen.kbit_s_are_bits_kib_s_and",
            "kbit/s are bits; KiB/s and kB/s are bytes.")) })
    if (ratioValue != null && days != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(combine == SeedingPolicy.Combine.ANY, { combine = SeedingPolicy.Combine.ANY },
            { Text(tr("seeding_rules_screen.stop_at_whichever_comes_first", "Stop at whichever comes first")) }, Modifier.heightIn(min = 48.dp))
        FilterChip(combine == SeedingPolicy.Combine.ALL, { combine = SeedingPolicy.Combine.ALL },
            { Text(tr("seeding_rules_screen.stop_only_when_both_are_reached", "Stop only when both are reached")) }, Modifier.heightIn(min = 48.dp))
    }
    policy?.let { p ->
        Text(p.describe(), style = MaterialTheme.typography.bodyMedium)
        p.warnings().forEach { ChunksBanner(tr("seeding_rules_screen.check_this_rule", "Check this rule"), it, ChunksTone.PAUSED) }
    }
    if (onSave != null && onCancel != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionTile(tr("seeding_rules_screen.save_default", "Save default"), ChunksColors.Green, { policy?.let(onSave) }, Modifier.weight(1f), enabled = policy != null, stacked = false)
        OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text(tr("common.cancel", "Cancel")) }
    }
}

/** The explicit per-server opt-in for remote Smart Seeding (default off). */
@Composable
private fun RemoteSeedingEnforcementRow(
    env: SeedingEnvironment,
    enforcement: io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch
) {
    EnforcementToggle(env.id, tr("seeding_rules_screen.apply_while_chunks_is_open", "Apply while Chunks is open"), "seeding-remote",
        enforcement, { enforcement.enabled(env.id) }, { enforcement.set(env.id, it) }) { on ->
        Text(if (on) tr("seeding_rules_screen.transfers_added_to_this_remote_client_from",
            "Transfers added to this remote client from now on follow these rules while Chunks is open and connected. Chunks stops a " +
            "transfer at most once and never deletes anything.")
            else tr("seeding_rules_screen.off_nothing_is_sent_to_this_remote", "Off: nothing is sent to this remote client."), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun AriaLimitEnforcement(
    authority: String, enforcement: io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch
) {
    Text(tr("seeding_rules_screen.after_the_first_inventory_each_time_you",
        "After the first inventory each time you enable this, matching tracker rules can set upload limits on new aria2 transfers " +
        "while Chunks is open. A changed limit can be set again. Turning this off leaves current limits in place. No automatic Stop " +
        "or deletion."))
    Text(tr("seeding_rules_screen.a_daemon_restart_needs_a_new_baseline",
        "A daemon restart needs a new baseline. Rules wait for pending magnets. For resolved magnets only the linked payload can " +
        "receive a limit. Rules requiring a private or public flag cannot be confirmed."))
    EnforcementToggle(authority, tr("seeding_rules_screen.apply_aria2_upload_limits_while_chunks_is", "Apply aria2 upload limits while Chunks is open"),
        "seeding-aria2", enforcement, { enforcement.ariaActivation(authority) != null }, { enforcement.setAriaCaps(authority, it) })
}

/** One client's enforcement switch. It shows what applies now, and says so when storage did not confirm that. */
@Composable
private fun EnforcementToggle(
    client: String, label: String, identity: String,
    enforcement: io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch,
    read: () -> Boolean, write: (Boolean) -> Boolean, about: @Composable (Boolean) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var shown by remember(client) { mutableStateOf<Boolean?>(null) }
    var busy by remember(client) { mutableStateOf(true) }
    var unconfirmed by remember(client) { mutableStateOf(false) }
    suspend fun refresh() {
        val (on, unsaved) = withContext(Dispatchers.IO) { read() to enforcement.unconfirmed() }
        shown = on
        unconfirmed = unsaved
        busy = false
    }
    fun save(wanted: Boolean) {
        busy = true
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { write(wanted) }
            refresh()
        }
    }
    androidx.compose.runtime.LaunchedEffect(client) { refresh() }
    val on = shown == true
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = on, enabled = !busy, role = Role.Switch, onValueChange = ::save)
        .testTag(ChunksSemantics.SEEDING_REMOTE_ENFORCEMENT), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        ChunksSwitch(identity = identity, checked = on, enabled = !busy, onCheckedChange = null)
    }
    if (shown != null) about(on)
    if (unconfirmed) {
        Text(tr("seeding_rules_screen.the_last_switch_change_could_not_be",
            "The last switch change could not be saved. This switch shows what applies now, but it could be different after Chunks " +
            "restarts."), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { save(on) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("seeding_rules_screen.save_it_as_shown", "Save it as shown"))
        }
    }
}
