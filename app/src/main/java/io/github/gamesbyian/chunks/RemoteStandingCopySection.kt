package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.storage.SafFolderDelivery
import io.github.gamesbyian.chunks.storage.SafRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal const val STANDING_COPY_TAG = "chunks.automation.standing_copy"

/** One folder of a saved client that Chunks can already read, as set up in Details. */
internal class StandingCopySource(val profileId: String, val label: String, val binding: String, val mapping: RemotePathRule) {
    val title get() = "$label · ${mapping.remoteRoot}"
    val signsIn get() = isAccountRoute(mapping.treeUri)

    companion object {
        fun read(context: android.content.Context): List<StandingCopySource> {
            val store = RemotePathRuleStore(context)
            return RemoteBackgroundMonitor.savedClients(context).filter(RemoteBackgroundMonitor::takesFeeds).flatMap { client ->
                (store.read(client.id) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                    .filterNot { it.complementary }
                    .map { StandingCopySource(client.id, client.label, CompletionHandoff.clientBinding(client), it) }
            }
        }
    }
}

/** Options → Automation: copy every finished transfer of a saved client to a folder on this device or a server. */
@Composable
internal fun RemoteStandingCopySection(sources: (android.content.Context) -> List<StandingCopySource> = StandingCopySource::read) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var known by remember { mutableStateOf<List<StandingCopySource>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(adding) {
        known = withContext(Dispatchers.IO) {
            FolderDeliveryTreeGrants.loadOwners(app)
            try { sources(app) } catch (_: Exception) { emptyList() }
        }
    }
    fun act(failure: String, action: () -> Boolean) {
        scope.launch { issue = if (withContext(Dispatchers.IO) { action() }) null else failure }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(Modifier.fillMaxWidth().testTag(STANDING_COPY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("remote_standing_copy_section.copy_every_finished_transfer_from_a_remote",
            "Copy every finished transfer from a remote client"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(tr("remote_standing_copy_section.while_chunks_is_open_each_transfer_that",
            "While Chunks is open, each transfer that finishes in a client's folder is copied to its own new folder on this device or " +
            "on an SFTP, WebDAV or FTPS server. Every piece is checked against the torrent and every file is read back. Nothing " +
            "changes on the client, and no other file is replaced. A copy that has begun continues while its notification is showing."), style = MaterialTheme.typography.bodySmall)
        val rules = RemoteStandingCopies.rules
        val from = known
        if (from == null) Text(tr("common.reading", "Reading…"))
        else if (rules == null) {
            Text(tr("remote_standing_copy_section.these_rules_could_not_be_read_so", "These rules could not be read, so nothing is copied."), color = MaterialTheme.colorScheme.error)
            OutlinedButton({ act(tr("common.the_rules_could_not_be_cleared", "The rules could not be cleared.")) { RemoteStandingCopies.reset(app) } }, button) { Text(tr("common.clear_these_rules",
                "Clear these rules")) }
        } else {
            rules.forEach { rule -> StandingCopyRow(rule, from.firstOrNull { it.profileId == rule.profileId && it.mapping.remoteRoot == rule.remoteRoot }, ::act) }
            val free = from.filter { source -> rules.none { it.profileId == source.profileId && it.remoteRoot == source.mapping.remoteRoot } }
            if (adding) StandingCopyForm(free) { adding = false }
            else if (free.isEmpty() && rules.isEmpty()) Text(tr("remote_standing_copy_section.first_open_a_finished_transfer_of_a",
                "First open a finished transfer of a saved client and set up its folder under Files on this device."),
                style = MaterialTheme.typography.bodySmall)
            else if (free.isNotEmpty() && rules.size < RemoteStandingCopies.MAX_RULES)
                OutlinedButton({ adding = true; issue = null }, button.testTag("$STANDING_COPY_TAG.open")) { Text(tr("remote_standing_copy_section.set_up_automatic_copies",
                    "Set up automatic copies…")) }
        }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun StandingCopyRow(rule: RemoteStandingCopies.Rule, source: StandingCopySource?, act: (String, () -> Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    var password by remember(rule.id) { mutableStateOf("") }
    Text(tr("remote_standing_copy_section.unmetered_only_while_charging_named_for_plex",
        "{sourceTitle} → {copyTargetLabel}{unmetered, select, yes { · Unmetered only} other {}}{charging, select, yes { · While " +
        "charging} other {}}{detail}{plex, select, yes { · Named for Plex} other {}}",
        source?.title ?: rule.remoteRoot, copyTargetLabel(rule.target), rule.unmetered, rule.charging, (if (rule.files == FolderDeliveryRecord.Files.ALL) "" else " · ${rule.files.label}"), rule.plex))
    if (source != null) FilterChip(rule.background, { act(tr("remote_standing_copy_section.the_rule_could_not_be_changed",
        "The rule could not be changed.")) { RemoteStandingCopies.setBackground(app, rule.id, !rule.background) } },
        { Text(tr("common.also_during_background_checks", "Also during background checks")) }, modifier = Modifier.testTag("$STANDING_COPY_TAG.background"))
    if (rule.background) Text(tr("remote_standing_copy_section.this_also_needs_background_monitoring_and_background",
        "This also needs background monitoring and background handoffs turned on for {sourceLabel} in Connections. Android allows " +
        "each check some minutes. A file too large for that is copied when Chunks is open.",
        source?.label ?: tr("remote_standing_copy_section.the_client",
        "the client")), style = MaterialTheme.typography.bodySmall)
    val own = RemoteFolderCopies.copies.values.filter { it.standing == rule.id }
    Text(tr("remote_standing_copy_section.copying_or_next_copied",
        "{ownCount} copying or next, {ownCount2} copied",
        own.count { it.phase == FolderDeliveryRecord.Phase.SENDING }, own.count { it.phase == FolderDeliveryRecord.Phase.DONE }), style = MaterialTheme.typography.bodySmall)
    RemoteStandingCopies.shown(rule).let { note -> retryLine(rule.failures, note, rule.nextDue).takeUnless { rule.stopped } ?: note }?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (rule.stopped && rule.note != RemoteStandingCopies.CLIENT_CHANGED.english) {
        val toServer = rule.note == RemoteStandingCopies.TARGET_REFUSED.english || rule.note == RemoteStandingCopies.TARGET_PASSWORD_NEEDED.english
        val asks = toServer || source?.signsIn == true
        if (asks) DeliveryPassword(password, if (toServer) LocalFolderDeliveries.DavRoute.of(rule.target) != null else WebDavReadRoutes.isWebDav(source!!.mapping.treeUri)) { password = it.take(512) }
        OutlinedButton({
            val typed = password.takeIf { asks }
            password = ""
            act(tr("remote_standing_copy_section.the_rule_could_not_continue_the_password",
                "The rule could not continue. The password could not be saved.")) { RemoteStandingCopies.resume(app, rule.id, typed.takeIf { !toServer }, typed.takeIf { toServer }) }
        }, button, enabled = source != null && (!asks || password.isNotEmpty())) { Text(tr("common.continue_copying", "Continue copying")) }
    }
    own.filter { it.phase != FolderDeliveryRecord.Phase.SENDING && it.phase != FolderDeliveryRecord.Phase.DONE }.forEach { copy ->
        Text("${SafFolderDelivery.shown(copy.folder)}: ${copy.note.orEmpty()}", style = MaterialTheme.typography.bodySmall)
        OutlinedButton({ act(tr("remote_standing_copy_section.the_copy_could_not_be_ended", "The copy could not be ended.")) {
            RemoteStandingCopies.leave(app, copy.owner)
            RemoteFolderCopies.forget(app, copy.owner)
            true
        } }, button) { Text(tr("remote_standing_copy_section.end_copying", "End copying {folder}", SafFolderDelivery.shown(copy.folder))) }
    }
    OutlinedButton({ act(tr("common.the_rule_could_not_be_removed", "The rule could not be removed.")) { RemoteStandingCopies.remove(app, rule.id) } }, button) { Text(tr("remote_standing_copy_section.stop_copying_these",
        "Stop copying these")) }
}

@Composable
private fun StandingCopyForm(sources: List<StandingCopySource>, close: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var from by remember { mutableStateOf(sources.firstOrNull()) }
    var chosen by remember { mutableStateOf<SafRoute?>(null) }
    var password by remember { mutableStateOf("") }
    var server by remember { mutableStateOf<CopyServer?>(null) }
    var serverPassword by remember { mutableStateOf("") }
    var conditions by remember { mutableStateOf(FolderRequirements(unmetered = true)) }
    var files by remember { mutableStateOf(FolderDeliveryRecord.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Text(tr("remote_standing_copy_section.copy_from", "Copy from"), style = MaterialTheme.typography.titleSmall)
    sources.forEach { option ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(from === option, role = Role.RadioButton) { from = option; password = "" },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton("RemoteStandingCopySection.1", from === option, onClick = null, modifier = Modifier.padding(end = 10.dp))
            Text(option.title)
        }
    }
    Text(tr("remote_standing_copy_section.copy_to", "Copy to"), style = MaterialTheme.typography.titleSmall)
    CopyTarget(server, chosen, serverPassword, { server = it }, { chosen = it }, { serverPassword = it }, STANDING_COPY_TAG, kept = true)
    val asks = from?.signsIn == true
    if (asks) {
        Text(tr("remote_standing_copy_section.sign_in_to_read_the_files", "Sign-in to read the files"), style = MaterialTheme.typography.titleSmall)
        DeliveryPassword(password, from?.let { WebDavReadRoutes.isWebDav(it.mapping.treeUri) } == true) { password = it.take(512) }
        Text(tr("remote_standing_copy_section.this_is_the_password_for_it_is",
            "This is the password for {from}. It is encrypted on this device and kept until you stop these copies or turn off " +
            "remembered sign-ins.",
            from?.let { serverRouteLabel(it.mapping.treeUri) }), style = MaterialTheme.typography.bodySmall)
    }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, STANDING_COPY_TAG) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text(tr("common.only_on_an_unmetered_network",
        "Only on an unmetered network")) })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text(tr("common.only_while_charging",
        "Only while charging")) })
    Text(tr("remote_standing_copy_section.transfers_that_are_finished_already_are_not",
        "Transfers that are finished already are not copied."), style = MaterialTheme.typography.bodySmall)
    val target = server.let { if (it == null) chosen?.encode() else it.route() }
    Button({
        val source = requireNotNull(from)
        val place = chosen.takeIf { server == null }
        val rule = RemoteStandingCopies.Rule(source.profileId, source.binding, source.mapping.remoteRoot, requireNotNull(target),
            conditions.unmetered, conditions.charging, files, plex = plex)
        val typed = password
        val typedThere = serverPassword
        password = ""
        serverPassword = ""
        busy = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                FolderDeliveryTreeGrants.confirm(app, place) {
                    RemoteStandingCopies.add(app, rule, source.mapping, typed, typedThere)
                }
            }
            busy = false
            if (saved) close() else message = if (place == null) tr("remote_standing_copy_section.check_the_server_and_sign_in_the",
                "Check the server and sign-in. The rule was not saved.") else tr("remote_standing_copy_section.the_rule_could_not_be_saved_nothing",
                "The rule could not be saved. Nothing was copied.")
        }
    }, button.testTag("$STANDING_COPY_TAG.confirm"), enabled = !busy && from != null && target != null && (server == null || serverPassword.isNotEmpty()) && (!asks || password.isNotEmpty())) {
        Text(tr("remote_standing_copy_section.copy_these_when_finished", "Copy these when finished"))
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    OutlinedButton(close, button) { Text(tr("common.not_now", "Not now")) }
}
