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
                listOf("local" to "This device · Downloads/Chunks Downloads") + clients.filterNot { it.first == "local" },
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
        Text("Automatic intake", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text("Add new matching feed items to a saved client without opening Add. Checks run at the chosen interval or later, only while " +
            "Chunks is open and that client is connected, or in background checks you allow for that client. The first check records the feed without adding anything. " +
            "Only items with one exact v1 magnet, or, where a rule allows it, an HTTPS .torrent link whose file matches the " +
            "feed's v1 hash, are added, each once. qBittorrent ${io.github.gamesbyian.chunks.rpc.QBittorrentClient.FULL_IDENTITY_VERSIONS_TEXT} also takes v2 and hybrid items. " +
            "During later checks Chunks can read up to three pending states per client for 24 hours. It never resends the request.", style = MaterialTheme.typography.bodySmall)
        SwitchRow("Allow automatic intake", settings.automaticIntake) { on ->
            if (on) confirmIntake = true
            else save({ gate.setAutomaticIntake(false) }, "Could not save. Automatic intake is off for now.")
        }
        if (settings.automaticIntake) SwitchRow("Start automatically after auto-add", settings.autoStartAfterIntake) { on ->
            save({ gate.setAutoStart(on) }, "Could not save the Start choice.")
        }
        val current = view
        if (current == null) Text("Loading…")
        else {
            feeds.forEach { feed ->
                val rule = current.rules[feed.id]?.takeIf { it.feedBinding == FeedAutoIntake.binding(feed) }
                val client = rule?.let { r -> current.clients.firstOrNull { it.first == r.profileId }?.second }
                Text(feed.label, style = MaterialTheme.typography.titleSmall)
                Text(when {
                    current.rules[feed.id] != null && rule == null -> "Paused: this feed changed. Set it up again."
                    rule == null -> "Off"
                    rule.localDownloads && !current.showLocal -> "Paused while Local privacy lock is enabled."
                    feed.id in current.full -> "Automatic adds paused. This feed’s duplicate protection is full. Review new items manually. Clearing receipts will not free space."
                    client == null -> "Paused: its client is no longer saved."
                    rule.paused -> "Paused · $client · " + if (rule.start) "Start requested" else "Stopped"
                    rule.baseline == null -> "On · $client · " + (if (rule.start) "Start" else "Stopped") +
                        (if (rule.links || rule.localFiles) " · links" else "") + " · first check pending"
                    else -> "On · $client · " + (if (rule.start) "Start" else "Stopped") + (if (rule.links || rule.localFiles) " · links" else "")
                }, style = MaterialTheme.typography.bodySmall)
                if (rule != null && (!rule.localDownloads || current.showLocal)) {
                    val due = if (rule.nextDueMillis > 0) DateFormat.getDateTimeInstance().format(Date(rule.nextDueMillis)) else null
                    if (rule.conditions.enabled) Text("Requires on this device · " +
                        rule.conditions.unmet(DeviceTransferConditions(null, null, null, null)).joinToString())
                    if (rule.utcDays != 127) Text("UTC days · " + java.time.DayOfWeek.values()
                        .filter(rule::includes).joinToString { it.name.take(3) })
                    rule.window?.let { Text("Intake window · $it UTC") }
                    rule.maxPayloadMiB?.let { Text("Only .torrent links · verified size up to $it MiB each") }
                    if (rule.notify) Text("Notifies you when it adds something")
                    rule.folder?.let { Text("Saves to $it on the client") }
                    rule.label?.let { Text("Sets the label “$it” on the client") }
                    Text("Up to ${rule.perCheck} Add attempts per check")
                    Text(intervalLabel(rule.intervalHours) + (due?.let { " · Next check no earlier than $it" } ?: ""))
                }
                if (rule?.localDownloads == true && current.showLocal && rule.localFiles)
                    Text(if (rule.start && rule.localFileStart) "Local single-file .torrent Start requested" else "Local .torrent files stay stopped")
                if (rule?.localDownloads == true && current.showLocal && rule.localFolders) Text("Flat folders allowed · always stopped")
                if (rule?.localDownloads == true && current.showLocal && rule.localBackground) Text(if (rule.localClosed) "Also when minimized or closed during Local transfers" else "Also while minimized during Local transfers")
                if (rule != null && (!rule.localDownloads || current.showLocal)) {
                    val filter = savedFilters.firstOrNull { DiscoveryWatchPolicy.filterIdentity(it) == rule.filter }
                    io.github.gamesbyian.chunks.retryLine(rule.failures, rule.issue, rule.nextDueMillis.takeUnless { rule.paused })?.let {
                        Text(it, color = MaterialTheme.colorScheme.error)
                    }
                    val resume = rule.paused
                    var skipListed by remember(rule) { mutableStateOf(false) }
                    if (resume && rule.baseline != null) {
                        SwitchRow("Skip items listed at the next successful check", skipListed) { skipListed = it }
                    }
                    val reviewedSkip = skipListed
                    if (resume) Text((if (reviewedSkip || rule.baseline == null)
                        "The first successful check records all listed items without adding them. Later arrivals may qualify. "
                        else "Matching entries published while paused may be added automatically. ") +
                        "Filter · ${filter ?: "Unavailable"}" + if (rule.links) " · Includes .torrent links" else "")
                    else Text("Pausing stops new checks. Requests already sent can still complete.")
                    OutlinedButton(onClick = {
                        save({
                            (!resume || !rule.localDownloads || localVisible(context)) &&
                                FeedAutoIntake.Store(context).togglePause(rule, reviewedSkip)
                        }, "Could not confirm this change. Check the current rule.")
                    }, enabled = !resume || (settings.automaticIntake && client != null && filter != null),
                        modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (reviewedSkip) "Resume and skip listed items" else if (resume) "Resume automatic intake" else "Pause automatic intake")
                    }
                    if (!resume && rule.nextDueMillis < System.currentTimeMillis() + 24 * FeedAutoIntake.INTERVAL_MS) {
                        Text("Postponing keeps the last check. Items still listed later can qualify.")
                        OutlinedButton({
                            val now = System.currentTimeMillis()
                            save({ FeedAutoIntake.Store(context).postponeDay(rule, now) },
                                "Could not postpone this check. Review the current schedule.")
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Postpone checks for 24 hours") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { editing = feed }, enabled = settings.automaticIntake,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(if (rule == null) "Set up…" else "Change…") }
                    if (current.rules[feed.id] != null) OutlinedButton(onClick = {
                        save({ FeedAutoIntake.Store(context).setRule(null, feed.id) }, "Could not turn off this rule.")
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Turn off") }
                }
            }
            val journal = current.journal
            if (!current.readable) {
                Text("Chunks cannot read its automatic intake records, so nothing is added automatically. " +
                    "Resetting keeps readable rules, which start again from each feed as it is.",
                    color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { save({ FeedAutoIntake.Store(context).reset() }, "Could not reset.") },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Reset automatic intake") }
            } else if (journal.isNotEmpty()) {
                Text("Recent automatic adds", style = MaterialTheme.typography.titleSmall)
                IntakeReceipts(journal, feeds, current.clients, gate) { refresh++ }
                OutlinedButton(onClick = { save({ FeedAutoIntake.Store(context).clear(includeUnconfirmed = false, includeLocal = localVisible(context)) }, "Could not clear records.") },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear finished records") }
                if (journal.any { it.state.open }) OutlinedButton(onClick = { forgetUnconfirmed = true },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Forget unconfirmed records…") }
            }
        }
        if (notice.isNotEmpty()) Text(notice, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (forgetUnconfirmed) ReviewableAlertDialog(onDismissRequest = { forgetUnconfirmed = false },
        title = { Text("Forget unconfirmed records?") },
        text = { Text("Chunks stops checking the client for these adds. Check the client yourself: some may have been " +
            "added. The same feed items are still not sent again.") },
        confirmButton = { TextButton(onClick = {
            forgetUnconfirmed = false
            save({ FeedAutoIntake.Store(context).clear(includeUnconfirmed = true, includeLocal = localVisible(context)) }, "Could not clear records.")
        }) { Text("Forget") } },
        dismissButton = { TextButton(onClick = { forgetUnconfirmed = false }) { Text("Cancel") } })
    if (confirmIntake) ReviewableAlertDialog(onDismissRequest = { confirmIntake = false },
        title = { Text("Allow automatic intake?") },
        text = { Text("Feeds you set up can add transfers to your clients without a review in Add. A feed or filter " +
            "can be wrong or change. Added transfers can download data and reveal your IP address to peers once started. " +
            "Chunks keeps the torrent hash of each automatic add on this device to avoid repeats.") },
        confirmButton = { TextButton(onClick = {
            confirmIntake = false
            save({ gate.setAutomaticIntake(true) }, "Could not save. Automatic intake stays off.")
        }) { Text("Allow") } },
        dismissButton = { TextButton(onClick = { confirmIntake = false }) { Text("Cancel") } })
    val feed = editing ?: return
    RuleEditor(feed, savedFilters, view?.clients.orEmpty(), view?.limits.orEmpty(), view?.rules?.get(feed.id)?.takeIf {
        it.feedBinding == FeedAutoIntake.binding(feed)
    }, onDismiss = { editing = null }) { rule ->
        editing = null
        save({ FeedAutoIntake.Store(context).setRule(rule, feed.id) }, "Could not confirm this rule. Check saved rules before trying again.")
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
        title = { Text("Automatic intake from ${feed.label}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Only items matching this saved filter are added.")
                if (usable.isEmpty()) Text("Save a filter in Filters first. An empty filter is not allowed here.")
                usable.forEach { text ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(filter == text, role = Role.RadioButton) { if (filter != text) { closed = false; folders = false; fileStart = false }; filter = text },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("FeedAutoIntakeSection.1", filter == text, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(text)
                    }
                }
                Text("Add to this saved client")

                clients.forEach { (id, name) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(client == id, role = Role.RadioButton) { if (client != id) { client = id; folder = ""; start = false; links = limitsOf(id).documentsOnly; label = ""; background = false; closed = false; folders = false; fileStart = false } },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("FeedAutoIntakeSection.2", client == id, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(name)
                    }
                }
                if (limitsOf(client).documentsOnly) Text("Only .torrent links are added here, not magnets.")
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(start, role = Role.Checkbox) { closed = false; start = it; if (!it) fileStart = false },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("FeedAutoIntakeSection.3", start, onCheckedChange = null)
                    Text("Start after adding. Also needs Start automatically after auto-add.")
                }
                if (client == "local") {
                    SwitchRow("Also check when Chunks is minimized while a Local transfer is running", background) { closed = false; background = it }
                    if (background) {
                        SwitchRow("Continue even after closing Chunks during the same Local transfer session", closed) { closed = it }
                        Text("Scheduled checks can use mobile data and saved sign-ins while the screen is off. " +
                            "Closing Chunks ends checks unless you allow continuation. Stopping all Local transfers or ending the process ends continuation. Checks never start a background service.")
                    }
                    Text("With Local privacy lock off, add v1 magnets containing a hash and optional name to Downloads/Chunks Downloads. Use only trusted public feeds. Fetching metadata can reveal your IP even with Start off. Trackerless magnets need peer discovery such as DHT. Downloads can check and replace matching files in this folder. No artwork lookup. Local .torrent links register stopped first and by default require a single public file up to 64 MiB, with only an info dictionary and no trackers or web seeds.")
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(links, role = Role.Checkbox) { closed = false; folders = false; links = it; if (!it) fileStart = false },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("FeedAutoIntakeSection.4", links, onCheckedChange = null)
                    Text("Also download .torrent links from this feed's own site, using any saved sign-in for that site. " +
                        "The file is added only if it has the v1 hash the feed states. A hybrid file needs a client that takes v2 torrents.")
                }
                if (!links && limitsOf(client).documentsOnly) Text("Allow .torrent links to use this client.")
                if (client == "local" && links) {
                    SwitchRow("Also add new flat folders, always stopped", folders) { closed = false; folders = it }
                    if (folders) Text("Only public v1 folders with 2–32 files, no subfolders, no trackers or web seeds, and up to 64 MiB total. Existing folders are skipped.")
                    if (start) SwitchRow("Also start newly added single-file torrents after checking queue capacity", fileStart) { closed = false; fileStart = it }
                    Text(if (start && fileStart) "Each eligible file can download immediately and use mobile data. A refused Start is never retried."
                        else "Local .torrent files stay stopped.")
                }
                if (links || maximum.isNotEmpty()) {
                    OutlinedTextField(maximum, { value ->
                        if (value.length <= 7 && value.all { it in '0'..'9' }) {
                            maximum = value
                            closed = false
                            fileStart = false
                        }
                    }, singleLine = true, isError = !validCap, label = { Text("Maximum payload per torrent in MiB (optional)") })
                    Text("Enter 1–$upper to accept only same-site .torrent links without magnets. " +
                        "Chunks checks the size in the hash-matched definition before Add. Reading that file still uses data. " +
                        "Clear the limit to allow magnets again.")
                    if (!links) Text("Allow same-site links or clear the limit before saving.")
                }
                if (client != null && client != "local") {
                    OutlinedTextField(folder, { folder = it }, singleLine = true, isError = folderProblem != null,
                        label = { Text("Folder on the client (optional)") })
                    Text(folderProblem ?: "Leave blank for the client's own folder. The client must be allowed to write there, and an Add " +
                        "that it puts elsewhere stays unconfirmed.", style = MaterialTheme.typography.bodySmall)
                    if (!limitsOf(client).noLabel) OutlinedTextField(label, { label = it }, singleLine = true, isError = labelProblem != null,
                        label = { Text("Label on the client (optional)") })
                    if (!limitsOf(client).noLabel) Text(labelProblem ?: "Set once each new transfer is confirmed. On qBittorrent this is its category. " +
                        "Deluge needs its Label plugin.", style = MaterialTheme.typography.bodySmall)
                }
                IntakeNoticeChoice(notify) { notify = it }
                IntakeConditions(conditions) { conditions = it }
                Text("Maximum new Add attempts from this feed per check")
                for (count in 1..FeedAutoIntake.MAX_PER_CHECK) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(limit == count, role = Role.RadioButton) {
                        limit = count
                    }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("FeedAutoIntakeSection.5", limit == count, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(if (count == 1) "1 attempt" else "$count attempts")
                    }
                }
                Text("Other matches wait for a later check if still listed. All feeds share a limit of three Add attempts per client. " +
                    "This feed’s .torrent downloads have the same separate limit as its Add attempts.")
                IntakeInterval(hours) { hours = it }
                IntakeDays(days) { bit, on -> days = if (on) days or bit else days and bit.inv() }
                OutlinedTextField(window, { window = it.take(12) }, singleLine = true, isError = !validHours,
                    label = { Text("Daily intake hours in UTC (optional)") })
                Text("For example, 22:30-06:00 includes the start and excludes the end. Leave blank for any time. " +
                    "This limits automatic feed reads and new Add requests. Checks may miss short windows. " +
                    "Already submitted work, active downloads and separate subscription alerts can continue.")
                val previewFilter = filter
                if (previewFilter != null && previewFilter in usable && clients.any { it.first == client })
                    IntakeSample(feed, previewFilter, client == "local", links, maximum.isNotEmpty())
                Text("Saving starts again from the feed as it is now. The first check records existing items. Later checks may be delayed by connection, permission or retry limits.")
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
            }) { Text("Turn on") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

internal enum class IntakeOutcome(val label: String) {
    ALL("All records"),
    OPEN("Unconfirmed submissions"),
    OBSERVED("Requested state seen later"),
    PENDING("Requested state not confirmed"),
    REFUSED("Refused before sending");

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
    OutlinedButton(onClick = refresh, modifier = button) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh saved records") }
    OutlinedTextField(query, { query = it.take(120) }, label = { Text("Find a feed, client or torrent hash") }, singleLine = true)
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
    if (outcome == IntakeOutcome.PENDING) Text("Check the requested start or stop state in the client. This view cannot send another request.")
    if (selected.isEmpty()) {
        Text("No matching records.")
        return
    }
    val first = page * 10
    val end = minOf(selected.size, first + 10)
    Text("Records ${first + 1}–$end of ${selected.size}")
    for (index in first until end) {
        val record = selected[index]
        val feed = feedName(record.feedId) ?: "Removed feed"
        val client = clientName(record.profileId) ?: "Client unavailable"
        Text("${record.state.description} · $feed · $client · ${record.hash} · " +
            format.format(Date(record.atMillis)) + (if (record.started) " · Start requested" else " · Requested stopped") + when (record.labelled) {
                true -> " · Label set"
                false -> " · Label not confirmed"
                null -> ""
            },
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
            }, enabled = !stale, modifier = button) { Text(if (record.hash.length == 40) "Copy v1 hash · ${record.hash.take(8)}…" else "Copy full torrent identity") }
            if (stale) Text("This record changed. Refresh saved records.")
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (page > 0) OutlinedButton(onClick = { if (page > 0) page-- }, modifier = place) { Text("Previous records") }
        if ((page + 1) * 10 < selected.size) OutlinedButton(onClick = {
            if ((page + 1) * 10 < selected.size) page++
        }, modifier = place) { Text("More records") }
    }
}

private fun intervalLabel(hours: Int) = if (hours == 1) "Every hour" else "Every $hours hours"

/** Asks Android for notifications only when the person turns this on here and it is not allowed yet. */
@Composable
private fun IntakeNoticeChoice(on: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    var asked by remember { mutableIntStateOf(0) }
    val available = remember(asked, on) { FeedIntakeNotice.available(context) }
    val permission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { asked++ }
    SwitchRow("Notify me when this rule adds something", on, onChange)
    if (on && !available) {
        Text("Android is blocking notifications from Chunks, so you would not see it.", style = MaterialTheme.typography.bodySmall)
        if (android.os.Build.VERSION.SDK_INT >= 33) TextButton(onClick = {
            permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }) { Text("Allow notifications") }
    }
}

@Composable
private fun IntakeInterval(hours: Int, choose: (Int) -> Unit) {
    Text("Minimum time between feed checks")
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
    Text("Require on this device before an automatic feed check and Add. Unknown conditions delay intake. These checks do not control the remote client or pause downloads.")
    SwitchRow("Wi-Fi", current.requireWifi) { update(current.copy(requireWifi = it)) }
    SwitchRow("Unmetered connection", current.requireUnmetered) { update(current.copy(requireUnmetered = it)) }
    SwitchRow("Charging", current.requireCharging) { update(current.copy(requireCharging = it)) }
    for (percent in listOf(20, 50, 80)) {
        SwitchRow("Battery at $percent% or higher", current.minimumBatteryPercent == percent) {
            update(current.copy(minimumBatteryPercent = if (it) percent else null))
        }
    }
}


@Composable
private fun IntakeDays(mask: Int, change: (Int, Boolean) -> Unit) {
    Text("Automatic intake days in UTC")
    for (day in java.time.DayOfWeek.values()) {
        val bit = 1 shl day.ordinal
        SwitchRow(day.name.lowercase().replaceFirstChar { it.titlecase() }, mask and bit != 0) {
            change(bit, it)
        }
    }
    Text(if (mask == 0) "Choose at least one day."
        else "An overnight window checks each UTC day separately. Select both days to allow checks across midnight.")
}

@Composable
private fun IntakeSample(feed: FeedSubscription, filter: String, local: Boolean, links: Boolean, capped: Boolean) {
    val snapshot = DiscoveryResults.states[feed.id].fromCurrentSource(feed) as? FeedRefreshState.Updated
    if (snapshot == null) {
        Text("Refresh this feed in Discovery to preview the rule.")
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
    Text("Offline preview · " + DateFormat.getDateTimeInstance().format(Date(snapshot.atMillis)) +
        if (snapshot.truncated) " · partial feed" else "")
    Text("${counts.matches} of ${snapshot.entries.size} entries matched the filter. " +
        "Distinct v1 candidates per format · ${if (capped) 0 else counts.magnets} magnets · ${counts.documents} same-site .torrent links. " +
        (if (counts.fullMagnets > 0 && !capped) "${counts.fullMagnets} v2 or hybrid magnets, for a client that takes them. " else "") +
        "Formats can overlap. Files, duplicates, client and device conditions are checked at run time. No Adds from this preview.")
}
