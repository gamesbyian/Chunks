package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.discovery.ProwlarrClient
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.media.MediaManagerCheckResult
import io.github.gamesbyian.chunks.media.MediaManagerConnectionCheck
import io.github.gamesbyian.chunks.media.MediaManagerImport
import io.github.gamesbyian.chunks.media.MediaManagerKind
import io.github.gamesbyian.chunks.media.PlexLibraryScan
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class HandoffView(val rules: List<CompletionHandoff.Rule>, val journal: List<CompletionHandoff.Record>,
                          val readable: Boolean, val clients: List<HandoffClient>, val full: Set<String>)

private class HandoffClient(val id: String, val label: String, val binding: String, val onlyFailedChecks: Boolean = false)

/**
 * O093: automatic copy-only handoff of completed transfers on one saved client to Sonarr or Radarr. With [deviceOnly]
 * it shows only the webhooks for this device's own downloads (O113), which the other view leaves out.
 */
@Composable
internal fun MediaCompletionHandoffSection(deviceOnly: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var view by remember { mutableStateOf<HandoffView?>(null) }
    var notice by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var changing by remember { mutableStateOf<CompletionHandoff.Rule?>(null) }
    LaunchedEffect(refresh) {
        view = withContext(Dispatchers.IO) {
            val store = CompletionHandoff.Store(context)
            val clients = if (deviceOnly) listOf(HandoffClient(CompletionHandoff.DEVICE, "This device", CompletionHandoff.DEVICE)) else try {
                RemoteBackgroundMonitor.savedClients(context).map {
                    HandoffClient(it.id, "${it.label} · ${RemoteProtocolLabels.kind(it.backend)}", CompletionHandoff.clientBinding(it),
                        onlyFailedChecks = it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.RTORRENT)
                }
            } catch (_: Exception) { emptyList() }
            HandoffView(store.rules().filter { it.device == deviceOnly }, store.journal().filter { it.device == deviceOnly }, store.readable(), clients, store.fullHistories())
        }
    }
    fun save(action: () -> Boolean, failure: String) {
        scope.launch {
            notice = if (withContext(Dispatchers.IO) { action() }) "" else failure
            refresh++
        }
    }
    val current = view ?: return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (deviceOnly) "Webhook for every download or error" else "Automatic handoff on completion", style = MaterialTheme.typography.titleSmall)
        Text(if (deviceOnly) "While Chunks is downloading or seeding, each newly finished and verified download on this device " +
            "can be announced once to a webhook, also after a restart. A second webhook can announce transfers that stop with an error. No name, file or address of a download is sent."
            else "While Chunks is open, a saved client's newly completed transfers inside a folder you choose are sent to " +
            "Sonarr or Radarr for one copy-only scan, to Plex for one library scan of that folder, or announced to a webhook. " +
            "The seeding files are never moved or deleted.",
            style = MaterialTheme.typography.bodySmall)
        if (!current.readable) {
            Text("Chunks cannot read its handoff records, so nothing is sent. Resetting keeps readable rules, which " +
                "start again from each client as it is.", color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { save({ CompletionHandoff.Store(context).reset() }, "Could not reset.") },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Reset automatic handoff") }
        }
        current.rules.forEach { rule ->
            val client = current.clients.firstOrNull { it.id == rule.profileId }?.label ?: "Removed client"
            Text(rule.kind?.let { "${it.title} · $client · ${rule.clientRoot} → ${rule.managerRoot}" }
                ?: if (rule.plexSection != null) "Plex scan · $client · ${rule.clientRoot} → ${rule.managerRoot}"
                else "Webhook ${rule.label} · $client" + (if (rule.device) "" else " · ${rule.clientRoot}") + (if (rule.onError) " · Errors only" else "") +
                    if (rule.omitTime) " · Time omitted" else " · Includes UTC time")
            rule.conditions?.let { Text("Only when: ${it.conditionText()}", style = MaterialTheme.typography.bodySmall) }
            if (rule.id in current.full) Text("Handoff paused. This rule’s duplicate protection is full. Clearing receipts will not free space.",
                color = MaterialTheme.colorScheme.error)
            else rule.lastIssue?.let { Text(retryLine(rule.failures.coerceAtLeast(1), it, rule.nextDueMillis).orEmpty(), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall) }
            if (current.readable && current.clients.any { it.id == rule.profileId }) OutlinedButton(onClick = { changing = rule },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Change this handoff…") }
            OutlinedButton(onClick = { save({ CompletionHandoff.Store(context).remove(rule.id) }, "Could not remove.") },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove this handoff") }
        }
        if (current.readable && current.clients.isNotEmpty()) OutlinedButton(onClick = { adding = true },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (deviceOnly) "Set up a webhook…" else "Set up automatic handoff…") }
        if (current.journal.isNotEmpty()) {
            Text("Recent handoffs", style = MaterialTheme.typography.titleSmall)
            HandoffReceipts(current, { view === current }, { view = null; refresh++ })
            OutlinedButton(onClick = { save({ CompletionHandoff.Store(context).clear(includeUnconfirmed = true, device = deviceOnly) },
                "Could not clear records.") }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear handoff records") }
        }
        if (notice.isNotEmpty()) Text(notice, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (adding) HandoffEditor(current.clients, null, close = { adding = false; refresh++ })
    changing?.let { rule ->
        HandoffEditor(current.clients.filter { it.id == rule.profileId }, rule, close = { changing = null; refresh++ })
    }
}

/** One destination choice: a media manager, Plex, or a webhook receiver when [kind] is null and not [plex]. */
private class HandoffAction(val kind: MediaManagerKind?, val plex: Boolean = false) {
    val title get() = kind?.title ?: if (plex) "Plex" else "Webhook"
}

private val HANDOFF_ACTIONS = MediaManagerKind.entries.map { HandoffAction(it) } + HandoffAction(null, plex = true) + HandoffAction(null)

@Composable
private fun HandoffEditor(clients: List<HandoffClient>, editing: CompletionHandoff.Rule?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val device = clients.all { it.id == CompletionHandoff.DEVICE }
    val actions = if (device) HANDOFF_ACTIONS.filter { it.kind == null && !it.plex } else HANDOFF_ACTIONS
    var action by remember { mutableStateOf(actions.firstOrNull { editing != null && it.kind == editing.kind && it.plex == (editing.plexSection != null) } ?: actions.first()) }
    var label by remember { mutableStateOf(editing?.label.orEmpty()) }
    var address by remember { mutableStateOf(editing?.address.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var profile by remember { mutableStateOf(clients.first()) }
    var clientRoot by remember { mutableStateOf(editing?.clientRoot.orEmpty()) }
    var managerRoot by remember { mutableStateOf(editing?.managerRoot.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var conditions by remember { mutableStateOf(editing?.conditions) }
    var omitTime by remember(action) { mutableStateOf(editing?.omitTime == true) }
    var errors by remember(action, profile) { mutableStateOf(editing?.onError == true) }
    var unsigned by remember(action, address, profile, key, clientRoot, label) { mutableStateOf(false) }
    val webhook = action.kind == null && !action.plex
    val keeps = editing != null && address.trim() == editing.address && key.isBlank() && !unsigned
    val ready = !busy && address.isNotBlank() && (!webhook || label.isNotBlank()) && (key.isNotBlank() || webhook && unsigned || keeps) &&
        (device || clientRoot.trim().startsWith("/") && MediaManagerImport.normalPath(clientRoot) != null) &&
        (webhook || MediaManagerImport.normalPath(managerRoot) != null)

    fun submit() {
        if (busy || !ready) return
        val chosen = action
        val secret = key.trim()
        val receiver = chosen.kind == null && !chosen.plex
        val keep = keeps
        if (secret.isEmpty() && !keep && (!receiver || !unsigned)) return
        val client = profile
        val endpoint = address
        val sourceFolder = clientRoot
        val targetFolder = managerRoot
        val name = label
        val omit = omitTime
        val onError = errors
        val only = conditions
        key = ""
        busy = true
        message = ""
        scope.launch {
            val saving = HandoffSaving(context, editing, keep)
            val used = if (keep) saving.savedKey() else secret
            message = (when {
                editing != null && keep && saving.sameTarget(client, name, sourceFolder, targetFolder) ->
                    saving.save(editing.copy(omitTime = omit, conditions = only), "", "The change could not be saved.")
                used == null -> "The saved key cannot be opened. Enter it again."
                chosen.kind != null -> saveManager(saving, chosen.kind, client, endpoint, used, sourceFolder, targetFolder, only)
                chosen.plex -> savePlex(saving, client, endpoint, used, sourceFolder, targetFolder, only)
                else -> saveWebhook(saving, client, name, endpoint, used, sourceFolder, omit, only, onError)
            }) ?: run {
                busy = false
                close()
                return@launch
            }
            busy = false
        }
    }

    ReviewableAlertDialog(onDismissRequest = { if (!busy) { key = ""; close() } },
        title = { Text(if (editing != null) "Change this handoff" else if (device) "Set up a webhook" else "Set up automatic handoff") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (webhook && editing == null) HandoffEvent(errors, profile.onlyFailedChecks, !busy) { errors = it }
                Text(if (webhook) "Each ${if (errors) "" else "newly completed "}${if (device) (if (errors) "transfer" else "download") + " on this device" else "transfer in the client folder"}" +
                    "${if (errors) " that stops with an error" else ""} sends one POST with only an event " +
                    "name, optional time and ID. Transfer details stay on this device. It is never resent. The address is checked now and " +
                    "must keep resolving to the same public addresses. An optional signing secret is stored encrypted."
                    else if (action.plex) "Each newly completed transfer in the client folder asks Plex to scan only that " +
                    "transfer's folder, once. The Plex library is the one whose folders contain the folder you give. Plex " +
                    "reports no scan result. The token is stored encrypted on this device. Plex must be reachable at a " +
                    "public HTTPS address, such as its plex.direct address with remote access."
                    else "Newly completed transfers in the client folder are sent to the manager for one copy-only scan, " +
                    "once each. The API key is stored encrypted on this device. Check both folders name the same place.")
                Text(if (webhook && errors) "Transfers already failing when you save are not sent. One that keeps failing is sent " +
                    "again only after it has worked, and at most once an hour."
                    else "Transfers already complete when you save are not sent.")
                if (editing != null) Text("Only ${profile.label}. What was already sent or skipped is not sent again.")
                if (!device && editing == null) actions.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(action === option, enabled = !busy, role = Role.RadioButton) { if (action !== option) { key = ""; address = ""; action = option } },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(action === option, onClick = null)
                        Text(option.title)
                    }
                }
                if (webhook) Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(omitTime, { omitTime = it }, enabled = !busy)
                    Text("Omit UTC time from the webhook body")
                }
                if (webhook) OutlinedTextField(label, { if (it.length <= 64) label = it }, label = { Text("Receiver name") },
                    singleLine = true, enabled = !busy)
                OutlinedTextField(address, { if (it.length <= 2048 && it != address) { key = ""; address = it } }, label = { Text("${action.title} HTTPS address") },
                    singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                SecurePasswordInput(key, { if (it.length <= 128) key = it },
                    label = if (webhook) "Signing secret (optional)" else if (action.plex) "Plex token" else "${action.title} API key", enabled = !busy)
                if (keeps) Text("Leave this empty to keep the saved one.", style = MaterialTheme.typography.bodySmall)
                if (webhook && key.isBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(unsigned, { unsigned = it }, enabled = !busy)
                    Text("Allow unsigned events for this receiver")
                }
                if (!device && editing == null) Text("Client", style = MaterialTheme.typography.titleSmall)
                if (!device && editing == null) clients.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(profile === option, enabled = !busy, role = Role.RadioButton) { profile = option },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(profile === option, onClick = null)
                        Text(option.label)
                    }
                }
                if (!device) OutlinedTextField(clientRoot, { if (it.length <= 4096) clientRoot = it },
                    label = { Text("Folder as the client reports it (starts with /)") }, singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                if (!webhook) OutlinedTextField(managerRoot, { if (it.length <= 4096) managerRoot = it },
                    label = { Text("Same folder as ${action.title} sees it") }, singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                HandoffConditions(conditions, !busy) { conditions = it }
                if (busy) Text("Checking ${action.title}…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        },
        confirmButton = { TextButton(onClick = ::submit, enabled = ready) { Text("Check and save") } },
        dismissButton = { TextButton(onClick = { key = ""; close() }, enabled = !busy) { Text("Cancel") } })
}

/** What a webhook announces. */
@Composable
private fun HandoffEvent(errors: Boolean, onlyFailedChecks: Boolean, enabled: Boolean, choose: (Boolean) -> Unit) {
    Text("Send when", style = MaterialTheme.typography.titleSmall)
    for (option in listOf(false, true)) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(errors == option, enabled = enabled, role = Role.RadioButton) { choose(option) },
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(errors == option, onClick = null, enabled = enabled)
        Text(if (!option) "A transfer completes" else if (!onlyFailedChecks) "A transfer stops with an error"
            else "A file check fails (the only error rTorrent lists)")
    }
}

private fun LocalCompletionWatches.Rule.conditionText() =
    match.label + " · " + checks(DeviceTransferConditions(null, null, null, null)).joinToString(", ") { it.label }

/** The conditions of a saved download template, or none. */
@Composable
private fun HandoffConditions(chosen: LocalCompletionWatches.Rule?, enabled: Boolean, choose: (LocalCompletionWatches.Rule?) -> Unit) {
    val context = LocalContext.current
    val first = remember { chosen }
    val templates by produceState(emptyList<LocalCompletionWatches.Rule>()) {
        value = withContext(Dispatchers.IO) { LocalCompletionTemplates.read(context).orEmpty().map { it.rule.copy(offerHandoff = false) }
            .filter(CompletionHandoff::supported).distinct() }
    }
    val saved = (listOfNotNull(first) + templates).distinct()
    Text("Only when", style = MaterialTheme.typography.titleSmall)
    if (saved.isEmpty()) {
        Text("Always. To limit this by size, time, charging, battery or network, first save a download template in Automation.",
            style = MaterialTheme.typography.bodySmall)
        return
    }
    (listOf<LocalCompletionWatches.Rule?>(null) + saved).forEach { option ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(chosen == option, enabled = enabled, role = Role.RadioButton) { choose(option) },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton(chosen == option, onClick = null)
            Text(option?.conditionText() ?: "Always")
        }
    }
    if (chosen != null) Text("The conditions are checked on this device when Chunks sees the event. If they are not met or not " +
        "known then, that transfer is recorded and never sent.", style = MaterialTheme.typography.bodySmall)
}

/** Saves a checked handoff as a new one, or as a change of [editing]. [keep] leaves the sealed key as it is. */
private class HandoffSaving(private val context: android.content.Context, private val editing: CompletionHandoff.Rule?, private val keep: Boolean) {
    val id = editing?.id ?: CompletionHandoff.newId()

    suspend fun savedKey(): String? = withContext(Dispatchers.IO) { editing?.let { CompletionHandoff.Store(context).apiKey(it.id) } }

    /** Whether only the conditions or the event's time change, which needs no new check of the receiver. */
    fun sameTarget(client: HandoffClient, label: String, clientRoot: String, managerRoot: String) = editing != null &&
        client.binding == editing.clientBinding && label == editing.label && clientRoot == editing.clientRoot && managerRoot == editing.managerRoot

    /** Returns [failure], or null when saved. */
    suspend fun save(rule: CompletionHandoff.Rule, key: String, failure: String): String? = withContext(Dispatchers.IO) {
        val store = CompletionHandoff.Store(context)
        if (editing == null) failure.takeIf { !store.add(rule, key) }
        else "This handoff could not be changed. It may have changed meanwhile. The saved one still applies."
            .takeIf { !store.change(editing, rule, key.takeIf { !keep }) }
    }
}

/** Checks the key against the manager, then seals and saves the rule. Returns a problem, or null when saved. */
private suspend fun saveManager(saving: HandoffSaving, kind: MediaManagerKind, profile: HandoffClient,
                                address: String, apiKey: String, clientRoot: String, managerRoot: String,
                                conditions: LocalCompletionWatches.Rule?): String? {
    val base = ProwlarrClient.normalBase(address) ?: return "Enter the manager's HTTPS address."
    val checked = try { MediaManagerConnectionCheck(kind).read(base, apiKey) } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) { null }
    return when (checked) {
        is MediaManagerCheckResult.Checked -> {
            val rule = CompletionHandoff.Rule(saving.id, profile.id, profile.binding, kind, base,
                MediaManagerImport.normalPath(clientRoot)!!, MediaManagerImport.normalPath(managerRoot)!!, conditions = conditions)
            saving.save(rule, apiKey, "The key could not be stored securely on this device, so nothing was saved.")
        }
        is MediaManagerCheckResult.Refused -> checked.message(kind) + " Nothing was saved."
        else -> "${kind.title} did not confirm this key. Nothing was saved."
    }
}

/** Reviews the receiver address (public HTTPS, no query) and pins it, then saves. Returns a problem, or null. */
private suspend fun saveWebhook(saving: HandoffSaving, profile: HandoffClient, label: String, address: String,
                                secret: String, clientRoot: String, omitTime: Boolean, conditions: LocalCompletionWatches.Rule?,
                                onError: Boolean): String? {
    if (secret.length > 128 || secret.any { it.code !in 33..126 }) return "The signing secret must be printable ASCII without spaces."
    val review = withContext(Dispatchers.IO) { CompletionWebhook().review(label, address.trim()) }
        ?: return "Use a short name and a public HTTPS address without a query. Nothing was saved."
    val rule = CompletionHandoff.Rule(saving.id, profile.id, profile.binding, null, review.uri.toString(),
        if (profile.id == CompletionHandoff.DEVICE) "" else MediaManagerImport.normalPath(clientRoot)!!, "", label = review.label,
        pins = review.pins.map { it.hostAddress.orEmpty() }, omitTime = omitTime, conditions = conditions, onError = onError)
    return saving.save(rule, secret, "The secret could not be stored securely on this device, so nothing was saved.")
}

/** Checks the token, finds the one library containing [managerRoot], then seals and saves. Returns a problem, or null. */
private suspend fun savePlex(saving: HandoffSaving, profile: HandoffClient, address: String, token: String,
                             clientRoot: String, managerRoot: String, conditions: LocalCompletionWatches.Rule?): String? {
    val base = ProwlarrClient.normalBase(address) ?: return "Enter Plex's HTTPS address."
    val listed = try { PlexLibraryScan().sections(base, token) } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) { PlexLibraryScan.Sections.Refused(PlexLibraryScan.UNREACHABLE) }
    val sections = when (listed) {
        is PlexLibraryScan.Sections.Refused -> return listed.reason + " Nothing was saved."
        is PlexLibraryScan.Sections.Listed -> listed.sections
    }
    val section = PlexLibraryScan.sectionFor(sections, managerRoot)
        ?: return "No single Plex library contains that folder. Use a folder inside exactly one library. Nothing was saved."
    val rule = CompletionHandoff.Rule(saving.id, profile.id, profile.binding, null, base,
        MediaManagerImport.normalPath(clientRoot)!!, MediaManagerImport.normalPath(managerRoot)!!, plexSection = section.key, conditions = conditions)
    return saving.save(rule, token, "The token could not be stored securely on this device, so nothing was saved.")
}

internal fun CompletionHandoff.Record.receiverEvent(webhookRules: Set<String>): String? {
    val known = when (state) {
        CompletionHandoff.State.DELIVERED, CompletionHandoff.State.UNACKNOWLEDGED -> true
        CompletionHandoff.State.UNCERTAIN, CompletionHandoff.State.SENDING -> ruleId in webhookRules
        else -> false
    }
    return if (known) CompletionHandoff.eventId(ruleId, hash) else null
}

/** Command numbers can recur on different managers. Keep every exact match visible. */
internal fun CompletionHandoff.Record.matchesHandoff(query: String, event: String?): Boolean = when {
    query.isEmpty() -> true
    query.length == 40 -> query.equals(hash, ignoreCase = true)
    query.length == 64 -> query.equals(event, ignoreCase = true)
    else -> commandId != null && commandId > 0 && query == commandId.toString()
}

@Composable
private fun HandoffReceipts(view: HandoffView, current: () -> Boolean, refresh: () -> Unit) {
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val rows = remember(view) {
        val hooks = view.rules.filter { it.webhook }.map { it.id }.toSet()
        view.journal.map { it to it.receiverEvent(hooks) }
    }
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    var query by remember(view, policy, foreground) { mutableStateOf("") }
    var outstanding by remember(view) { mutableStateOf(false) }
    var accepted by remember(view) { mutableStateOf(false) }
    var start by remember(view, query, outstanding, accepted) { mutableIntStateOf(0) }
    val filtered = rows.filter { (record, event) ->
        (!outstanding || record.state.open) && (!accepted || record.state == CompletionHandoff.State.ACCEPTED) &&
            record.matchesHandoff(query, event)
    }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = refresh, modifier = button) { Text("Refresh handoff history") }
    Text("Search this device only. A matching event ID cannot confirm delivery. Different managers can use the same command number.")
    OutlinedTextField(query, { query = it.trim().take(65) }, singleLine = true,
        label = { Text("Exact transfer hash, scan number or webhook event ID") }, modifier = Modifier.fillMaxWidth())
    if (query.isNotEmpty()) TextButton(modifier = button, onClick = { query = "" }) { Text("Clear handoff search") }
    androidx.compose.material3.FilterChip(selected = outstanding, onClick = { outstanding = !outstanding; accepted = false },
        label = { Text("Only sending or unconfirmed") }, modifier = button)
    androidx.compose.material3.FilterChip(selected = accepted, onClick = { accepted = !accepted; outstanding = false },
        label = { Text("Only accepted manager scans awaiting a result") }, modifier = button)
    val end = minOf(start + 10, filtered.size)
    Text(if (filtered.isEmpty()) "No matching handoff records." else "Showing ${start + 1}–$end of ${filtered.size} handoffs",
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (start > 0) OutlinedButton(onClick = { start -= 10 }, modifier = button) { Text("Previous handoffs") }
    for ((record, event) in filtered.subList(start, end)) {
        val destination = view.rules.singleOrNull { it.id == record.ruleId }
        val client = destination?.let { target ->
            view.clients.singleOrNull { it.id == target.profileId && it.binding == target.clientBinding }?.label
        }
        val name = when {
            destination == null -> "Removed handoff"
            destination.webhook -> "Webhook ${destination.label}"
            destination.plexSection != null -> "Plex"
            else -> destination.kind?.title.orEmpty()
        }
        val scan = record.commandId?.let { " · Command $it" }.orEmpty()
        Text("$name$scan" + if (destination != null) " · ${client ?: "Client removed or changed"}" else "")
        val clipboard = rememberInformationClipboard(record, sensitive = true) {
            current() && policy == TransferPrivacyPolicyStore.revision &&
                foreground == TransferPrivacyRuntime.lifecycleRevision
        }
        val label = if (event != null && record.state == CompletionHandoff.State.UNCERTAIN)
            "Not confirmed. Check the receiver log. Chunks will not send again." else record.state.description
        SelectableInformation(clipboard) {
            Text("$label · ${if (record.error) "Transfer error" else record.hash} · ${format.format(Date(record.atMillis))}", style = MaterialTheme.typography.bodySmall)
        }
        if (!record.error) OutlinedButton(onClick = { clipboard.copy(record.hash) }, modifier = button) {
            Text("Copy transfer hash for ${record.hash.take(12)}…")
        }
        record.commandId?.let { command ->
            OutlinedButton(onClick = { clipboard.copy(command.toString()) }, modifier = button) {
                Text("Copy scan number $command")
            }
        }
        if (record.state == CompletionHandoff.State.PLEX_ACCEPTED && record.scanBinding != null &&
            destination?.plexSection != null && client != null && view.readable) {
            androidx.compose.runtime.key(record, destination, policy, foreground) { CheckLibrary(destination, record, current) }
        }
        if (record.scanBinding != null && ((record.state == CompletionHandoff.State.ACCEPTED && record.commandId != null) ||
                (record.state == CompletionHandoff.State.UNCERTAIN && record.commandId == null))) {
            val rule = view.rules.singleOrNull { it.id == record.ruleId && it.kind != null }
            if (view.readable && rule != null && view.clients.any { it.id == rule.profileId && it.binding == rule.clientBinding }) {
                androidx.compose.runtime.key(record, policy, foreground) { CheckAcceptedScan(rule, record, current, refresh) }
            }
        }
        if (event != null) {
            val clipboard = rememberInformationClipboard(event, sensitive = true) {
                current() && policy == TransferPrivacyPolicyStore.revision &&
                    foreground == TransferPrivacyRuntime.lifecycleRevision
            }
            record.reservedBody()?.let { body ->
                Text("Reserved request body. Check the receiver log to confirm receipt.")
                SelectableInformation(clipboard) { Text(body) }
                OutlinedButton({ clipboard.copy(body) }, modifier = button) { Text("Copy reserved JSON") }
            }
            Text("Event $event", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { clipboard.copy(event) }, modifier = button) {
                Text("Copy event ID for ${record.hash.take(12)}…")
            }
        }
    }
    if (end < filtered.size) OutlinedButton(onClick = { start = end }, modifier = button) { Text("More handoffs") }
}

@Composable
private fun CheckAcceptedScan(rule: CompletionHandoff.Rule, record: CompletionHandoff.Record,
                              current: () -> Boolean, refresh: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    var reading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun visible() = current() && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
        policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision
    val uncertain = record.commandId == null
    var candidate by remember(rule, record) { mutableStateOf("") }
    val id = record.commandId ?: candidate.toLongOrNull()?.takeIf { it > 0 && it.toString() == candidate }
    Text("${rule.kind?.title} · ${rule.address}")
    if (uncertain) {
        Text("Compare a possible Copy command from this manager. A matching path can belong to an older scan. The handoff will remain unconfirmed.")
        OutlinedTextField(candidate, {
            if (!reading && it.length <= 19 && it.all { digit -> digit in '0'..'9' }) {
                candidate = it
                message = null
            }
        }, enabled = !reading, singleLine = true, label = { Text("Possible command number") })
    }
    Text("Read this command once with the saved key. A finished scan cannot confirm import. No scan will be sent.")
    OutlinedButton(enabled = !reading && id != null, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (reading || !visible() || id == null || (uncertain && candidate != id.toString())) return@OutlinedButton
        reading = true
        message = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                    val active = {
                        job?.isActive == true && visible() &&
                            RememberedRemoteProtocolProfiles(context).list().singleOrNull { it.id == rule.profileId }
                                ?.let { CompletionHandoff.clientBinding(it) } == rule.clientBinding
                    }
                    val runner = CompletionHandoff.runner(context)
                    if (uncertain) runner.compareCandidate(rule, record, id, active)?.let {
                        "Command $id reports a matching Copy path · ${it.name.lowercase()}. Handoff still unconfirmed."
                    } to null else null to runner.recheck(rule, record, active)
                }
                if (visible() && uncertain && candidate == id.toString()) {
                    message = result.first ?: "Could not verify the number, Copy command and folder together."
                } else if (visible() && !uncertain) when (result.second) {
                    CompletionHandoff.State.COMPLETED, CompletionHandoff.State.FAILED -> refresh()
                    CompletionHandoff.State.ACCEPTED -> message = "Scan still queued or running."
                    else -> message = "Could not confirm this command. Refresh handoff history."
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (visible()) message = "Could not check this command."
            } finally { reading = false }
        }
    }) { Text(if (reading) "Checking scan…" else if (uncertain) "Compare command" else "Check scan ${record.commandId}") }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@Composable
private fun CheckLibrary(rule: CompletionHandoff.Rule, record: CompletionHandoff.Record,
                              current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    var reading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun visible() = current() && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
        policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision
    var start by remember { mutableIntStateOf(0) }
    Text("Read up to 25 library items from ${rule.address} with the saved Plex token. " +
        "Checks for a listed file at or below the mapped transfer path. This check sends no scan and saves no library entries.")
    OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (reading || !visible()) return@OutlinedButton
        reading = true
        message = null
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                    CompletionHandoff.runner(context).checkLibrary(rule, record, start) {
                        job?.isActive == true && visible() &&
                            RememberedRemoteProtocolProfiles(context).list().singleOrNull { it.id == rule.profileId }
                                ?.let { CompletionHandoff.clientBinding(it) } == rule.clientBinding
                    }
                }
                if (visible()) {
                    message = when {
                        page == null -> "Could not verify this library page."
                        page.matched -> "Plex listed a file at this path or inside it. This cannot confirm the scan or the file contents."
                        page.next != null -> "No matching path on this page. More items are available."
                        else -> "No matching path on this page. This was the last page."
                    }
                    start = page?.next ?: 0
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (visible()) message = "Could not read this library page."
            } finally { reading = false }
        }
    }) { Text(if (reading) "Checking library…" else if (start == 0) "Check Plex library" else "Check next page from item ${start + 1}") }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
