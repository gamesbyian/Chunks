package io.github.gamesbyian.chunks.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import io.github.gamesbyian.chunks.RememberedRemoteProtocolProfiles
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class IntakeView(val rules: Map<String, FeedAutoIntake.Rule>, val journal: List<FeedAutoIntake.Record>, val readable: Boolean,
                         val clients: List<Pair<String, String>>, val full: Set<String>)

/** O027: the consents, per-feed rules and recent outcomes of automatic feed intake. */
@Composable
internal fun FeedAutoIntakeSection(gate: DiscoveryGate, feeds: List<FeedSubscription>, savedFilters: List<String>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var view by remember { mutableStateOf<IntakeView?>(null) }
    var notice by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(gate.settings) }
    var confirmIntake by remember { mutableStateOf(false) }
    var forgetUnconfirmed by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<FeedSubscription?>(null) }
    LaunchedEffect(refresh) {
        view = withContext(Dispatchers.IO) {
            val store = FeedAutoIntake.Store(context)
            val clients = try {
                RememberedRemoteProtocolProfiles(context).list().filter {
                    it.backend == RemoteBackendKind.QBITTORRENT || it.backend == RemoteBackendKind.TRANSMISSION ||
                        it.backend == RemoteBackendKind.DELUGE
                }.map { it.id to "${it.label} · ${it.backend.name.lowercase().replaceFirstChar(Char::uppercase)}" }
            } catch (_: Exception) { emptyList() }
            IntakeView(store.rules(), store.journal(), store.readable(), clients, store.fullHistories())
        }
        settings = gate.settings
    }
    fun save(action: suspend () -> Boolean, failure: String) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { action() }
            notice = if (ok) "" else failure
            refresh++
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Automatic intake", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text("Add new matching feed items to a saved client without opening Add. Checks run about hourly, only while " +
            "Chunks is open and that client is connected, or in background checks you allow for that client. The first check records the feed without adding anything. " +
            "Only items with one exact v1 magnet, or, where a rule allows it, an HTTPS .torrent link whose file matches the " +
            "feed's v1 hash, are added, each once.", style = MaterialTheme.typography.bodySmall)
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
                    feed.id in current.full -> "Automatic adds paused. This feed’s duplicate protection is full. Review new items manually. Clearing receipts will not free space."
                    client == null -> "Paused: its client is no longer saved."
                    rule.baseline == null -> "On · $client · " + (if (rule.start) "Start" else "Stopped") +
                        (if (rule.links) " · links" else "") + " · first check pending"
                    else -> "On · $client · " + (if (rule.start) "Start" else "Stopped") + (if (rule.links) " · links" else "")
                }, style = MaterialTheme.typography.bodySmall)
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
                IntakeReceipts(journal, feeds, current.clients) { refresh++ }
                OutlinedButton(onClick = { save({ FeedAutoIntake.Store(context).clear(includeUnconfirmed = false) }, "Could not clear records.") },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear finished records") }
                if (journal.any { it.state.open }) OutlinedButton(onClick = { forgetUnconfirmed = true },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Forget unconfirmed records…") }
            }
        }
        if (notice.isNotEmpty()) Text(notice, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (forgetUnconfirmed) AlertDialog(onDismissRequest = { forgetUnconfirmed = false },
        title = { Text("Forget unconfirmed records?") },
        text = { Text("Chunks stops checking the client for these adds. Check the client yourself: some may have been " +
            "added. The same feed items are still not sent again.") },
        confirmButton = { TextButton(onClick = {
            forgetUnconfirmed = false
            save({ FeedAutoIntake.Store(context).clear(includeUnconfirmed = true) }, "Could not clear records.")
        }) { Text("Forget") } },
        dismissButton = { TextButton(onClick = { forgetUnconfirmed = false }) { Text("Cancel") } })
    if (confirmIntake) AlertDialog(onDismissRequest = { confirmIntake = false },
        title = { Text("Allow automatic intake?") },
        text = { Text("Feeds you set up can add transfers to your clients without a review in Add. A feed or filter " +
            "can be wrong or change. Added transfers can download data and reveal your IP address to peers once started. " +
            "Chunks keeps the v1 hash of each automatic add on this device to avoid repeats.") },
        confirmButton = { TextButton(onClick = {
            confirmIntake = false
            save({ gate.setAutomaticIntake(true) }, "Could not save. Automatic intake stays off.")
        }) { Text("Allow") } },
        dismissButton = { TextButton(onClick = { confirmIntake = false }) { Text("Cancel") } })
    val feed = editing ?: return
    RuleEditor(feed, savedFilters, view?.clients.orEmpty(), view?.rules?.get(feed.id), onDismiss = { editing = null }) { rule ->
        editing = null
        save({ FeedAutoIntake.Store(context).setRule(rule, feed.id) }, "Could not save this rule. It is unchanged.")
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun RuleEditor(feed: FeedSubscription, filters: List<String>, clients: List<Pair<String, String>>,
                       existing: FeedAutoIntake.Rule?, onDismiss: () -> Unit, onSave: (FeedAutoIntake.Rule) -> Unit) {
    val usable = filters.filter { DiscoveryFilter.parse(it).let { f -> !f.isEmpty && f.invalid.isEmpty() } }
    var filter by remember(feed) { mutableStateOf(usable.firstOrNull { DiscoveryWatchPolicy.filterIdentity(it) == existing?.filter }) }
    var client by remember(feed) { mutableStateOf(clients.firstOrNull { it.first == existing?.profileId }?.first) }
    var start by remember(feed) { mutableStateOf(existing?.start ?: false) }
    var links by remember(feed) { mutableStateOf(existing?.links ?: false) }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Automatic intake from ${feed.label}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Only items matching this saved filter are added.")
                if (usable.isEmpty()) Text("Save a filter in Filters first. An empty filter is not allowed here.")
                usable.forEach { text ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(filter == text, role = Role.RadioButton) { filter = text },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(filter == text, onClick = null)
                        Text(text)
                    }
                }
                Text("Add to this saved client")
                if (clients.isEmpty()) Text("Save a Transmission, qBittorrent or Deluge connection first.")
                clients.forEach { (id, label) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(client == id, role = Role.RadioButton) { client = id },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(client == id, onClick = null)
                        Text(label)
                    }
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(start, role = Role.Checkbox) { start = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(start, onCheckedChange = null)
                    Text("Start after adding. Also needs Start automatically after auto-add.")
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(links, role = Role.Checkbox) { links = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(links, onCheckedChange = null)
                    Text("Also download .torrent links from this feed's own site, using any saved sign-in for that site. " +
                        "The file is added only if it is a v1 torrent with the hash the feed states.")
                }
                Text("The client's default folder is used. Saving starts again from the feed as it is now.")
            }
        },
        confirmButton = {
            val chosenFilter = filter
            val chosenClient = client
            TextButton(enabled = chosenFilter != null && chosenClient != null, onClick = {
                if (chosenFilter == null || chosenClient == null) return@TextButton
                onSave(FeedAutoIntake.Rule(feed.id, FeedAutoIntake.binding(feed), DiscoveryWatchPolicy.filterIdentity(chosenFilter),
                    chosenClient, start, links = links))
            }) { Text("Turn on") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun IntakeReceipts(records: List<FeedAutoIntake.Record>, feeds: List<FeedSubscription>,
                           clients: List<Pair<String, String>>, refresh: () -> Unit) {
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var openOnly by remember(records) { mutableStateOf(false) }
    var page by remember(records, openOnly) { mutableIntStateOf(0) }
    val selected = if (openOnly) records.filter { it.state.open } else records
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = refresh, modifier = button) { Text("Refresh saved records") }
    if (records.any { it.state.open }) {
        OutlinedButton(onClick = { openOnly = !openOnly }, modifier = button) {
            Text(if (openOnly) "Show all records" else "Show only unconfirmed submissions")
        }
    }
    Text("Records ${page * 10 + 1}–${minOf(selected.size, (page + 1) * 10)} of ${selected.size}")
    selected.drop(page * 10).take(10).forEach { record ->
        val feed = feeds.singleOrNull { it.id == record.feedId }?.label ?: "Removed feed"
        val client = clients.singleOrNull { it.first == record.profileId }?.second ?: "Client unavailable"
        Text("${record.state.description} · $feed · $client · ${record.hash} · " +
            format.format(Date(record.atMillis)) + if (record.started) " · Start requested" else " · Requested stopped",
            style = MaterialTheme.typography.bodySmall)
    }
    if (page > 0) OutlinedButton(onClick = { if (page > 0) page-- }, modifier = button) { Text("Previous records") }
    if ((page + 1) * 10 < selected.size) OutlinedButton(onClick = {
        if ((page + 1) * 10 < selected.size) page++
    }, modifier = button) { Text("More records") }
}
