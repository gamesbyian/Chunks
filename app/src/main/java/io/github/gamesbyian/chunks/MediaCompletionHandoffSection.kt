package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import io.github.gamesbyian.chunks.l10n.joinedWithAnd
import io.github.gamesbyian.chunks.l10n.tr

private class HandoffView(val rules: List<CompletionHandoff.Rule>, val journal: List<CompletionHandoff.Record>,
                          val readable: Boolean, val clients: List<HandoffClient>, val full: Set<String>)

private class HandoffClient(val id: String, val label: String, val binding: String, val onlyFailedChecks: Boolean = false,
                            /** Whether this client can say which category, tag or label a transfer has. */ val labels: Boolean = false,
                            /** Whether Sonarr and Radarr go by a category or label on this client. */ val watched: Boolean = false)

/**
 * O093: automatic copy-only handoff of completed transfers on one saved client to Sonarr or Radarr. With [deviceOnly]
 * it shows only the webhooks for this device's own downloads (O113), which the other views leave out.
 */
@Composable
internal fun MediaCompletionHandoffSection(deviceOnly: Boolean = false,
    /** One saved client's own rules. Without it, only what no saved client's settings can show. */
    client: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var view by remember { mutableStateOf<HandoffView?>(null) }
    var notice by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var changing by remember { mutableStateOf<CompletionHandoff.Rule?>(null) }
    LaunchedEffect(refresh, client) {
        view = withContext(Dispatchers.IO) {
            val store = CompletionHandoff.Store(context)
            val saved = if (deviceOnly) listOf(HandoffClient(CompletionHandoff.DEVICE, tr("common.this_device_2", "This device"), CompletionHandoff.DEVICE)) else try {
                RemoteBackgroundMonitor.savedClients(context).map {
                    HandoffClient(it.id, "${it.label} · ${RemoteProtocolLabels.kind(it.backend)}", CompletionHandoff.clientBinding(it),
                        onlyFailedChecks = it.backend == RemoteBackendKind.RTORRENT,
                        labels = it.backend != RemoteBackendKind.ARIA2 && it.backend != RemoteBackendKind.BIGLYBT,
                        watched = MediaManagerSetups.watches(io.github.gamesbyian.chunks.rpc.TorrentClientKind.of(it.backend)))
                }
            } catch (_: Exception) { null }
            // Clients that cannot be read are not removed clients, so their rules are not listed as such.
            fun shown(rule: CompletionHandoff.Rule) = rule.device == deviceOnly && (deviceOnly ||
                if (client != null) rule.profileId == client else saved != null && saved.none { it.id == rule.profileId })
            val overview = store.overview()
            val (mine, others) = overview.rules.partition(::shown)
            val elsewhere = others.map { it.id }.toSet()
            HandoffView(mine, overview.journal.filter { record -> record.device == deviceOnly && (deviceOnly ||
                if (client != null) mine.any { it.id == record.ruleId } else record.ruleId !in elsewhere) },
                overview.readable, saved.orEmpty().filter { deviceOnly || it.id == client }, overview.full)
        }
    }
    fun save(action: () -> Boolean, failure: String) {
        scope.launch {
            notice = if (withContext(Dispatchers.IO) { action() }) "" else failure
            refresh++
        }
    }
    val current = view ?: return
    if (!deviceOnly && client == null && current.readable && current.rules.isEmpty() && current.journal.isEmpty()) return
    var about by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (client == null) Text(if (deviceOnly) tr("media_completion_handoff_section.rules_for_every_download_or_error",
            "Rules for every download or error") else tr("media_completion_handoff_section.rules_of_removed_clients",
            "Rules of removed clients"), style = MaterialTheme.typography.titleSmall)
        if (client != null) {
            Text(if (current.rules.isEmpty()) tr("media_completion_handoff_section.tell_sonarr_radarr_plex_or_a_webhook",
                "Tell Sonarr, Radarr, Plex or a webhook, get a notification, or add to a Collection.")
                else tr("media_completion_handoff_section.rules_run_once_for_each_transfer", "Rules run once for each transfer."), style = MaterialTheme.typography.bodySmall)
            AboutToggle(tr("media_completion_handoff_section.completion_rules", "completion rules"), about) { about = !about }
        }
        if (deviceOnly || about) Text(if (deviceOnly) tr("media_completion_handoff_section.while_chunks_is_downloading_or_seeding_each",
            "While Chunks is downloading or seeding, each newly finished and verified download on this device can be announced once " +
            "to a webhook or by a notification, or added to a Collection, also after a restart. Other rules can do the same for " +
            "transfers that stop with an error. No name, file or address of a download is sent.")
            else tr("media_completion_handoff_section.while_chunks_is_open_a_saved_clients",
                "While Chunks is open, a saved client's newly completed transfers inside a folder you choose are sent to Sonarr or " +
                "Radarr for one copy-only scan, to Plex for one library scan of that folder, or announced to a webhook. Chunks can " +
                "also notify you or add them to a Collection, for the whole client or one folder. The seeding files are never moved " +
                "or deleted."),
            style = MaterialTheme.typography.bodySmall)
        if (!current.readable) {
            Text(tr("media_completion_handoff_section.chunks_cannot_read_its_handoff_records_so",
                "Chunks cannot read its handoff records, so nothing is sent. Resetting keeps readable rules, which start again from " +
                "each client as it is."), color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { save({ CompletionHandoff.Store(context).reset() }, tr("common.could_not_reset", "Could not reset.")) },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_completion_handoff_section.reset_automatic_handoff",
                    "Reset automatic handoff")) }
        }
        current.rules.forEach { rule ->
            val client = current.clients.firstOrNull { it.id == rule.profileId }?.label ?: tr("media_completion_handoff_section.removed_client",
                "Removed client")
            Text(rule.kind?.let { "${it.title} · $client · ${rule.clientRoot} → ${rule.managerRoot}" }
                ?: if (rule.plexSection != null) tr("media_completion_handoff_section.plex_scan",
                    "Plex scan · {client} · {clientRoot} → {managerRoot}",
                    client, rule.clientRoot, rule.managerRoot)
                else if (rule.here != null) tr("media_completion_handoff_section.errors_only",
                    "{hereText} · {client}{detail}{onError, select, yes { · Errors only} other {}}",
                    rule.hereText(), client, (if (rule.clientRoot.isEmpty()) "" else " · ${rule.clientRoot}"), rule.onError)
                else tr("media_completion_handoff_section.webhook_errors_only_time_omitted",
                    "Webhook {ruleLabel} · {client}{detail}{onError, select, yes { · Errors only} other {}}{omitTime, select, yes { · " +
                    "Time omitted} other { · Includes UTC time}}",
                    rule.label, client, (if (rule.device) "" else " · ${rule.clientRoot}"), rule.onError, rule.omitTime))
            rule.managed?.let { Text(tr("media_completion_handoff_section.leaves_out_the_category_which_imports_by",
                "Leaves out the category “{value}”, which {kindTitle} imports by itself.",
                it, rule.kind?.title), style = MaterialTheme.typography.bodySmall) }
            rule.match?.let { Text(tr("media_completion_handoff_section.only_if", "Only if: {text}", it.text()), style = MaterialTheme.typography.bodySmall) }
            rule.conditions?.let { Text(tr("media_completion_handoff_section.only_when", "Only when: {conditionText}", it.conditionText()), style = MaterialTheme.typography.bodySmall) }
            if (rule.id in current.full) Text(tr("media_completion_handoff_section.handoff_paused_this_rules_duplicate_protection_is",
                "Handoff paused. This rule’s duplicate protection is full. Clearing receipts will not free space."),
                color = MaterialTheme.colorScheme.error)
            else rule.lastIssue?.let { Text(retryLine(rule.failures.coerceAtLeast(1), it, rule.nextDueMillis).orEmpty(), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall) }
            if (current.readable && current.clients.any { it.id == rule.profileId }) OutlinedButton(onClick = { changing = rule },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_completion_handoff_section.change_this_rule",
                    "Change this rule…")) }
            OutlinedButton(onClick = { save({ CompletionHandoff.Store(context).remove(rule.id) }, tr("media_completion_handoff_section.could_not_remove",
                "Could not remove.")) },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_completion_handoff_section.remove_this_rule",
                    "Remove this rule")) }
        }
        if (current.readable && current.clients.isNotEmpty()) OutlinedButton(onClick = { adding = true },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (deviceOnly) tr("media_completion_handoff_section.set_up_a_rule",
                "Set up a rule…") else tr("media_completion_handoff_section.set_up_an_automatic_rule",
                "Set up an automatic rule…")) }
        if (current.journal.isNotEmpty()) {
            Text(tr("media_completion_handoff_section.recent_results", "Recent results"), style = MaterialTheme.typography.titleSmall)
            HandoffReceipts(current, { view === current }, { view = null; refresh++ })
            OutlinedButton(onClick = { save({ CompletionHandoff.Store(context).clear(includeUnconfirmed = true, device = deviceOnly,
                rules = if (deviceOnly) null else current.journal.map { it.ruleId }.toSet()) },
                tr("common.could_not_clear_records", "Could not clear records.")) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_completion_handoff_section.clear_handoff_records",
                    "Clear handoff records")) }
        }
        if (notice.isNotEmpty()) Text(notice, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (adding) HandoffEditor(current.clients, null, close = { adding = false; refresh++ })
    changing?.let { rule ->
        HandoffEditor(current.clients.filter { it.id == rule.profileId }, rule, close = { changing = null; refresh++ })
    }
}

private fun CompletionHandoff.Rule.hereText() = if (here == CompletionHandoff.Here.NOTICE) tr("media_completion_handoff_section.notify",
    "Notify “{label}”",
    label) else tr("media_completion_handoff_section.add_to_collection",
    "Add to Collection “{label}”",
    label)

private fun CompletionHandoff.Match.text() = joinedWithAnd(listOfNotNull(words?.let { tr("media_completion_handoff_section.the_name_has",
    "the name has “{value}”",
    it) },
    label?.let { tr("media_completion_handoff_section.its_category_tag_or_label_is", "its category, tag or label is “{value}”", it) }))

/** One choice: a media manager, Plex, something on this device ([here]), or a webhook receiver when it is none of these. */
private class HandoffAction(val kind: MediaManagerKind?, val plex: Boolean = false, val here: CompletionHandoff.Here? = null) {
    val title get() = kind?.title ?: if (plex) tr("media_completion_handoff_section.plex", "Plex") else when (here) {
        null -> tr("media_completion_handoff_section.webhook", "Webhook")
        CompletionHandoff.Here.NOTICE -> tr("media_completion_handoff_section.notify_on_this_device", "Notify on this device")
        CompletionHandoff.Here.COLLECTION -> tr("media_completion_handoff_section.add_to_a_collection_in_chunks",
            "Add to a Collection in Chunks")
    }
    fun of(rule: CompletionHandoff.Rule) = kind == rule.kind && plex == (rule.plexSection != null) && here == rule.here
}

private val HANDOFF_ACTIONS = MediaManagerKind.entries.map { HandoffAction(it) } + HandoffAction(null, plex = true) + HandoffAction(null) +
    CompletionHandoff.Here.entries.map { HandoffAction(null, here = it) }

@Composable
private fun HandoffEditor(clients: List<HandoffClient>, editing: CompletionHandoff.Rule?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val device = clients.all { it.id == CompletionHandoff.DEVICE }
    val actions = if (device) HANDOFF_ACTIONS.filter { it.kind == null && !it.plex } else HANDOFF_ACTIONS
    var action by remember { mutableStateOf(actions.firstOrNull { editing != null && it.of(editing) } ?: actions.first()) }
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
    var words by remember { mutableStateOf(editing?.match?.words.orEmpty()) }
    var labelled by remember(profile) { mutableStateOf(editing?.match?.label.orEmpty()) }
    // A new rule leaves out what the manager imports by itself. A saved one keeps what it says.
    var leaveOut by remember { mutableStateOf(editing == null || editing.managed != null) }
    val setups = rememberMediaManagerSetups()
    val category = action.kind?.takeIf { profile.watched }?.let { editing?.managed ?: setups?.get(it)?.category }
        ?.takeIf { !it.equals(labelled.trim(), ignoreCase = true) }
    val managed = category?.takeIf { leaveOut }
    val here = action.here
    val webhook = action.kind == null && !action.plex && here == null
    val events = webhook || here != null
    val keeps = editing != null && address.trim() == editing.address && key.isBlank() && !unsigned
    val rootReady = device || here != null && clientRoot.isBlank() ||
        clientRoot.trim().startsWith("/") && MediaManagerImport.normalPath(clientRoot) != null
    val ready = !busy && setups != null && if (here != null) rootReady && hereName(here, label) != null else address.isNotBlank() && (!webhook || label.isNotBlank()) && (key.isNotBlank() || webhook && unsigned || keeps) &&
        rootReady &&
        (webhook || MediaManagerImport.normalPath(managerRoot) != null)

    fun submit() {
        if (busy || !ready) return
        val chosen = action
        val secret = key.trim()
        val receiver = chosen.kind == null && !chosen.plex && chosen.here == null
        val keep = keeps || chosen.here != null && editing != null
        if (chosen.here == null && secret.isEmpty() && !keep && (!receiver || !unsigned)) return
        val client = profile
        val endpoint = address
        val sourceFolder = clientRoot
        val targetFolder = managerRoot
        val name = label
        val omit = omitTime
        val onError = errors
        val only = conditions
        val left = managed
        val match = if (words.isBlank() && labelled.isBlank()) null
            else CompletionHandoff.Match(words.trim().ifEmpty { null }, labelled.trim().ifEmpty { null })
        key = ""
        busy = true
        message = ""
        scope.launch {
            val saving = HandoffSaving(context, editing, keep)
            val used = if (keep) saving.savedKey() else secret
            message = (when {
                chosen.here != null -> saveHere(saving, context, chosen.here, client, name, sourceFolder, only, match, onError)
                editing != null && keep && saving.sameTarget(client, name, sourceFolder, targetFolder) ->
                    saving.save(editing.copy(omitTime = omit, conditions = only, match = match, managed = left), "", tr("common.the_change_could_not_be_saved",
                        "The change could not be saved."))
                used == null -> tr("media_completion_handoff_section.the_saved_key_cannot_be_opened_enter",
                    "The saved key cannot be opened. Enter it again.")
                chosen.kind != null -> saveManager(saving, chosen.kind, client, endpoint, used, sourceFolder, targetFolder, only, match, left)
                chosen.plex -> savePlex(saving, client, endpoint, used, sourceFolder, targetFolder, only, match)
                else -> saveWebhook(saving, client, name, endpoint, used, sourceFolder, omit, only, onError, match)
            }) ?: run {
                busy = false
                close()
                return@launch
            }
            busy = false
        }
    }

    ReviewableAlertDialog(onDismissRequest = { if (!busy) { key = ""; close() } },
        title = { Text(if (editing != null) tr("media_completion_handoff_section.change_this_rule_2", "Change this rule") else if (device) tr("media_completion_handoff_section.set_up_a_rule_2",
            "Set up a rule") else tr("media_completion_handoff_section.set_up_an_automatic_rule_2",
            "Set up an automatic rule")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (events && editing == null) HandoffEvent(errors, profile.onlyFailedChecks, !busy) { errors = it }
                Text(if (here != null) tr("media_completion_handoff_section.chunks_posts_one_notification_with_the_name",
                    "Chunks {here, select, yes {posts one notification with the name you give this rule and a count} other {adds the " +
                    "transfer to the Collection you name, creating it if needed. Remove it later in Details}}. The transfer itself is " +
                    "not changed, and nothing is sent.",
                    here == CompletionHandoff.Here.NOTICE)
                    else if (webhook) tr("media_completion_handoff_section.each_that_stops_with_an_error_sends",
                        "Each {errors, select, yes {} other {newly completed }}{detail}{errors, select, yes { that stops with an " +
                        "error} other {}} sends one POST with only an event name, optional time and ID. Transfer details stay on this " +
                        "device. It is never resent. The address is checked now and must keep resolving to the same addresses. An " +
                        "optional signing secret is stored encrypted.",
                        errors, if (device) tr("media_completion_handoff_section.transfer_on_this_device",
                        "{errors, select, yes {transfer} other {download}} on this device",
                        errors) else tr("media_completion_handoff_section.transfer_in_the_client_folder",
                        "transfer in the client folder"))
                    else if (action.plex) tr("media_completion_handoff_section.each_newly_completed_transfer_in_the_client",
                        "Each newly completed transfer in the client folder asks Plex to scan only that transfer's folder, once. The " +
                        "Plex library is the one whose folders contain the folder you give. Plex reports no scan result. The token is " +
                        "stored encrypted on this device. Plex must be reachable over HTTPS, such as at its plex.direct address.")
                    else tr("media_completion_handoff_section.newly_completed_transfers_in_the_client_folder",
                        "Newly completed transfers in the client folder are sent to the manager for one copy-only scan, once each. " +
                        "The API key is stored encrypted on this device. Check both folders name the same place."))
                if (action.kind != null) Text(tr("media_completion_handoff_section.already_imports_by_itself_from_the_category",
                    "{actionTitle} already imports by itself from the category it watches on a client. Use this rule only for a " +
                    "client it does not watch, or for transfers outside that category.",
                    action.title))
                if (category != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("MediaCompletionHandoffSection.7", leaveOut, { leaveOut = it }, enabled = !busy)
                    Text(tr("media_completion_handoff_section.leave_out_transfers_in_the_category",
                        "Leave out transfers in the category “{category}”",
                        category))
                }
                Text(if (events && errors) tr("media_completion_handoff_section.transfers_already_failing_when_you_save_are",
                    "Transfers already failing when you save are left out. One that keeps failing counts again only after it has " +
                    "worked, and at most once an hour.")
                    else tr("media_completion_handoff_section.transfers_already_complete_when_you_save_are",
                        "Transfers already complete when you save are left out."))
                if (editing != null) Text(tr("media_completion_handoff_section.only_what_was_already_handled_or_skipped",
                    "Only {profileLabel}. What was already handled or skipped is not handled again.",
                    profile.label))
                if (editing == null) actions.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(action === option, enabled = !busy, role = Role.RadioButton) { if (action !== option) { key = ""; address = ""; label = ""; action = option } },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("MediaCompletionHandoffSection.1", action === option, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(option.title)
                    }
                }
                if (webhook) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("MediaCompletionHandoffSection.2", omitTime, { omitTime = it }, enabled = !busy)
                    Text(tr("media_completion_handoff_section.omit_utc_time_from_the_webhook_body", "Omit UTC time from the webhook body"))
                }
                if (webhook) OutlinedTextField(label, { if (it.length <= 64) label = it }, label = { Text(tr("media_completion_handoff_section.receiver_name",
                    "Receiver name")) },
                    singleLine = true, enabled = !busy)
                here?.let { OutlinedTextField(label, { if (it.length <= 64) label = it }, singleLine = true, enabled = !busy,
                    label = { Text(if (it == CompletionHandoff.Here.NOTICE) tr("media_completion_handoff_section.name_shown_in_the_notification",
                        "Name shown in the notification") else tr("common.collection_name",
                        "Collection name")) }) }
                if (here == null) OutlinedTextField(address, { if (it.length <= 2048 && it != address) { key = ""; address = it } }, label = { Text(tr("media_completion_handoff_section.https_address",
                    "{actionTitle} HTTPS address",
                    action.title)) },
                    singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                if (here == null) HomeServiceAccess(address,
                    if (webhook) HomeServices.Use.WEBHOOK else HomeServices.Use.MEDIA, enabled = !busy)
                if (here == null) SecurePasswordInput(key, { if (it.length <= 128) key = it },
                    label = if (webhook) tr("media_completion_handoff_section.signing_secret_optional", "Signing secret (optional)") else if (action.plex) tr("media_completion_handoff_section.plex_token",
                        "Plex token") else tr("media_completion_handoff_section.api_key",
                        "{actionTitle} API key",
                        action.title), enabled = !busy)
                if (keeps && here == null) Text(tr("media_completion_handoff_section.leave_this_empty_to_keep_the_saved",
                    "Leave this empty to keep the saved one."), style = MaterialTheme.typography.bodySmall)
                if (webhook && key.isBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("MediaCompletionHandoffSection.3", unsigned, { unsigned = it }, enabled = !busy)
                    Text(tr("media_completion_handoff_section.allow_unsigned_events_for_this_receiver",
                        "Allow unsigned events for this receiver"))
                }
                if (!device && editing == null) Text(tr("common.client", "Client"), style = MaterialTheme.typography.titleSmall)
                if (!device && editing == null) clients.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(profile === option, enabled = !busy, role = Role.RadioButton) { profile = option },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("MediaCompletionHandoffSection.4", profile === option, onClick = null, modifier = Modifier.padding(end = 10.dp))
                        Text(option.label)
                    }
                }
                if (!device) OutlinedTextField(clientRoot, { if (it.length <= 4096) clientRoot = it },
                    label = { Text(if (here != null) tr("media_completion_handoff_section.only_this_client_folder_optional_starts_with",
                        "Only this client folder (optional, starts with /)") else tr("media_completion_handoff_section.folder_as_the_client_reports_it_starts",
                        "Folder as the client reports it (starts with /)")) }, singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                if (!webhook && here == null) OutlinedTextField(managerRoot, { if (it.length <= 4096) managerRoot = it },
                    label = { Text(tr("media_completion_handoff_section.same_folder_as_sees_it",
                        "Same folder as {actionTitle} sees it",
                        action.title)) }, singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                HandoffMatch(words, { words = it }, labelled.takeIf { profile.labels }, { labelled = it }, !busy)
                HandoffConditions(conditions, !busy) { conditions = it }
                if (busy) Text(tr("media_completion_handoff_section.checking", "Checking {actionTitle}…", action.title), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        },
        confirmButton = { TextButton(onClick = ::submit, enabled = ready) { Text(if (here != null) tr("common.save_rule", "Save rule") else tr("common.check_and_save",
            "Check and save")) } },
        dismissButton = { TextButton(onClick = { key = ""; close() }, enabled = !busy) { Text(tr("common.cancel", "Cancel")) } })
}

/** Narrows a rule to some transfers. [label] is null for a client that does not report one. */
@Composable
private fun HandoffMatch(words: String, setWords: (String) -> Unit, label: String?, setLabel: (String) -> Unit, enabled: Boolean) {
    Text(tr("media_completion_handoff_section.only_if_2", "Only if"), style = MaterialTheme.typography.titleSmall)
    OutlinedTextField(words, { if (it.length <= 100) setWords(it) }, singleLine = true, enabled = enabled,
        label = { Text(tr("media_completion_handoff_section.words_in_the_name_optional", "Words in the name (optional)")) }, supportingText = { Text(tr("media_completion_handoff_section.every_word_has_to_be_in_the",
            "Every word has to be in the name.")) })
    if (label != null) OutlinedTextField(label, { if (it.length <= 100) setLabel(it) }, singleLine = true, enabled = enabled,
        label = { Text(tr("media_completion_handoff_section.category_tag_or_label_optional", "Category, tag or label (optional)")) }, supportingText = { Text(tr("media_completion_handoff_section.exactly_as_the_client_names_it",
            "Exactly as the client names it.")) })
    if (words.isNotBlank() || !label.isNullOrBlank()) Text(tr("media_completion_handoff_section.this_is_checked_once_when_the_transfer",
        "This is checked once, when the transfer finishes or fails. Others are left out for good."), style = MaterialTheme.typography.bodySmall)
}

/** What a rule reacts to. */
@Composable
private fun HandoffEvent(errors: Boolean, onlyFailedChecks: Boolean, enabled: Boolean, choose: (Boolean) -> Unit) {
    Text(tr("media_completion_handoff_section.when", "When"), style = MaterialTheme.typography.titleSmall)
    for (option in listOf(false, true)) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(errors == option, enabled = enabled, role = Role.RadioButton) { choose(option) },
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton("MediaCompletionHandoffSection.5", errors == option, onClick = null, enabled = enabled, modifier = Modifier.padding(end = 10.dp))
        Text(if (!option) tr("media_completion_handoff_section.a_transfer_completes", "A transfer completes") else if (!onlyFailedChecks) tr("media_completion_handoff_section.a_transfer_stops_with_an_error",
            "A transfer stops with an error")
            else tr("media_completion_handoff_section.a_file_check_fails_the_only_error",
                "A file check fails (the only error rTorrent lists)"))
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
    Text(tr("media_completion_handoff_section.only_when_2", "Only when"), style = MaterialTheme.typography.titleSmall)
    if (saved.isEmpty()) {
        Text(tr("media_completion_handoff_section.always_to_limit_this_by_size_time",
            "Always. To limit this by size, time, charging, battery or network, first save a download template in Automation."),
            style = MaterialTheme.typography.bodySmall)
        return
    }
    (listOf<LocalCompletionWatches.Rule?>(null) + saved).forEach { option ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(chosen == option, enabled = enabled, role = Role.RadioButton) { choose(option) },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton("MediaCompletionHandoffSection.6", chosen == option, onClick = null, modifier = Modifier.padding(end = 10.dp))
            Text(option?.conditionText() ?: tr("media_completion_handoff_section.always", "Always"))
        }
    }
    if (chosen != null) Text(tr("media_completion_handoff_section.the_conditions_are_checked_on_this_device",
        "The conditions are checked on this device when Chunks sees the event. If they are not met or not known then, that transfer " +
        "is recorded and never sent."), style = MaterialTheme.typography.bodySmall)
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
        else tr("media_completion_handoff_section.this_handoff_could_not_be_changed_it",
            "This handoff could not be changed. It may have changed meanwhile. The saved one still applies.")
            .takeIf { !store.change(editing, rule, key.takeIf { !keep }) }
    }
}

private fun hereName(here: CompletionHandoff.Here, label: String): String? =
    if (here == CompletionHandoff.Here.COLLECTION) io.github.gamesbyian.chunks.model.CollectionMembershipRules.cleanName(label)
    else label.trim().takeIf { name -> name.isNotEmpty() && name.none { it.isISOControl() } }

/** Saves a rule that only acts on this device. Returns a problem, or null when saved. */
private suspend fun saveHere(saving: HandoffSaving, context: android.content.Context, here: CompletionHandoff.Here, profile: HandoffClient,
                             label: String, clientRoot: String, conditions: LocalCompletionWatches.Rule?,
                             match: CompletionHandoff.Match?, onError: Boolean): String? {
    val name = hereName(here, label) ?: return tr("media_completion_handoff_section.enter_a_valid_name", "Enter a valid name.")
    if (here == CompletionHandoff.Here.NOTICE && !withContext(Dispatchers.IO) { CompletionRuleHere.available(context, onError) })
        return tr("media_completion_handoff_section.android_is_not_showing_these_notifications_allow",
            "Android is not showing these notifications. Allow them in Options, Notifications. Nothing was saved.")
    val root = if (profile.id == CompletionHandoff.DEVICE || clientRoot.isBlank()) "" else MediaManagerImport.normalPath(clientRoot)!!
    return saving.save(CompletionHandoff.Rule(saving.id, profile.id, profile.binding, null, "", root, "", label = name,
        conditions = conditions, onError = onError, here = here, match = match), "", tr("common.the_rule_could_not_be_saved",
            "The rule could not be saved."))
}

/** Checks the key against the manager, then seals and saves the rule. Returns a problem, or null when saved. */
private suspend fun saveManager(saving: HandoffSaving, kind: MediaManagerKind, profile: HandoffClient,
                                address: String, apiKey: String, clientRoot: String, managerRoot: String,
                                conditions: LocalCompletionWatches.Rule?, match: CompletionHandoff.Match?, managed: String?): String? {
    val base = normalServiceBase(address) ?: return tr("media_completion_handoff_section.enter_the_managers_https_address",
        "Enter the manager's HTTPS address.")
    val checked = try { MediaManagerConnectionCheck(kind).read(base, apiKey) } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) { null }
    return when (checked) {
        is MediaManagerCheckResult.Checked -> {
            val rule = CompletionHandoff.Rule(saving.id, profile.id, profile.binding, kind, base,
                MediaManagerImport.normalPath(clientRoot)!!, MediaManagerImport.normalPath(managerRoot)!!, conditions = conditions, match = match, managed = managed)
            saving.save(rule, apiKey, tr("media_completion_handoff_section.the_key_could_not_be_stored_securely",
                "The key could not be stored securely on this device, so nothing was saved."))
        }
        is MediaManagerCheckResult.Refused -> tr("common.nothing_was_saved", "{checkedMessage} Nothing was saved.", checked.message(kind))
        else -> tr("media_completion_handoff_section.did_not_confirm_this_key_nothing_was",
            "{kindTitle} did not confirm this key. Nothing was saved.",
            kind.title)
    }
}

/** Reviews the receiver address (public HTTPS, no query) and pins it, then saves. Returns a problem, or null. */
private suspend fun saveWebhook(saving: HandoffSaving, profile: HandoffClient, label: String, address: String,
                                secret: String, clientRoot: String, omitTime: Boolean, conditions: LocalCompletionWatches.Rule?,
                                onError: Boolean, match: CompletionHandoff.Match?): String? {
    if (secret.length > 128 || secret.any { it.code !in 33..126 }) return tr("media_completion_handoff_section.the_signing_secret_must_be_printable_ascii",
        "The signing secret must be printable ASCII without spaces.")
    val review = withContext(Dispatchers.IO) { CompletionWebhook().review(label, address.trim()) }
        ?: return tr("media_completion_handoff_section.use_a_short_name_and_an_https",
            "Use a short name and an HTTPS address without a query. A private address must be allowed first. Nothing was saved.")
    val rule = CompletionHandoff.Rule(saving.id, profile.id, profile.binding, null, review.uri.toString(),
        if (profile.id == CompletionHandoff.DEVICE) "" else MediaManagerImport.normalPath(clientRoot)!!, "", label = review.label,
        pins = review.pins.map { it.hostAddress.orEmpty() }, omitTime = omitTime, conditions = conditions, onError = onError, match = match)
    return saving.save(rule, secret, tr("media_completion_handoff_section.the_secret_could_not_be_stored_securely",
        "The secret could not be stored securely on this device, so nothing was saved."))
}

/** Checks the token, finds the one library containing [managerRoot], then seals and saves. Returns a problem, or null. */
private suspend fun savePlex(saving: HandoffSaving, profile: HandoffClient, address: String, token: String,
                             clientRoot: String, managerRoot: String, conditions: LocalCompletionWatches.Rule?, match: CompletionHandoff.Match?): String? {
    val base = normalServiceBase(address) ?: return tr("media_completion_handoff_section.enter_plexs_https_address",
        "Enter Plex's HTTPS address.")
    val listed = try { PlexLibraryScan().sections(base, token) } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) { PlexLibraryScan.Sections.Refused(PlexLibraryScan.UNREACHABLE) }
    val sections = when (listed) {
        is PlexLibraryScan.Sections.Refused -> return tr("media_completion_handoff_section.nothing_was_saved",
            "{reason} Nothing was saved.",
            listed.reason)
        is PlexLibraryScan.Sections.Listed -> listed.sections
    }
    val section = PlexLibraryScan.sectionFor(sections, managerRoot)
        ?: return tr("media_completion_handoff_section.no_single_plex_library_contains_that_folder",
            "No single Plex library contains that folder. Use a folder inside exactly one library. Nothing was saved.")
    val rule = CompletionHandoff.Rule(saving.id, profile.id, profile.binding, null, base,
        MediaManagerImport.normalPath(clientRoot)!!, MediaManagerImport.normalPath(managerRoot)!!, plexSection = section.key, conditions = conditions, match = match)
    return saving.save(rule, token, tr("media_completion_handoff_section.the_token_could_not_be_stored_securely",
        "The token could not be stored securely on this device, so nothing was saved."))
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
    var query by remember(view, policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf("") }
    var outstanding by remember(view) { mutableStateOf(false) }
    var accepted by remember(view) { mutableStateOf(false) }
    var start by remember(view, query, outstanding, accepted) { mutableIntStateOf(0) }
    val filtered = rows.filter { (record, event) ->
        (!outstanding || record.state.open) && (!accepted || record.state == CompletionHandoff.State.ACCEPTED) &&
            record.matchesHandoff(query, event)
    }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = refresh, modifier = button) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("media_completion_handoff_section.refresh_handoff_history",
        "Refresh handoff history")) }
    Text(tr("media_completion_handoff_section.search_this_device_only_a_matching_event",
        "Search this device only. A matching event ID cannot confirm delivery. Different managers can use the same command number."))
    OutlinedTextField(query, { query = it.trim().take(65) }, singleLine = true,
        label = { Text(tr("media_completion_handoff_section.exact_transfer_hash_scan_number_or_webhook",
            "Exact transfer hash, scan number or webhook event ID")) }, modifier = Modifier.fillMaxWidth())
    if (query.isNotEmpty()) TextButton(modifier = button, onClick = { query = "" }) { Text(tr("media_completion_handoff_section.clear_handoff_search",
        "Clear handoff search")) }
    androidx.compose.material3.FilterChip(selected = outstanding, onClick = { outstanding = !outstanding; accepted = false },
        label = { Text(tr("media_completion_handoff_section.only_sending_or_unconfirmed", "Only sending or unconfirmed")) }, modifier = button)
    androidx.compose.material3.FilterChip(selected = accepted, onClick = { accepted = !accepted; outstanding = false },
        label = { Text(tr("media_completion_handoff_section.only_accepted_manager_scans_awaiting_a_result",
            "Only accepted manager scans awaiting a result")) }, modifier = button)
    val end = minOf(start + 10, filtered.size)
    Text(if (filtered.isEmpty()) tr("media_completion_handoff_section.no_matching_handoff_records", "No matching handoff records.") else tr("media_completion_handoff_section.showing_of_handoffs",
        "Showing {start}–{end} of {filteredCount} handoffs",
        start + 1, end, filtered.size),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (start > 0) OutlinedButton(onClick = { start -= 10 }, modifier = button) { Text(tr("media_completion_handoff_section.previous_handoffs",
        "Previous handoffs")) }
    for ((record, event) in filtered.subList(start, end)) {
        val destination = view.rules.singleOrNull { it.id == record.ruleId }
        val client = destination?.let { target ->
            view.clients.singleOrNull { it.id == target.profileId && it.binding == target.clientBinding }?.label
        }
        val name = when {
            destination == null -> tr("media_completion_handoff_section.removed_handoff", "Removed handoff")
            destination.here != null -> destination.hereText()
            destination.webhook -> tr("media_completion_handoff_section.webhook_2", "Webhook {destinationLabel}", destination.label)
            destination.plexSection != null -> tr("media_completion_handoff_section.plex", "Plex")
            else -> destination.kind?.title.orEmpty()
        }
        val scan = record.commandId?.let { tr("media_completion_handoff_section.command", " · Command {value}", it) }.orEmpty()
        Text("$name$scan" + if (destination != null) " · ${client ?: tr("media_completion_handoff_section.client_removed_or_changed",
            "Client removed or changed")}" else "")
        val clipboard = rememberInformationClipboard(record, sensitive = true) {
            current() && policy == TransferPrivacyPolicyStore.revision &&
                foreground == TransferPrivacyRuntime.lifecycleRevision
        }
        val label = if (event != null && record.state == CompletionHandoff.State.UNCERTAIN)
            tr("media_completion_handoff_section.not_confirmed_check_the_receiver_log_chunks",
                "Not confirmed. Check the receiver log. Chunks will not send again.") else record.state.description
        SelectableInformation(clipboard) {
            Text("$label · ${if (record.error) tr("media_completion_handoff_section.transfer_error", "Transfer error") else record.hash} · ${format.format(Date(record.atMillis))}", style = MaterialTheme.typography.bodySmall)
        }
        if (!record.error) OutlinedButton(onClick = { clipboard.copy(record.hash) }, modifier = button) {
            Text(tr("media_completion_handoff_section.copy_transfer_hash_for", "Copy transfer hash for {hash}…", record.hash.take(12)))
        }
        record.commandId?.let { command ->
            OutlinedButton(onClick = { clipboard.copy(command.toString()) }, modifier = button) {
                Text(tr("media_completion_handoff_section.copy_scan_number", "Copy scan number {command}", command))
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
                Text(tr("media_completion_handoff_section.reserved_request_body_check_the_receiver_log",
                    "Reserved request body. Check the receiver log to confirm receipt."))
                SelectableInformation(clipboard) { Text(body) }
                OutlinedButton({ clipboard.copy(body) }, modifier = button) { Text(tr("media_completion_handoff_section.copy_reserved_json",
                    "Copy reserved JSON")) }
            }
            Text(tr("media_completion_handoff_section.event", "Event {event}", event), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { clipboard.copy(event) }, modifier = button) {
                Text(tr("media_completion_handoff_section.copy_event_id_for", "Copy event ID for {hash}…", record.hash.take(12)))
            }
        }
    }
    if (end < filtered.size) OutlinedButton(onClick = { start = end }, modifier = button) { Text(tr("media_completion_handoff_section.more_handoffs",
        "More handoffs")) }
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
        Text(tr("media_completion_handoff_section.compare_a_possible_copy_command_from_this",
            "Compare a possible Copy command from this manager. A matching path can belong to an older scan. The handoff will remain " +
            "unconfirmed."))
        OutlinedTextField(candidate, {
            if (!reading && it.length <= 19 && it.all { digit -> digit in '0'..'9' }) {
                candidate = it
                message = null
            }
        }, enabled = !reading, singleLine = true, label = { Text(tr("media_completion_handoff_section.possible_command_number",
            "Possible command number")) })
    }
    Text(tr("media_completion_handoff_section.read_this_command_once_with_the_saved",
        "Read this command once with the saved key. A finished scan cannot confirm import. No scan will be sent."))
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
                        tr("media_completion_handoff_section.command_reports_a_matching_copy_path_handoff",
                            "Command {id} reports a matching Copy path · {name}. Handoff still unconfirmed.",
                            id, it.name.lowercase())
                    } to null else null to runner.recheck(rule, record, active)
                }
                if (visible() && uncertain && candidate == id.toString()) {
                    message = result.first ?: tr("media_completion_handoff_section.could_not_verify_the_number_copy_command",
                        "Could not verify the number, Copy command and folder together.")
                } else if (visible() && !uncertain) when (result.second) {
                    CompletionHandoff.State.COMPLETED, CompletionHandoff.State.FAILED -> refresh()
                    CompletionHandoff.State.ACCEPTED -> message = tr("media_completion_handoff_section.scan_still_queued_or_running",
                        "Scan still queued or running.")
                    else -> message = tr("media_completion_handoff_section.could_not_confirm_this_command_refresh_handoff",
                        "Could not confirm this command. Refresh handoff history.")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (visible()) message = tr("media_completion_handoff_section.could_not_check_this_command",
                    "Could not check this command.")
            } finally { reading = false }
        }
    }) { Text(if (reading) tr("media_completion_handoff_section.checking_scan", "Checking scan…") else if (uncertain) tr("media_completion_handoff_section.compare_command", "Compare command") else tr("media_completion_handoff_section.check_scan",
        "Check scan {commandId}",
        record.commandId)) }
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
    Text(tr("media_completion_handoff_section.read_up_to_25_library_items_from",
        "Read up to 25 library items from {address} with the saved Plex token. Checks for a listed file at or below the mapped " +
        "transfer path. This check sends no scan and saves no library entries.",
        rule.address))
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
                        page == null -> tr("media_completion_handoff_section.could_not_verify_this_library_page",
                            "Could not verify this library page.")
                        page.matched -> tr("media_completion_handoff_section.plex_listed_a_file_at_this_path",
                            "Plex listed a file at this path or inside it. This cannot confirm the scan or the file contents.")
                        page.next != null -> tr("media_completion_handoff_section.no_matching_path_on_this_page_more",
                            "No matching path on this page. More items are available.")
                        else -> tr("media_completion_handoff_section.no_matching_path_on_this_page_this",
                            "No matching path on this page. This was the last page.")
                    }
                    start = page?.next ?: 0
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (visible()) message = tr("media_completion_handoff_section.could_not_read_this_library_page",
                    "Could not read this library page.")
            } finally { reading = false }
        }
    }) { Text(if (reading) tr("media_completion_handoff_section.checking_library", "Checking library…") else if (start == 0) tr("media_completion_handoff_section.check_plex_library",
        "Check Plex library") else tr("media_completion_handoff_section.check_next_page_from_item",
        "Check next page from item {start}",
        start + 1)) }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
