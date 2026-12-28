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
        withContext(Dispatchers.IO) { StandingFolderDeliveries.load(app); LocalFolderDeliveries.load(app); RemoteFolderCopies.load(app); RemoteStandingCopies.load(app) }
        ready = true
    }
    fun act(failure: String, action: () -> Boolean) {
        scope.launch { issue = if (withContext(Dispatchers.IO) { action() }) null else failure }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(Modifier.fillMaxWidth().testTag(STANDING_DELIVERY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Deliver every finished download", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("Each download gets its own new folder on your server over SFTP, WebDAV or FTPS, or in a folder you choose on this device, and every byte is read back. Nothing " +
            "there is replaced, and the download and its files stay here. Covers downloads still running and any you add later, " +
            "also after a restart. It works while Chunks is open or its transfer notification is showing. Progress is in each " +
            "transfer's Details, where you can also end one delivery.", style = MaterialTheme.typography.bodySmall)
        val rules = StandingFolderDeliveries.rules
        if (!ready) Text("Reading…")
        else if (rules == null) {
            Text("These rules could not be read, so no new download is delivered.", color = MaterialTheme.colorScheme.error)
            OutlinedButton({ act("The rules could not be cleared.") { StandingFolderDeliveries.reset(app) } }, button) { Text("Clear these rules") }
        } else {
            rules.forEach { StandingDeliveryRow(it, ::act) }
            if (adding) StandingDeliveryForm { adding = false }
            else if (rules.size < StandingFolderDeliveries.MAX_RULES)
                OutlinedButton({ adding = true; issue = null }, button.testTag("$STANDING_DELIVERY_TAG.open")) { Text("Set up automatic delivery…") }
        }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

private fun scopeTitle(scope: LocalArchiveRule?) = if (scope == null) "Every download on this device" else "Downloads in ${archiveRuleTitle(scope)}"

@Composable
private fun StandingDeliveryRow(rule: StandingFolderDeliveries.Standing, act: (String, () -> Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val server = remember(rule.route) {
        SftpReadRoutes.place(rule.route)?.let { "${it.label} · ${it.root}" } ?: SafRoute.of(rule.route)?.label ?: WebDavReadRoutes.label(rule.route).orEmpty()
    }
    var password by remember(rule.id) { mutableStateOf("") }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Text("${scopeTitle(rule.scope)} → $server" + (if (rule.unmetered) " · Unmetered only" else "") + (if (rule.charging) " · While charging" else "") +
        (if (rule.files == LocalFolderDeliveries.Files.ALL) "" else " · ${rule.files.label}") + if (rule.plex) " · Named for Plex" else "")
    val own = LocalFolderDeliveries.rules.values.filter { it.standing == rule.id }
    val review = own.count { it.phase == LocalFolderDeliveries.Phase.REVIEW }
    Text("${own.count { it.unfinished }} waiting or sending, ${own.count { it.phase == LocalFolderDeliveries.Phase.DONE }} delivered" +
        if (review > 0) ", $review need review in Details" else "", style = MaterialTheme.typography.bodySmall)
    rule.problem?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        DeliveryPassword(password, WebDavReadRoutes.isWebDav(rule.route)) { typed -> password = typed.take(512) }
        OutlinedButton({
            val typed = password
            password = ""
            act("The password could not be saved.") { StandingFolderDeliveries.signIn(app, rule.id, typed) }
        }, button, enabled = password.isNotEmpty()) { Text("Continue delivering") }
    }
    var changing by remember(rule.id) { mutableStateOf(false) }
    if (changing) StandingDeliveryEdit(rule) { changing = false }
    else OutlinedButton({ changing = true }, button.testTag("$STANDING_DELIVERY_TAG.change")) { Text("Change…") }
    OutlinedButton({ act("The rule could not be removed.") { StandingFolderDeliveries.remove(app, rule.id) } }, button) {
        Text("Stop delivering these")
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
    else DeliveryField("Existing folder on the same server", "standing_change_root", root) { root = it.take(2048) }
    DeliveryFiles(next.files) { next = next.copy(files = it) }
    DeliveryNames(next.plex, "$STANDING_DELIVERY_TAG.change") { next = next.copy(plex = it) }
    FilterChip(next.unmetered, { next = next.copy(unmetered = !next.unmetered) }, { Text("Only on an unmetered network") },
        modifier = Modifier.testTag("$STANDING_DELIVERY_TAG.change_unmetered"))
    FilterChip(next.charging, { next = next.copy(charging = !next.charging) }, { Text("Only while charging") })
    Text("Downloads already set up keep their folder and files, and only the network and charging choices change for them. " +
        "A download that already finished is not added.", style = MaterialTheme.typography.bodySmall)
    val route = if (here != null) chosen?.encode() else if (root == start) reviewed.route
        else StandingFolderDeliveries.sameServer(reviewed.route, root)
    Button({
        val wanted = next.copy(route = requireNotNull(route))
        val place = chosen.takeIf { here != null && route != reviewed.route }
        busy = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                (place == null || keepDeliveryFolder(app, place)) && StandingFolderDeliveries.edit(app, reviewed, wanted).also {
                    if (!it && place != null) LocalFolderDeliveries.releaseTree(app, wanted.route)
                }
            }
            busy = false
            if (saved) close() else message = "The rule could not be changed. One like it may already exist. The earlier rule still applies."
        }
    }, button.testTag("$STANDING_DELIVERY_TAG.change_confirm"), enabled = !busy && route != null && next.copy(route = route) != reviewed) {
        Text("Save changes")
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    OutlinedButton(close, button) { Text("Keep it as it is") }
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
    Text("Which downloads", style = MaterialTheme.typography.titleSmall)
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
    var files by remember { mutableStateOf(LocalFolderDeliveries.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    StandingScope(covered) { covered = it }
    FilterChip(!webDav && !picking, { secret.moved(); webDav = false; picking = false }, { Text("SFTP") })
    FilterChip(webDav && !picking, { secret.moved(); webDav = true; picking = false }, { Text("WebDAV or FTPS") }, modifier = Modifier.testTag("$STANDING_DELIVERY_TAG.webdav"))
    FilterChip(picking, { picking = true }, { Text("Folder or storage app") }, modifier = Modifier.testTag("$STANDING_DELIVERY_TAG.chosen"))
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
        DeliveryField("Server or server:port", "standing_server", server) { secret.moved(); server = it }
        DeliveryField("Host fingerprint (SHA256:…)", "standing_pin", pin) { secret.moved(); pin = it }
        DeliveryField("Existing folder on the server", "standing_root", root) { root = it }
    }
    if (!picking) {
        if (webDav) HomeServiceAccess(root, HomeServices.Use.WEBDAV, enabled = true)
        DeliveryField(if (webDav) "Account" else "SFTP account", "standing_user", user) { secret.moved(); user = it.take(128) }
        SecretInput(secret, Modifier.testTag("$FOLDER_DELIVERY_TAG.password"), !busy, if (webDav) "WebDAV password" else "SFTP password", 512)
        Text("The password is encrypted on this device and kept until you stop these deliveries or turn off remembered sign-ins.",
            style = MaterialTheme.typography.bodySmall)
    }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, STANDING_DELIVERY_TAG) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text("Only on an unmetered network") })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text("Only while charging") })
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
                (place == null || keepDeliveryFolder(app, place)) && StandingFolderDeliveries.add(app, rule, password).also {
                    if (!it && place != null) LocalFolderDeliveries.releaseTree(app, rule.route)
                }
            }
            busy = false
            if (saved) close() else message = "The rule could not be saved. One like it may already exist. Nothing was sent."
        }
    }, button.testTag("$STANDING_DELIVERY_TAG.confirm"), enabled = !busy && route != null && (picking || !secret.isEmpty)) {
        Text("Deliver these when finished")
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    OutlinedButton(close, button) { Text("Not now") }
}
