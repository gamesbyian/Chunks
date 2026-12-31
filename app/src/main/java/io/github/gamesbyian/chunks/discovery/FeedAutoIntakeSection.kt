package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.padding
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.LocalTransferConditions
import io.github.gamesbyian.chunks.DeviceTransferConditions

import io.github.gamesbyian.chunks.CompletionHours
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.Checkbox
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.RadioButton
import io.github.gamesbyian.chunks.ChunksSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.AddClientLabel
import io.github.gamesbyian.chunks.RemoteBackgroundMonitor
import io.github.gamesbyian.chunks.AdditionalClientFeedIntake
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Main thread only. A queued turn-off must survive leaving Options or finishing the Activity. */
internal object IntakeEdits {
    private val owner = kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate)
    private var last: kotlinx.coroutines.Job? = null
    private var failed = false
    fun settled() = !failed && last?.isCompleted != false
    fun submit(action: suspend () -> Boolean, result: (Boolean) -> Unit) {
        val previous = last
        last = owner.launch {
            previous?.join()
            val ok = try {
                withContext(Dispatchers.IO) { action() }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                failed = true
                throw cancel
            } catch (_: Exception) {
                false
            }
            if (!ok) failed = true
            result(ok)
        }
    }
}

private fun localVisible(context: android.content.Context) = TransferPrivacyPolicyStore(context)
    .mode(io.github.gamesbyian.chunks.TransferCollectionStore.LOCAL_ENGINE_SCOPE) ==
    io.github.gamesbyian.chunks.privacy.TransferLockMode.NEVER

private class IntakeView(val rules: Map<String, FeedAutoIntake.Rule>, val journal: List<FeedAutoIntake.Record>, val readable: Boolean,
                         val clients: List<Pair<String, String>>, val limits: Map<String, FeedAutoIntake.Limits>, val full: Set<String>, val showLocal: Boolean)

/** O027: the consents, per-feed rules and recent outcomes of automatic feed intake. */
@Composable
internal fun FeedAutoIntakeSection(gate: DiscoveryGate, feeds: List<FeedSubscription>, savedFilters: List<String>) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val privacyRevision = TransferPrivacyPolicyStore.revision
    var view by remember(privacyRevision) { mutableStateOf<IntakeView?>(null) }
    var notice by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(gate.settings) }
    var confirmIntake by remember { mutableStateOf(false) }
    var forgetUnconfirmed by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<FeedSubscription?>(null) }
    LaunchedEffect(refresh, privacyRevision) {
        view = withContext(Dispatchers.IO) {
            val store = FeedAutoIntake.Store(context)
            val saved = try { RemoteBackgroundMonitor.savedClients(context).filter(RemoteBackgroundMonitor::takesFeeds) }
                catch (_: Exception) { emptyList() }
            val clients = saved.map { it.id to "${it.label} · " +
                    io.github.gamesbyian.chunks.RemoteProtocolLabels.kind(it.backend) }
            val limits = saved.filter(AdditionalClientFeedIntake::serves).associate {
                it.id to FeedAutoIntake.Limits(noLabel = true, documentsOnly = AdditionalClientFeedIntake.documentsOnly(it)) }
            val showLocal = localVisible(context)
            val overview = store.overview()
            val visibleJournal = if (showLocal) overview.journal else overview.journal.filter { it.profileId != "local" }
            IntakeView(overview.rules, visibleJournal, overview.readable,
                listOf("local" to tr("discovery.feed_auto_intake_section.this_device_downloads_chunks_downloads",
                    "This device · Downloads/Chunks Downloads")) + clients.filterNot { it.first == "local" },
                limits, overview.full, showLocal)
        }
        settings = gate.settings
    }
    fun save(action: suspend () -> Boolean, failure: String) {
        IntakeEdits.submit(action) { ok ->
            notice = if (ok) "" else failure
            refresh++
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("discovery.feed_auto_intake_section.automatic_intake", "Automatic intake"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(tr("discovery.feed_auto_intake_section.add_new_matching_feed_items_to_a",
            "Add new matching feed items to a saved client without opening Add. Checks run at the chosen interval or later, only " +
            "while Chunks is open and that client is connected, or in background checks you allow for that client. The first check " +
            "records the feed without adding anything. Only items with one exact v1 magnet, or, where a rule allows it, an HTTPS " +
            ".torrent link whose file matches the feed's v1 hash, are added, each once. qBittorrent {fullIDENTITYVERSIONSTEXT} also " +
            "takes v2 and hybrid items. During later checks Chunks can read up to three pending states per client for 24 hours. It " +
            "never resends the request.",
            io.github.gamesbyian.chunks.rpc.QBittorrentClient.FULL_IDENTITY_VERSIONS_TEXT), style = MaterialTheme.typography.bodySmall)
        SwitchRow(tr("discovery.feed_auto_intake_section.allow_automatic_intake", "Allow automatic intake"), settings.automaticIntake) { on ->
            if (on) confirmIntake = true
            else save({ gate.setAutomaticIntake(false) }, tr("discovery.feed_auto_intake_section.could_not_save_automatic_intake_is_off",
                "Could not save. Automatic intake is off for now."))
        }
        if (settings.automaticIntake) SwitchRow(tr("discovery.feed_auto_intake_section.start_automatically_after_auto_add",
            "Start automatically after auto-add"), settings.autoStartAfterIntake) { on ->
            save({ gate.setAutoStart(on) }, tr("discovery.feed_auto_intake_section.could_not_save_the_start_choice",
                "Could not save the Start choice."))
        }
        val current = view
        if (current == null) Text(tr("common.loading", "Loading…"))
        else {
            feeds.forEach { feed ->
                val rule = current.rules[feed.id]?.takeIf { it.feedBinding == FeedAutoIntake.binding(feed) }
                val client = rule?.let { r -> current.clients.firstOrNull { it.first == r.profileId }?.second }
                Text(feed.label, style = MaterialTheme.typography.titleSmall)
                Text(when {
                    current.rules[feed.id] != null && rule == null -> tr("discovery.feed_auto_intake_section.paused_this_feed_changed_set_it_up",
                        "Paused: this feed changed. Set it up again.")
                    rule == null -> tr("common.off", "Off")
                    rule.localDownloads && !current.showLocal -> tr("discovery.feed_auto_intake_section.paused_while_local_privacy_lock_is_enabled",
                        "Paused while Local privacy lock is enabled.")
                    feed.id in current.full -> tr("discovery.feed_auto_intake_section.automatic_adds_paused_this_feeds_duplicate_protection",
                        "Automatic adds paused. This feed’s duplicate protection is full. Review new items manually. Clearing " +
                        "receipts will not free space.")
                    client == null -> tr("discovery.feed_auto_intake_section.paused_its_client_is_no_longer_saved",
                        "Paused: its client is no longer saved.")
                    rule.paused -> tr("discovery.feed_auto_intake_section.paused_start_requested",
                        "Paused · {client} · {start, select, yes {Start requested} other {Stopped}}",
                        client, rule.start)
                    rule.baseline == null -> tr("discovery.feed_auto_intake_section.on_start_links_first_check_pending",
                        "On · {client} · {start, select, yes {Start} other {Stopped}}{links, select, yes { · links} other {}} · first " +
                        "check pending",
                        client, rule.start, rule.links || rule.localFiles)
                    else -> tr("discovery.feed_auto_intake_section.on_start_links",
                        "On · {client} · {start, select, yes {Start} other {Stopped}}{links, select, yes { · links} other {}}",
                        client, rule.start, rule.links || rule.localFiles)
                }, style = MaterialTheme.typography.bodySmall)
                if (rule != null && (!rule.localDownloads || current.showLocal)) {
                    val due = if (rule.nextDueMillis > 0) DateFormat.getDateTimeInstance().format(Date(rule.nextDueMillis)) else null
                    if (rule.conditions.enabled) Text(tr("discovery.feed_auto_intake_section.requires_on_this_device",
                        "Requires on this device · {unmet}",
                        rule.conditions.unmet(DeviceTransferConditions(null, null, null, null)).joinToString()))
                    if (rule.utcDays != 127) Text(tr("discovery.feed_auto_intake_section.utc_days",
                        "UTC days · {filter}",
                        java.time.DayOfWeek.values()
                        .filter(rule::includes).joinToString { it.name.take(3) }))
                    rule.window?.let { Text(tr("discovery.feed_auto_intake_section.intake_window_utc", "Intake window · {value} UTC", it)) }
                    rule.maxPayloadMiB?.let { Text(tr("discovery.feed_auto_intake_section.only_torrent_links_verified_size_up_to",
                        "Only .torrent links · verified size up to {value} MiB each",
                        it)) }
                    if (rule.notify) Text(tr("discovery.feed_auto_intake_section.notifies_you_when_it_adds_something",
                        "Notifies you when it adds something"))
                    rule.folder?.let { Text(tr("discovery.feed_auto_intake_section.saves_to_on_the_client",
                        "Saves to {value} on the client",
                        it)) }
                    rule.label?.let { Text(tr("discovery.feed_auto_intake_section.sets_the_label_on_the_client",
                        "Sets the label “{value}” on the client",
                        it)) }
                    Text(tr("discovery.feed_auto_intake_section.up_to_add_attempts_per_check",
                        "Up to {perCheck} Add attempts per check",
                        rule.perCheck))
                    Text(intervalLabel(rule.intervalHours) + (due?.let { tr("discovery.feed_auto_intake_section.next_check_no_earlier_than",
                        " · Next check no earlier than {value}",
                        it) } ?: ""))
                }
                if (rule?.localDownloads == true && current.showLocal && rule.localFiles)
                    Text(if (rule.start && rule.localFileStart) tr("discovery.feed_auto_intake_section.local_single_file_torrent_start_requested",
                        "Local single-file .torrent Start requested") else tr("discovery.feed_auto_intake_section.local_torrent_files_stay_stopped",
                        "Local .torrent files stay stopped"))
                if (rule?.localDownloads == true && current.showLocal && rule.localFolders) Text(tr("discovery.feed_auto_intake_section.flat_folders_allowed_always_stopped",
                    "Flat folders allowed · always stopped"))
                if (rule?.localDownloads == true && current.showLocal && rule.localBackground) Text(if (rule.localClosed) tr("discovery.feed_auto_intake_section.also_when_minimized_or_closed_during_local",
                    "Also when minimized or closed during Local transfers") else tr("discovery.feed_auto_intake_section.also_while_minimized_during_local_transfers",
                    "Also while minimized during Local transfers"))
                if (rule != null && (!rule.localDownloads || current.showLocal)) {
                    val filter = savedFilters.firstOrNull { DiscoveryWatchPolicy.filterIdentity(it) == rule.filter }
                    io.github.gamesbyian.chunks.retryLine(rule.failures, rule.issue, rule.nextDueMillis.takeUnless { rule.paused })?.let {
                        Text(it, color = MaterialTheme.colorScheme.error)
                    }
                    val resume = rule.paused
                    var skipListed by remember(rule) { mutableStateOf(false) }
                    if (resume && rule.baseline != null) {
                        SwitchRow(tr("discovery.feed_auto_intake_section.skip_items_listed_at_the_next_successful",
                            "Skip items listed at the next successful check"), skipListed) { skipListed = it }
                    }
                    val reviewedSkip = skipListed
                    if (resume) Text((if (reviewedSkip || rule.baseline == null)
                        tr("discovery.feed_auto_intake_section.the_first_successful_check_records_all_listed",
                            "The first successful check records all listed items without adding them. Later arrivals may qualify. ")
                        else tr("discovery.feed_auto_intake_section.matching_entries_published_while_paused_may_be",
                            "Matching entries published while paused may be added automatically. ")) +
                        tr("discovery.feed_auto_intake_section.filter",
                            "Filter · {filter}",
                            filter ?: tr("common.unavailable", "Unavailable")) + if (rule.links) tr("discovery.feed_auto_intake_section.includes_torrent_links",
                            " · Includes .torrent links") else "")
                    else Text(tr("discovery.feed_auto_intake_section.pausing_stops_new_checks_requests_already_sent",
                        "Pausing stops new checks. Requests already sent can still complete."))
                    OutlinedButton(onClick = {
                        save({
                            (!resume || !rule.localDownloads || localVisible(context)) &&
                                FeedAutoIntake.Store(context).togglePause(rule, reviewedSkip)
                        }, tr("discovery.feed_auto_intake_section.could_not_confirm_this_change_check_the",
                            "Could not confirm this change. Check the current rule."))
                    }, enabled = !resume || (settings.automaticIntake && client != null && filter != null),
                        modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (reviewedSkip) tr("discovery.feed_auto_intake_section.resume_and_skip_listed_items",
                            "Resume and skip listed items") else if (resume) tr("discovery.feed_auto_intake_section.resume_automatic_intake",
                            "Resume automatic intake") else tr("discovery.feed_auto_intake_section.pause_automatic_intake",
                            "Pause automatic intake"))
                    }
                    if (!resume && rule.nextDueMillis < System.currentTimeMillis() + 24 * FeedAutoIntake.INTERVAL_MS) {
                        Text(tr("discovery.feed_auto_intake_section.postponing_keeps_the_last_check_items_still",
                            "Postponing keeps the last check. Items still listed later can qualify."))
                        OutlinedButton({
                            val now = System.currentTimeMillis()
                            save({ FeedAutoIntake.Store(context).postponeDay(rule, now) },
                                tr("discovery.feed_auto_intake_section.could_not_postpone_this_check_review_the",
                                    "Could not postpone this check. Review the current schedule."))
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.feed_auto_intake_section.postpone_checks_for_24_hours",
                            "Postpone checks for 24 hours")) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { editing = feed }, enabled = settings.automaticIntake,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(if (rule == null) tr("discovery.feed_auto_intake_section.set_up",
                            "Set up…") else tr("common.change", "Change…")) }
                    if (current.rules[feed.id] != null) OutlinedButton(onClick = {
                        save({ FeedAutoIntake.Store(context).setRule(null, feed.id) }, tr("discovery.feed_auto_intake_section.could_not_turn_off_this_rule",
                            "Could not turn off this rule."))
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.turn_off", "Turn off")) }
                }
            }
            val journal = current.journal
            if (!current.readable) {
                Text(tr("discovery.feed_auto_intake_section.chunks_cannot_read_its_automatic_intake_records",
                    "Chunks cannot read its automatic intake records, so nothing is added automatically. Resetting keeps readable " +
                    "rules, which start again from each feed as it is."),
                    color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { save({ FeedAutoIntake.Store(context).reset() }, tr("common.could_not_reset", "Could not reset.")) },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.feed_auto_intake_section.reset_automatic_intake",
                        "Reset automatic intake")) }
            } else if (journal.isNotEmpty()) {
                Text(tr("discovery.feed_auto_intake_section.recent_automatic_adds", "Recent automatic adds"), style = MaterialTheme.typography.titleSmall)
                IntakeReceipts(journal, feeds, current.clients, gate) { refresh++ }
                OutlinedButton(onClick = { save({ FeedAutoIntake.Store(context).clear(includeUnconfirmed = false, includeLocal = localVisible(context)) }, tr("common.could_not_clear_records",
                    "Could not clear records.")) },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.feed_auto_intake_section.clear_finished_records",
                        "Clear finished records")) }
                if (journal.any { it.state.open }) OutlinedButton(onClick = { forgetUnconfirmed = true },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.feed_auto_intake_section.forget_unconfirmed_records",
                        "Forget unconfirmed records…")) }
            }
        }
        if (notice.isNotEmpty()) Text(notice, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (forgetUnconfirmed) ReviewableAlertDialog(onDismissRequest = { forgetUnconfirmed = false },
        title = { Text(tr("discovery.feed_auto_intake_section.forget_unconfirmed_records_2", "Forget unconfirmed records?")) },
        text = { Text(tr("discovery.feed_auto_intake_section.chunks_stops_checking_the_client_for_these",
            "Chunks stops checking the client for these adds. Check the client yourself: some may have been added. The same feed " +
            "items are still not sent again.")) },
        confirmButton = { TextButton(onClick = {
            forgetUnconfirmed = false
            save({ FeedAutoIntake.Store(context).clear(includeUnconfirmed = true, includeLocal = localVisible(context)) }, tr("common.could_not_clear_records",
                "Could not clear records."))
        }) { Text(tr("common.forget", "Forget")) } },
        dismissButton = { TextButton(onClick = { forgetUnconfirmed = false }) { Text(tr("common.cancel", "Cancel")) } })
    if (confirmIntake) ReviewableAlertDialog(onDismissRequest = { confirmIntake = false },
        title = { Text(tr("discovery.feed_auto_intake_section.allow_automatic_intake_2", "Allow automatic intake?")) },
        text = { Text(tr("discovery.feed_auto_intake_section.feeds_you_set_up_can_add_transfers",
            "Feeds you set up can add transfers to your clients without a review in Add. A feed or filter can be wrong or change. " +
            "Added transfers can download data and reveal your IP address to peers once started. Chunks keeps the torrent hash of " +
            "each automatic add on this device to avoid repeats.")) },
        confirmButton = { TextButton(onClick = {
            confirmIntake = false
            save({ gate.setAutomaticIntake(true) }, tr("discovery.feed_auto_intake_section.could_not_save_automatic_intake_stays_off",
                "Could not save. Automatic intake stays off."))
        }) { Text(tr("common.allow", "Allow")) } },
        dismissButton = { TextButton(onClick = { confirmIntake = false }) { Text(tr("common.cancel", "Cancel")) } })
    val feed = editing ?: return
    RuleEditor(feed, savedFilters, view?.clients.orEmpty(), view?.limits.orEmpty(), view?.rules?.get(feed.id)?.takeIf {
        it.feedBinding == FeedAutoIntake.binding(feed)
    }, onDismiss = { editing = null }) { rule ->
        editing = null
        save({ FeedAutoIntake.Store(context).setRule(rule, feed.id) }, tr("discovery.feed_auto_intake_section.could_not_confirm_this_rule_check_saved",
            "Could not confirm this rule. Check saved rules before trying again."))
    }
}

@Composable
internal fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        ChunksSwitch(identity = label, checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun RuleEditor(feed: FeedSubscription, filters: List<String>, clients: List<Pair<String, String>>,
                       limits: Map<String, FeedAutoIntake.Limits>, existing: FeedAutoIntake.Rule?, onDismiss: () -> Unit, onSave: (FeedAutoIntake.Rule) -> Unit) {
    fun limitsOf(id: String?) = limits[id] ?: FeedAutoIntake.Limits()
    val usable = remember(filters) {
        filters.filter { DiscoveryFilter.parse(it).let { f -> !f.isEmpty && f.invalid.isEmpty() } }
    }
    var filter by remember(feed) { mutableStateOf(usable.firstOrNull { DiscoveryWatchPolicy.filterIdentity(it) == existing?.filter }) }
    var client by remember(feed) { mutableStateOf(clients.firstOrNull { it.first == existing?.profileId }?.first) }
    var start by remember(feed) { mutableStateOf(existing?.start ?: false) }
    var days by remember(feed) { mutableStateOf(existing?.utcDays ?: 127) }
    var window by remember(feed) { mutableStateOf(existing?.window?.toString().orEmpty()) }
    val range = CompletionHours.parse(window)
    val validHours = window.isEmpty() || range != null
    var conditions by remember(feed) { mutableStateOf(existing?.conditions ?: LocalTransferConditions()) }
    var limit by remember(feed) { mutableStateOf(existing?.perCheck ?: FeedAutoIntake.MAX_PER_CHECK) }
    var hours by remember(feed) { mutableStateOf(existing?.intervalHours ?: 1) }
    var folders by remember(feed) { mutableStateOf(existing?.localFolders == true) }
    var closed by remember(feed) { mutableStateOf(existing?.localClosed == true) }
    var background by remember(feed) { mutableStateOf(existing?.localBackground == true) }
    var links by remember(feed) { mutableStateOf(if (client == "local") existing?.localFiles == true else existing?.links == true) }
    var maximum by remember(feed) { mutableStateOf(existing?.maxPayloadMiB?.toString().orEmpty()) }
    val upper = if (client == "local") 64 else 1048576
    val cap = maximum.toIntOrNull()?.takeIf { it in 1..upper }
    val validCap = maximum.isEmpty() || (links && cap != null)
    var folder by remember(feed) { mutableStateOf(existing?.folder.orEmpty()) }
    val folderProblem = folder.trim().takeIf { client != "local" && it.isNotEmpty() }?.let(FeedAutoIntake::folderProblem)
    var notify by remember(feed) { mutableStateOf(existing?.notify ?: true) }
    var label by remember(feed) { mutableStateOf(existing?.label.orEmpty()) }
    val labelProblem = if (client == "local") null else AddClientLabel.problem(label)
    var fileStart by remember(feed) {
        mutableStateOf(existing?.localFileStart == true && client == "local" && start && links)
    }
    ReviewableAlertDialog(onDismissRequest = onDismiss,
        title = { Text(tr("discovery.feed_auto_intake_section.automatic_intake_from", "Automatic intake from {feedLabel}", feed.label)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("discovery.feed_auto_intake_section.only_items_matching_this_saved_filter_are",
                    "Only items matching this saved filter are added."))
                if (usable.isEmpty()) Text(tr("discovery.feed_auto_intake_section.save_a_filter_in_filters_first_an",
                    "Save a filter in Filters first. An empty filter is not allowed here."))
                usable.forEach { text ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(filter == text, role = Role.RadioButton) { if (filter != text) { closed = false; folders = false; fileStart = false }; filter = text },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("FeedAutoIntakeSection.1", filter == text, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(text)
                    }
                }
                Text(tr("discovery.feed_auto_intake_section.add_to_this_saved_client", "Add to this saved client"))

                clients.forEach { (id, name) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(client == id, role = Role.RadioButton) { if (client != id) { client = id; folder = ""; start = false; links = limitsOf(id).documentsOnly; label = ""; background = false; closed = false; folders = false; fileStart = false } },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("FeedAutoIntakeSection.2", client == id, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(name)
                    }
                }
                if (limitsOf(client).documentsOnly) Text(tr("discovery.feed_auto_intake_section.only_torrent_links_are_added_here_not",
                    "Only .torrent links are added here, not magnets."))
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(start, role = Role.Checkbox) { closed = false; start = it; if (!it) fileStart = false },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("FeedAutoIntakeSection.3", start, onCheckedChange = null)
                    Text(tr("discovery.feed_auto_intake_section.start_after_adding_also_needs_start_automatically",
                        "Start after adding. Also needs Start automatically after auto-add."))
                }
                if (client == "local") {
                    SwitchRow(tr("discovery.feed_auto_intake_section.also_check_when_chunks_is_minimized_while",
                        "Also check when Chunks is minimized while a Local transfer is running"), background) { closed = false; background = it }
                    if (background) {
                        SwitchRow(tr("discovery.feed_auto_intake_section.continue_even_after_closing_chunks_during_the",
                            "Continue even after closing Chunks during the same Local transfer session"), closed) { closed = it }
                        Text(tr("discovery.feed_auto_intake_section.scheduled_checks_can_use_mobile_data_and",
                            "Scheduled checks can use mobile data and saved sign-ins while the screen is off. Closing Chunks ends " +
                            "checks unless you allow continuation. Stopping all Local transfers or ending the process ends " +
                            "continuation. Checks never start a background service."))
                    }
                    Text(tr("discovery.feed_auto_intake_section.with_local_privacy_lock_off_add_v1",
                        "With Local privacy lock off, add v1 magnets containing a hash and optional name to Downloads/Chunks " +
                        "Downloads. Use only trusted public feeds. Fetching metadata can reveal your IP even with Start off. " +
                        "Trackerless magnets need peer discovery such as DHT. Downloads can check and replace matching files in this " +
                        "folder. No artwork lookup. Local .torrent links register stopped first and by default require a single " +
                        "public file up to 64 MiB, with only an info dictionary and no trackers or web seeds."))
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(links, role = Role.Checkbox) { closed = false; folders = false; links = it; if (!it) fileStart = false },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("FeedAutoIntakeSection.4", links, onCheckedChange = null)
                    Text(tr("discovery.feed_auto_intake_section.also_download_torrent_links_from_this_feeds",
                        "Also download .torrent links from this feed's own site, using any saved sign-in for that site. The file is " +
                        "added only if it has the v1 hash the feed states. A hybrid file needs a client that takes v2 torrents."))
                }
                if (!links && limitsOf(client).documentsOnly) Text(tr("discovery.feed_auto_intake_section.allow_torrent_links_to_use_this_client",
                    "Allow .torrent links to use this client."))
                if (client == "local" && links) {
                    SwitchRow(tr("discovery.feed_auto_intake_section.also_add_new_flat_folders_always_stopped",
                        "Also add new flat folders, always stopped"), folders) { closed = false; folders = it }
                    if (folders) Text(tr("discovery.feed_auto_intake_section.only_public_v1_folders_with_2_32",
                        "Only public v1 folders with 2–32 files, no subfolders, no trackers or web seeds, and up to 64 MiB total. " +
                        "Existing folders are skipped."))
                    if (start) SwitchRow(tr("discovery.feed_auto_intake_section.also_start_newly_added_single_file_torrents",
                        "Also start newly added single-file torrents after checking queue capacity"), fileStart) { closed = false; fileStart = it }
                    Text(if (start && fileStart) tr("discovery.feed_auto_intake_section.each_eligible_file_can_download_immediately_and",
                        "Each eligible file can download immediately and use mobile data. A refused Start is never retried.")
                        else tr("discovery.feed_auto_intake_section.local_torrent_files_stay_stopped_2",
                            "Local .torrent files stay stopped."))
                }
                if (links || maximum.isNotEmpty()) {
                    OutlinedTextField(maximum, { value ->
                        if (value.length <= 7 && value.all { it in '0'..'9' }) {
                            maximum = value
                            closed = false
                            fileStart = false
                        }
                    }, singleLine = true, isError = !validCap, label = { Text(tr("discovery.feed_auto_intake_section.maximum_payload_per_torrent_in_mib_optional",
                        "Maximum payload per torrent in MiB (optional)")) })
                    Text(tr("discovery.feed_auto_intake_section.enter_1_to_accept_only_same_site",
                        "Enter 1–{upper} to accept only same-site .torrent links without magnets. Chunks checks the size in the " +
                        "hash-matched definition before Add. Reading that file still uses data. Clear the limit to allow magnets " +
                        "again.",
                        upper))
                    if (!links) Text(tr("discovery.feed_auto_intake_section.allow_same_site_links_or_clear_the",
                        "Allow same-site links or clear the limit before saving."))
                }
                if (client != null && client != "local") {
                    OutlinedTextField(folder, { folder = it }, singleLine = true, isError = folderProblem != null,
                        label = { Text(tr("discovery.feed_auto_intake_section.folder_on_the_client_optional",
                            "Folder on the client (optional)")) })
                    Text(folderProblem ?: tr("discovery.feed_auto_intake_section.leave_blank_for_the_clients_own_folder",
                        "Leave blank for the client's own folder. The client must be allowed to write there, and an Add that it puts " +
                        "elsewhere stays unconfirmed."), style = MaterialTheme.typography.bodySmall)
                    if (!limitsOf(client).noLabel) OutlinedTextField(label, { label = it }, singleLine = true, isError = labelProblem != null,
                        label = { Text(tr("discovery.feed_auto_intake_section.label_on_the_client_optional",
                            "Label on the client (optional)")) })
                    if (!limitsOf(client).noLabel) Text(labelProblem ?: tr("discovery.feed_auto_intake_section.set_once_each_new_transfer_is_confirmed",
                        "Set once each new transfer is confirmed. On qBittorrent this is its category. Deluge needs its Label plugin."), style = MaterialTheme.typography.bodySmall)
                }
                IntakeNoticeChoice(notify) { notify = it }
                IntakeConditions(conditions) { conditions = it }
                Text(tr("discovery.feed_auto_intake_section.maximum_new_add_attempts_from_this_feed",
                    "Maximum new Add attempts from this feed per check"))
                for (count in 1..FeedAutoIntake.MAX_PER_CHECK) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(limit == count, role = Role.RadioButton) {
                        limit = count
                    }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("FeedAutoIntakeSection.5", limit == count, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(if (count == 1) tr("discovery.feed_auto_intake_section.1_attempt", "1 attempt") else tr("discovery.feed_auto_intake_section.attempts", "{count} attempts", count))
                    }
                }
                Text(tr("discovery.feed_auto_intake_section.other_matches_wait_for_a_later_check",
                    "Other matches wait for a later check if still listed. All feeds share a limit of three Add attempts per client. " +
                    "This feed’s .torrent downloads have the same separate limit as its Add attempts."))
                IntakeInterval(hours) { hours = it }
                IntakeDays(days) { bit, on -> days = if (on) days or bit else days and bit.inv() }
                OutlinedTextField(window, { window = it.take(12) }, singleLine = true, isError = !validHours,
                    label = { Text(tr("discovery.feed_auto_intake_section.daily_intake_hours_in_utc_optional",
                        "Daily intake hours in UTC (optional)")) })
                Text(tr("discovery.feed_auto_intake_section.for_example_22_30_06_00_includes",
                    "For example, 22:30-06:00 includes the start and excludes the end. Leave blank for any time. This limits " +
                    "automatic feed reads and new Add requests. Checks may miss short windows. Already submitted work, active " +
                    "downloads and separate subscription alerts can continue."))
                val previewFilter = filter
                if (previewFilter != null && previewFilter in usable && clients.any { it.first == client })
                    IntakeSample(feed, previewFilter, client == "local", links, maximum.isNotEmpty())
                Text(tr("discovery.feed_auto_intake_section.saving_starts_again_from_the_feed_as",
                    "Saving starts again from the feed as it is now. The first check records existing items. Later checks may be " +
                    "delayed by connection, permission or retry limits."))
            }
        },
        confirmButton = {
            val chosenFilter = filter
            val chosenClient = client
            TextButton(enabled = (links || !limitsOf(client).documentsOnly) && labelProblem == null && folderProblem == null && validCap && days != 0 && validHours && chosenFilter != null && chosenClient != null, onClick = {
                if (labelProblem != null || folderProblem != null || !validCap || days == 0 || !validHours || chosenFilter == null || chosenClient == null) return@TextButton
                onSave(FeedAutoIntake.Rule(feed.id, FeedAutoIntake.binding(feed), DiscoveryWatchPolicy.filterIdentity(chosenFilter),
                    chosenClient, start, revision = java.util.UUID.randomUUID().toString(), label = AddClientLabel.chosen(label).takeIf { chosenClient != "local" },
                    notify = notify, folder = folder.trim().takeIf { it.isNotEmpty() && chosenClient != "local" }, links = links && chosenClient != "local", localDownloads = chosenClient == "local",
                    localFiles = links && chosenClient == "local", localBackground = background && chosenClient == "local",
                    localFolders = chosenClient == "local" && links && folders,
                    localClosed = closed && background && chosenClient == "local",
                    utcDays = days, perCheck = limit, maxPayloadMiB = cap, intervalHours = hours, window = range, conditions = conditions, localFileStart = chosenClient == "local" && links && start && fileStart))
            }) { Text(tr("discovery.feed_auto_intake_section.turn_on", "Turn on")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("common.cancel", "Cancel")) } })
}

internal enum class IntakeOutcome(private val labelMessage: Message) {
    ALL(message("discovery.feed_auto_intake_section.all_records", "All records")),
    OPEN(message("discovery.feed_auto_intake_section.unconfirmed_submissions", "Unconfirmed submissions")),
    OBSERVED(message("discovery.feed_auto_intake_section.requested_state_seen_later", "Requested state seen later")),
    PENDING(message("common.requested_state_not_confirmed", "Requested state not confirmed")),
    REFUSED(message("common.refused_before_sending", "Refused before sending"));
    val label: String get() = labelMessage.text

    fun accepts(record: FeedAutoIntake.Record): Boolean = when (this) {
        ALL -> true
        OPEN -> record.state.open
        OBSERVED -> record.state == FeedAutoIntake.State.OBSERVED
        PENDING -> record.state == FeedAutoIntake.State.PENDING
        REFUSED -> record.state == FeedAutoIntake.State.REFUSED
    }
}

internal fun intakeMatches(records: List<FeedAutoIntake.Record>, outcome: IntakeOutcome, query: String,
                          feedName: (String) -> String?, clientName: (String) -> String?): List<FeedAutoIntake.Record> {
    val term = query.trim()
    if (outcome == IntakeOutcome.ALL && term.isEmpty()) return records
    return records.filter { row ->
        outcome.accepts(row) && (term.isEmpty() || row.hash.contains(term, ignoreCase = true) ||
            feedName(row.feedId)?.contains(term, ignoreCase = true) == true ||
            clientName(row.profileId)?.contains(term, ignoreCase = true) == true)
    }
}

@Composable
private fun IntakeReceipts(records: List<FeedAutoIntake.Record>, feeds: List<FeedSubscription>,
                           clients: List<Pair<String, String>>, gate: DiscoveryGate, refresh: () -> Unit) {
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val privacy = TransferPrivacyPolicyStore.revision
    val ticket = remember(gate, records, foreground, privacy) { gate.begin() }
    var outcome by remember(records) { mutableStateOf(IntakeOutcome.ALL) }
    var query by remember(TransferPrivacyRuntime.visibilityRevision, privacy) { mutableStateOf("") }
    val feedLabels = remember(feeds) { feeds.groupBy { it.id }.mapValues { (_, rows) -> rows.singleOrNull()?.label } }
    val clientLabels = remember(clients) { clients.groupBy { it.first }.mapValues { (_, rows) -> rows.singleOrNull()?.second } }
    fun feedName(id: String) = feedLabels[id]
    fun clientName(id: String) = clientLabels[id]
    val selected = remember(records, feedLabels, clientLabels, outcome, query) {
        intakeMatches(records, outcome, query, ::feedName, ::clientName)
    }
    var page by remember(selected, outcome, query) { mutableIntStateOf(0) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = refresh, modifier = button) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("discovery.feed_auto_intake_section.refresh_saved_records",
        "Refresh saved records")) }
    OutlinedTextField(query, { query = it.take(120) }, label = { Text(tr("discovery.feed_auto_intake_section.find_a_feed_client_or_torrent_hash",
        "Find a feed, client or torrent hash")) }, singleLine = true)
    val counts = remember(records) { IntakeOutcome.entries.map { option -> records.count(option::accepts) } }
    IntakeOutcome.entries.forEachIndexed { index, option ->
        val count = counts[index]
        if (count > 0) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(outcome == option, role = Role.RadioButton) { outcome = option },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton("FeedAutoIntakeSection.6", outcome == option, onClick = null, modifier = Modifier.padding(end = 10.dp))
            Text("${option.label} · $count")
        }
    }
    if (outcome == IntakeOutcome.PENDING) Text(tr("discovery.feed_auto_intake_section.check_the_requested_start_or_stop_state",
        "Check the requested start or stop state in the client. This view cannot send another request."))
    if (selected.isEmpty()) {
        Text(tr("discovery.feed_auto_intake_section.no_matching_records", "No matching records."))
        return
    }
    val first = page * 10
    val end = minOf(selected.size, first + 10)
    Text(tr("discovery.feed_auto_intake_section.records_of", "Records {first}–{end} of {selectedCount}", first + 1, end, selected.size))
    for (index in first until end) {
        val record = selected[index]
        val feed = feedName(record.feedId) ?: tr("discovery.feed_auto_intake_section.removed_feed", "Removed feed")
        val client = clientName(record.profileId) ?: tr("common.client_unavailable", "Client unavailable")
        Text(tr("discovery.feed_auto_intake_section.start_requested",
            "{stateDescription} · {feed} · {client} · {hash} · {formatFormat}{started, select, yes { · Start requested} other { · " +
            "Requested stopped}}{labelled}",
            record.state.description, feed, client, record.hash, format.format(Date(record.atMillis)), record.started, when (record.labelled) {
                true -> tr("discovery.feed_auto_intake_section.label_set", " · Label set")
                false -> tr("discovery.feed_auto_intake_section.label_not_confirmed", " · Label not confirmed")
                null -> ""
            }),
            style = MaterialTheme.typography.bodySmall)
        if (ticket != null && gate.stillAllowed(ticket)) key(record) {
            val context = LocalContext.current.applicationContext
            val scope = rememberCoroutineScope()
            var stale by remember { mutableStateOf(false) }
            val clipboard = rememberInformationClipboard(record, sensitive = true) {
                !stale && !DiscoveryResults.changingEnabled.value && gate.stillAllowed(ticket) &&
                    TransferPrivacyRuntime.lifecycleRevision == foreground && TransferPrivacyPolicyStore.revision == privacy
            }
            OutlinedButton(onClick = {
                scope.launch {
                    val present = withContext(Dispatchers.IO) { (record.profileId != "local" || localVisible(context)) &&
                        record in FeedAutoIntake.Store(context).journal() }
                    if (present) clipboard.copy(record.hash) else stale = true
                }
            }, enabled = !stale, modifier = button) { Text(if (record.hash.length == 40) tr("discovery.feed_auto_intake_section.copy_v1_hash",
                "Copy v1 hash · {hash}…",
                record.hash.take(8)) else tr("discovery.feed_auto_intake_section.copy_full_torrent_identity",
                "Copy full torrent identity")) }
            if (stale) Text(tr("discovery.feed_auto_intake_section.this_record_changed_refresh_saved_records",
                "This record changed. Refresh saved records."))
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (page > 0) OutlinedButton(onClick = { if (page > 0) page-- }, modifier = place) { Text(tr("discovery.feed_auto_intake_section.previous_records",
            "Previous records")) }
        if ((page + 1) * 10 < selected.size) OutlinedButton(onClick = {
            if ((page + 1) * 10 < selected.size) page++
        }, modifier = place) { Text(tr("discovery.feed_auto_intake_section.more_records", "More records")) }
    }
}

private fun intervalLabel(hours: Int) = if (hours == 1) tr("common.every_hour", "Every hour") else tr("discovery.feed_auto_intake_section.every_hours",
    "Every {hours} hours",
    hours)

/** Asks Android for notifications only when the person turns this on here and it is not allowed yet. */
@Composable
private fun IntakeNoticeChoice(on: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    var asked by remember { mutableIntStateOf(0) }
    val available = remember(asked, on) { FeedIntakeNotice.available(context) }
    val permission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { asked++ }
    SwitchRow(tr("discovery.feed_auto_intake_section.notify_me_when_this_rule_adds_something", "Notify me when this rule adds something"), on, onChange)
    if (on && !available) {
        Text(tr("discovery.feed_auto_intake_section.android_is_blocking_notifications_from_chunks_so",
            "Android is blocking notifications from Chunks, so you would not see it."), style = MaterialTheme.typography.bodySmall)
        if (android.os.Build.VERSION.SDK_INT >= 33) TextButton(onClick = {
            permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }) { Text(tr("discovery.feed_auto_intake_section.allow_notifications", "Allow notifications")) }
    }
}

@Composable
private fun IntakeInterval(hours: Int, choose: (Int) -> Unit) {
    Text(tr("discovery.feed_auto_intake_section.minimum_time_between_feed_checks", "Minimum time between feed checks"))
    FeedAutoIntake.intervals.forEach { value ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(hours == value, role = Role.RadioButton) {
            choose(value)
        }, verticalAlignment = Alignment.CenterVertically) {
            RadioButton("FeedAutoIntakeSection.7", hours == value, onClick = null, modifier = Modifier.padding(end = 10.dp))
            Text(intervalLabel(value))
        }
    }
}

@Composable
private fun IntakeConditions(current: LocalTransferConditions, update: (LocalTransferConditions) -> Unit) {
    Text(tr("discovery.feed_auto_intake_section.require_on_this_device_before_an_automatic",
        "Require on this device before an automatic feed check and Add. Unknown conditions delay intake. These checks do not control " +
        "the remote client or pause downloads."))
    SwitchRow(tr("common.wi_fi", "Wi-Fi"), current.requireWifi) { update(current.copy(requireWifi = it)) }
    SwitchRow(tr("common.unmetered_connection", "Unmetered connection"), current.requireUnmetered) { update(current.copy(requireUnmetered = it)) }
    SwitchRow(tr("common.charging", "Charging"), current.requireCharging) { update(current.copy(requireCharging = it)) }
    for (percent in listOf(20, 50, 80)) {
        SwitchRow(tr("discovery.feed_auto_intake_section.battery_at_or_higher", "Battery at {percent}% or higher", percent), current.minimumBatteryPercent == percent) {
            update(current.copy(minimumBatteryPercent = if (it) percent else null))
        }
    }
}


@Composable
private fun IntakeDays(mask: Int, change: (Int, Boolean) -> Unit) {
    Text(tr("discovery.feed_auto_intake_section.automatic_intake_days_in_utc", "Automatic intake days in UTC"))
    for (day in java.time.DayOfWeek.values()) {
        val bit = 1 shl day.ordinal
        SwitchRow(day.name.lowercase().replaceFirstChar { it.titlecase() }, mask and bit != 0) {
            change(bit, it)
        }
    }
    Text(if (mask == 0) tr("discovery.feed_auto_intake_section.choose_at_least_one_day", "Choose at least one day.")
        else tr("discovery.feed_auto_intake_section.an_overnight_window_checks_each_utc_day",
            "An overnight window checks each UTC day separately. Select both days to allow checks across midnight."))
}

@Composable
private fun IntakeSample(feed: FeedSubscription, filter: String, local: Boolean, links: Boolean, capped: Boolean) {
    val snapshot = DiscoveryResults.states[feed.id].fromCurrentSource(feed) as? FeedRefreshState.Updated
    if (snapshot == null) {
        Text(tr("discovery.feed_auto_intake_section.refresh_this_feed_in_discovery_to_preview",
            "Refresh this feed in Discovery to preview the rule."))
        return
    }
    var sample by remember(feed, snapshot, filter, local, links) { mutableStateOf<FeedAutoIntake.Sample?>(null) }
    LaunchedEffect(feed, snapshot, filter, local, links) {
        val counts = withContext(Dispatchers.Default) {
            val worker = currentCoroutineContext()
            FeedAutoIntake.preview(feed, snapshot, filter, local, links) { worker.ensureActive() }
        }
        if (DiscoveryResults.states[feed.id].fromCurrentSource(feed) === snapshot) sample = counts
    }
    val counts = sample ?: return
    Text(tr("discovery.feed_auto_intake_section.offline_preview_partial_feed",
        "Offline preview · {getDateTimeInstanceFormat}{truncated, select, yes { · partial feed} other {}}",
        DateFormat.getDateTimeInstance().format(Date(snapshot.atMillis)), snapshot.truncated))
    Text(tr("discovery.feed_auto_intake_section.of_entries_matched_the_filter_distinct_v1",
        "{matches} of {entriesCount} entries matched the filter. Distinct v1 candidates per format · {detail} magnets · {documents} " +
        "same-site .torrent links. {detail2}Formats can overlap. Files, duplicates, client and device conditions are checked at run " +
        "time. No Adds from this preview.",
        counts.matches, snapshot.entries.size, if (capped) 0 else counts.magnets, counts.documents, (if (counts.fullMagnets > 0 && !capped) tr("discovery.feed_auto_intake_section.v2_or_hybrid_magnets_for_a_client",
            "{fullMagnets} v2 or hybrid magnets, for a client that takes them. ",
            counts.fullMagnets) else "")))
}
