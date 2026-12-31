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
import androidx.compose.runtime.produceState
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
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal const val STANDING_DELIVERY_TAG = "chunks.automation.standing_delivery"

/** Options → Automation: deliver every finished download to a server folder. */
@Composable
internal fun StandingFolderDeliverySection() {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var ready by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { FolderDeliveryTreeGrants.loadOwners(app) }
        ready = true
    }
    fun act(failure: String, action: () -> Boolean) {
        scope.launch { issue = if (withContext(Dispatchers.IO) { action() }) null else failure }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(Modifier.fillMaxWidth().testTag(STANDING_DELIVERY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("standing_folder_delivery_section.deliver_every_finished_download", "Deliver every finished download"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(tr("standing_folder_delivery_section.each_download_gets_its_own_new_folder",
            "Each download gets its own new folder on your server over SFTP, WebDAV or FTPS, or in a folder you choose on this " +
            "device, and every byte is read back. Nothing there is replaced, and the download and its files stay here. Covers " +
            "downloads still running and any you add later, also after a restart. It works while Chunks is open or its transfer " +
            "notification is showing. Progress is in each transfer's Details, where you can also end one delivery."), style = MaterialTheme.typography.bodySmall)
        val rules = StandingFolderDeliveries.rules
        if (!ready) Text(tr("common.reading", "Reading…"))
        else if (rules == null) {
            Text(tr("standing_folder_delivery_section.these_rules_could_not_be_read_so",
                "These rules could not be read, so no new download is delivered."), color = MaterialTheme.colorScheme.error)
            OutlinedButton({ act(tr("common.the_rules_could_not_be_cleared", "The rules could not be cleared.")) { StandingFolderDeliveries.reset(app) } }, button) { Text(tr("common.clear_these_rules",
                "Clear these rules")) }
        } else {
            rules.forEach { StandingDeliveryRow(it, ::act) }
            if (adding) StandingDeliveryForm { adding = false }
            else if (rules.size < StandingFolderDeliveries.MAX_RULES)
                OutlinedButton({ adding = true; issue = null }, button.testTag("$STANDING_DELIVERY_TAG.open")) { Text(tr("standing_folder_delivery_section.set_up_automatic_delivery",
                    "Set up automatic delivery…")) }
        }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

private fun scopeTitle(scope: LocalArchiveRule?) = if (scope == null) tr("common.every_download_on_this_device",
    "Every download on this device") else tr("standing_folder_delivery_section.downloads_in",
    "Downloads in {archiveRuleTitle}",
    archiveRuleTitle(scope))

@Composable
private fun StandingDeliveryRow(rule: StandingFolderDeliveries.Standing, act: (String, () -> Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val server = remember(rule.route) {
        SftpReadRoutes.place(rule.route)?.let { "${it.label} · ${it.root}" } ?: SafRoute.of(rule.route)?.label ?: WebDavReadRoutes.label(rule.route).orEmpty()
    }
    var password by remember(rule.id) { mutableStateOf("") }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Text(tr("standing_folder_delivery_section.unmetered_only_while_charging_named_for_plex",
        "{scopeTitle} → {server}{unmetered, select, yes { · Unmetered only} other {}}{charging, select, yes { · While charging} other " +
        "{}}{detail}{plex, select, yes { · Named for Plex} other {}}",
        scopeTitle(rule.scope), server, rule.unmetered, rule.charging, (if (rule.files == FolderDeliveryRecord.Files.ALL) "" else " · ${rule.files.label}"), rule.plex))
    val own = LocalFolderDeliveries.rules.values.filter { it.standing == rule.id }
    val review = own.count { it.phase == FolderDeliveryRecord.Phase.REVIEW }
    Text(tr("standing_folder_delivery_section.waiting_or_sending_delivered",
        "{ownCount} waiting or sending, {ownCount2} delivered{detail}",
        own.count { it.unfinished }, own.count { it.phase == FolderDeliveryRecord.Phase.DONE }, if (review > 0) tr("standing_folder_delivery_section.need_review_in_details", ", {review} need review in Details", review) else ""), style = MaterialTheme.typography.bodySmall)
    rule.problem?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        DeliveryPassword(password, WebDavReadRoutes.isWebDav(rule.route)) { typed -> password = typed.take(512) }
        OutlinedButton({
            val typed = password
            password = ""
            act(tr("standing_folder_delivery_section.the_password_could_not_be_saved", "The password could not be saved.")) { StandingFolderDeliveries.signIn(app, rule.id, typed) }
        }, button, enabled = password.isNotEmpty()) { Text(tr("standing_folder_delivery_section.continue_delivering", "Continue delivering")) }
    }
    var changing by remember(rule.id) { mutableStateOf(false) }
    if (changing) StandingDeliveryEdit(rule) { changing = false }
    else OutlinedButton({ changing = true }, button.testTag("$STANDING_DELIVERY_TAG.change")) { Text(tr("common.change", "Change…")) }
    OutlinedButton({ act(tr("common.the_rule_could_not_be_removed", "The rule could not be removed.")) { StandingFolderDeliveries.remove(app, rule.id) } }, button) {
        Text(tr("standing_folder_delivery_section.stop_delivering_these", "Stop delivering these"))
    }
}

/** Changes a saved rule. Another server or account needs a new rule, because it needs another sign-in. */
@Composable
private fun StandingDeliveryEdit(rule: StandingFolderDeliveries.Standing, close: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    // What was on screen when the change began, so a rule that changed meanwhile is not overwritten.
    val reviewed = remember(rule.id) { rule }
    val here = remember(rule.id) { SafRoute.of(reviewed.route) }
    val start = remember(rule.id) { SftpReadRoutes.place(reviewed.route)?.root ?: LocalFolderDeliveries.DavRoute.of(reviewed.route)?.folder.orEmpty() }
    var next by remember(rule.id) { mutableStateOf(reviewed) }
    var chosen by remember(rule.id) { mutableStateOf(here) }
    var root by remember(rule.id) { mutableStateOf(start) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    StandingScope(next.scope) { next = next.copy(scope = it) }
    if (here != null) ChooseDeliveryFolder(chosen, "$STANDING_DELIVERY_TAG.change_choose") { chosen = it }
    else DeliveryField(tr("standing_folder_delivery_section.existing_folder_on_the_same_server", "Existing folder on the same server"), "standing_change_root", root) { root = it.take(2048) }
    DeliveryFiles(next.files) { next = next.copy(files = it) }
    DeliveryNames(next.plex, "$STANDING_DELIVERY_TAG.change") { next = next.copy(plex = it) }
    FilterChip(next.unmetered, { next = next.copy(unmetered = !next.unmetered) }, { Text(tr("common.only_on_an_unmetered_network",
        "Only on an unmetered network")) },
        modifier = Modifier.testTag("$STANDING_DELIVERY_TAG.change_unmetered"))
    FilterChip(next.charging, { next = next.copy(charging = !next.charging) }, { Text(tr("common.only_while_charging",
        "Only while charging")) })
    Text(tr("standing_folder_delivery_section.downloads_already_set_up_keep_their_folder",
        "Downloads already set up keep their folder and files, and only the network and charging choices change for them. A download " +
        "that already finished is not added."), style = MaterialTheme.typography.bodySmall)
    val route = if (here != null) chosen?.encode() else if (root == start) reviewed.route
        else StandingFolderDeliveries.sameServer(reviewed.route, root)
    Button({
        val wanted = next.copy(route = requireNotNull(route))
        val place = chosen.takeIf { here != null && route != reviewed.route }
        busy = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                FolderDeliveryTreeGrants.confirm(app, place) {
                    StandingFolderDeliveries.edit(app, reviewed, wanted)
                }
            }
            busy = false
            if (saved) close() else message = tr("standing_folder_delivery_section.the_rule_could_not_be_changed_one",
                "The rule could not be changed. One like it may already exist. The earlier rule still applies.")
        }
    }, button.testTag("$STANDING_DELIVERY_TAG.change_confirm"), enabled = !busy && route != null && next.copy(route = route) != reviewed) {
        Text(tr("common.save_changes", "Save changes"))
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    OutlinedButton(close, button) { Text(tr("standing_folder_delivery_section.keep_it_as_it_is", "Keep it as it is")) }
}

@Composable
private fun StandingScope(covered: LocalArchiveRule?, choose: (LocalArchiveRule?) -> Unit) {
    val app = LocalContext.current.applicationContext
    val first = remember { covered }
    val scopes by produceState(emptyList<LocalArchiveRule>()) {
        value = withContext(Dispatchers.IO) {
            runCatching { LocalArchiveRuleChoices.scopes(app) }.getOrDefault(emptyList())
        }
    }
    Text(tr("standing_folder_delivery_section.which_downloads", "Which downloads"), style = MaterialTheme.typography.titleSmall)
    (listOf(null, first) + scopes).distinct().forEach { option ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(covered == option, role = Role.RadioButton) { choose(option) },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton("StandingFolderDeliverySection.1", covered == option, onClick = null, modifier = Modifier.padding(end = 10.dp))
            Text(scopeTitle(option))
        }
    }
}

@Composable
private fun StandingDeliveryForm(close: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var covered by remember { mutableStateOf<LocalArchiveRule?>(null) }
    var webDav by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<SafRoute?>(null) }
    var server by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var root by remember { mutableStateOf("") }
    val secret = remember { SecretDraft() }
    var conditions by remember { mutableStateOf(FolderRequirements()) }
    var files by remember { mutableStateOf(FolderDeliveryRecord.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    StandingScope(covered) { covered = it }
    FilterChip(!webDav && !picking, { secret.moved(); webDav = false; picking = false }, { Text("SFTP") })
    FilterChip(webDav && !picking, { secret.moved(); webDav = true; picking = false }, { Text(tr("standing_folder_delivery_section.webdav_or_ftps",
        "WebDAV or FTPS")) }, modifier = Modifier.testTag("$STANDING_DELIVERY_TAG.webdav"))
    FilterChip(picking, { picking = true }, { Text(tr("standing_folder_delivery_section.folder_or_storage_app", "Folder or storage app")) }, modifier = Modifier.testTag("$STANDING_DELIVERY_TAG.chosen"))
    if (!picking) RestoredServerChoice(webDav, !busy) { restored ->
        if (webDav) LocalFolderDeliveries.DavRoute.of(restored.route)?.let { root = it.folder; user = it.user; secret.useSaved(restored.password) }
        else SftpReadRoutes.place(restored.route)?.let {
            server = "${it.host}:${it.port}"; user = it.user; pin = it.pin; root = it.root; secret.useSaved(restored.password) }
    }
    if (picking) ChooseDeliveryFolder(chosen, "$STANDING_DELIVERY_TAG.choose") { chosen = it }
    else if (webDav) {
        DeliveryField(DAV_OR_FTPS, "standing_address", root) { secret.moved(); root = it.take(2048) }
        FtpsNote(root)
    }
    else {
        DeliveryField(tr("common.server_or_server_port", "Server or server:port"), "standing_server", server) { secret.moved(); server = it }
        DeliveryField(tr("common.host_fingerprint_sha256", "Host fingerprint (SHA256:…)"), "standing_pin", pin) { secret.moved(); pin = it }
        DeliveryField(tr("common.existing_folder_on_the_server", "Existing folder on the server"), "standing_root", root) { root = it }
    }
    if (!picking) {
        if (webDav) HomeServiceAccess(root, HomeServices.Use.WEBDAV, enabled = true)
        DeliveryField(if (webDav) tr("common.account_2", "Account") else tr("common.sftp_account", "SFTP account"), "standing_user", user) { secret.moved(); user = it.take(128) }
        SecretInput(secret, Modifier.testTag("$FOLDER_DELIVERY_TAG.password"), !busy, if (webDav) tr("common.webdav_password",
            "WebDAV password") else tr("common.sftp_password",
            "SFTP password"), 512)
        Text(tr("standing_folder_delivery_section.the_password_is_encrypted_on_this_device",
            "The password is encrypted on this device and kept until you stop these deliveries or turn off remembered sign-ins."),
            style = MaterialTheme.typography.bodySmall)
    }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, STANDING_DELIVERY_TAG) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text(tr("common.only_on_an_unmetered_network",
        "Only on an unmetered network")) })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text(tr("common.only_while_charging",
        "Only while charging")) })
    val route = if (picking) chosen?.encode() else if (webDav) serverFolderRoute(root, user)
        else SftpReadPlace.of(server, user.trim(), pin.trim(), root.trim())?.let(SftpReadRoutes::encode)
    Button({
        val rule = StandingFolderDeliveries.Standing(requireNotNull(route), covered, conditions.unmetered, conditions.charging, files = files, plex = plex)
        val password = secret.use()
        val place = chosen.takeIf { picking }
        secret.clear()
        busy = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                FolderDeliveryTreeGrants.confirm(app, place) {
                    StandingFolderDeliveries.add(app, rule, password)
                }
            }
            busy = false
            if (saved) close() else message = tr("standing_folder_delivery_section.the_rule_could_not_be_saved_one",
                "The rule could not be saved. One like it may already exist. Nothing was sent.")
        }
    }, button.testTag("$STANDING_DELIVERY_TAG.confirm"), enabled = !busy && route != null && (picking || !secret.isEmpty)) {
        Text(tr("standing_folder_delivery_section.deliver_these_when_finished", "Deliver these when finished"))
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    OutlinedButton(close, button) { Text(tr("common.not_now", "Not now")) }
}
