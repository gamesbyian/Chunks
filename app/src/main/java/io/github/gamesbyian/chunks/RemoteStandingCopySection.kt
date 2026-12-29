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
            StandingFolderDeliveries.load(app); LocalFolderDeliveries.load(app); RemoteFolderCopies.load(app); RemoteStandingCopies.load(app)
            try { sources(app) } catch (_: Exception) { emptyList() }
        }
    }
    fun act(failure: String, action: () -> Boolean) {
        scope.launch { issue = if (withContext(Dispatchers.IO) { action() }) null else failure }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(Modifier.fillMaxWidth().testTag(STANDING_COPY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Copy every finished transfer from a remote client", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("While Chunks is open, each transfer that finishes in a client's folder is copied to its own new folder on this device or on an SFTP, WebDAV or FTPS server. " +
            "Every piece is checked against the torrent and every file is read back. Nothing changes on the client, and no other file is " +
            "replaced. A copy that has begun continues while its notification is showing.", style = MaterialTheme.typography.bodySmall)
        val rules = RemoteStandingCopies.rules
        val from = known
        if (from == null) Text("Reading…")
        else if (rules == null) {
            Text("These rules could not be read, so nothing is copied.", color = MaterialTheme.colorScheme.error)
            OutlinedButton({ act("The rules could not be cleared.") { RemoteStandingCopies.reset(app) } }, button) { Text("Clear these rules") }
        } else {
            rules.forEach { rule -> StandingCopyRow(rule, from.firstOrNull { it.profileId == rule.profileId && it.mapping.remoteRoot == rule.remoteRoot }, ::act) }
            val free = from.filter { source -> rules.none { it.profileId == source.profileId && it.remoteRoot == source.mapping.remoteRoot } }
            if (adding) StandingCopyForm(free) { adding = false }
            else if (free.isEmpty() && rules.isEmpty()) Text("First open a finished transfer of a saved client and set up its folder under Files on this device.",
                style = MaterialTheme.typography.bodySmall)
            else if (free.isNotEmpty() && rules.size < RemoteStandingCopies.MAX_RULES)
                OutlinedButton({ adding = true; issue = null }, button.testTag("$STANDING_COPY_TAG.open")) { Text("Set up automatic copies…") }
        }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun StandingCopyRow(rule: RemoteStandingCopies.Rule, source: StandingCopySource?, act: (String, () -> Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    var password by remember(rule.id) { mutableStateOf("") }
    Text("${source?.title ?: rule.remoteRoot} → ${copyTargetLabel(rule.target)}" + (if (rule.unmetered) " · Unmetered only" else "") +
        (if (rule.charging) " · While charging" else "") + (if (rule.files == LocalFolderDeliveries.Files.ALL) "" else " · ${rule.files.label}") +
        if (rule.plex) " · Named for Plex" else "")
    if (source != null) FilterChip(rule.background, { act("The rule could not be changed.") { RemoteStandingCopies.setBackground(app, rule.id, !rule.background) } },
        { Text("Also during background checks") }, modifier = Modifier.testTag("$STANDING_COPY_TAG.background"))
    if (rule.background) Text("This also needs background monitoring and background handoffs turned on for ${source?.label ?: "the client"} in Connections. " +
        "Android allows each check some minutes. A file too large for that is copied when Chunks is open.", style = MaterialTheme.typography.bodySmall)
    val own = RemoteFolderCopies.copies.values.filter { it.standing == rule.id }
    Text("${own.count { it.phase == LocalFolderDeliveries.Phase.SENDING }} copying or next, " +
        "${own.count { it.phase == LocalFolderDeliveries.Phase.DONE }} copied", style = MaterialTheme.typography.bodySmall)
    (retryLine(rule.failures, rule.note, rule.nextDue).takeUnless { rule.stopped } ?: rule.note)?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (rule.stopped && rule.note != RemoteStandingCopies.CLIENT_CHANGED) {
        val toServer = rule.note == RemoteStandingCopies.TARGET_REFUSED || rule.note == RemoteStandingCopies.TARGET_PASSWORD_NEEDED
        val asks = toServer || source?.signsIn == true
        if (asks) DeliveryPassword(password, if (toServer) LocalFolderDeliveries.DavRoute.of(rule.target) != null else WebDavReadRoutes.isWebDav(source!!.mapping.treeUri)) { password = it.take(512) }
        OutlinedButton({
            val typed = password.takeIf { asks }
            password = ""
            act("The rule could not continue. The password could not be saved.") { RemoteStandingCopies.resume(app, rule.id, typed.takeIf { !toServer }, typed.takeIf { toServer }) }
        }, button, enabled = source != null && (!asks || password.isNotEmpty())) { Text("Continue copying") }
    }
    own.filter { it.phase != LocalFolderDeliveries.Phase.SENDING && it.phase != LocalFolderDeliveries.Phase.DONE }.forEach { copy ->
        Text("${SafFolderDelivery.shown(copy.folder)}: ${copy.note.orEmpty()}", style = MaterialTheme.typography.bodySmall)
        OutlinedButton({ act("The copy could not be ended.") {
            RemoteStandingCopies.leave(app, copy.owner)
            RemoteFolderCopies.forget(app, copy.owner)
            true
        } }, button) { Text("End copying ${SafFolderDelivery.shown(copy.folder)}") }
    }
    OutlinedButton({ act("The rule could not be removed.") { RemoteStandingCopies.remove(app, rule.id) } }, button) { Text("Stop copying these") }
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
    var files by remember { mutableStateOf(LocalFolderDeliveries.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Text("Copy from", style = MaterialTheme.typography.titleSmall)
    sources.forEach { option ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(from === option, role = Role.RadioButton) { from = option; password = "" },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton("RemoteStandingCopySection.1", from === option, onClick = null, modifier = Modifier.padding(end = 10.dp))
            Text(option.title)
        }
    }
    Text("Copy to", style = MaterialTheme.typography.titleSmall)
    CopyTarget(server, chosen, serverPassword, { server = it }, { chosen = it }, { serverPassword = it }, STANDING_COPY_TAG, kept = true)
    val asks = from?.signsIn == true
    if (asks) {
        Text("Sign-in to read the files", style = MaterialTheme.typography.titleSmall)
        DeliveryPassword(password, from?.let { WebDavReadRoutes.isWebDav(it.mapping.treeUri) } == true) { password = it.take(512) }
        Text("This is the password for ${from?.let { serverRouteLabel(it.mapping.treeUri) }}. It is encrypted on this device and kept until you stop " +
            "these copies or turn off remembered sign-ins.", style = MaterialTheme.typography.bodySmall)
    }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, STANDING_COPY_TAG) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text("Only on an unmetered network") })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text("Only while charging") })
    Text("Transfers that are finished already are not copied.", style = MaterialTheme.typography.bodySmall)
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
                (place == null || keepDeliveryFolder(app, place)) && RemoteStandingCopies.add(app, rule, source.mapping, typed, typedThere).also {
                    if (!it) LocalFolderDeliveries.releaseTree(app, rule.target)
                }
            }
            busy = false
            if (saved) close() else message = if (place == null) "Check the server and sign-in. The rule was not saved." else "The rule could not be saved. Nothing was copied."
        }
    }, button.testTag("$STANDING_COPY_TAG.confirm"), enabled = !busy && from != null && target != null && (server == null || serverPassword.isNotEmpty()) && (!asks || password.isNotEmpty())) {
        Text("Copy these when finished")
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    OutlinedButton(close, button) { Text("Not now") }
}
