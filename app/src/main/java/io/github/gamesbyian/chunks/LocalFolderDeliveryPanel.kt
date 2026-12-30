package io.github.gamesbyian.chunks

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.storage.SafFolderDelivery
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val FOLDER_DELIVERY_TAG = "chunks.details.folder_delivery"

/** Local Details: set, watch or end one transfer's delivery. */
@Composable
internal fun LocalFolderDeliveryPanel(transfer: LocalTransferStatus) {
    val owner = transfer.seedingIdentity() ?: return
    val app = LocalContext.current.applicationContext
    // Both say whether a chosen folder is still needed when a delivery ends.
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { StandingFolderDeliveries.load(app); LocalFolderDeliveries.load(app); RemoteFolderCopies.load(app); RemoteStandingCopies.load(app) } }
    key(owner, transfer.addedAtEpochMillis) {
        val rule = LocalFolderDeliveries.rules[owner]
        Column(Modifier.fillMaxWidth().testTag(FOLDER_DELIVERY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (rule == null) {
                FolderDeliverySetup(transfer, owner)
                WebDavFolderSetup(transfer, owner)
                ChosenFolderSetup(transfer, owner)
            } else FolderDeliveryStatus(rule)
        }
    }
}

@Composable
private fun FolderDeliveryStatus(rule: LocalFolderDeliveries.Rule) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val place = remember(rule.route) { SftpReadRoutes.place(rule.route) }
    var password by remember(rule.id) { mutableStateOf("") }
    fun act(block: () -> Unit) { scope.launch { withContext(Dispatchers.IO) { block() } } }
    val dav = remember(rule.route) { LocalFolderDeliveries.DavRoute.of(rule.route) }
    val chosen = remember(rule.route) { SafRoute.of(rule.route) }
    Text(if (chosen != null) "Deliver to a folder" else "Deliver to a server", style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { heading() })
    Text(if (chosen != null) "${chosen.label}/${SafFolderDelivery.shown(rule.folder)}" else if (dav != null) "${dav.user} · ${dav.folder}${rule.folder}"
        else "${place?.label.orEmpty()} · ${place?.root.orEmpty()}/${rule.folder}")
    val sent = LocalFolderDeliveries.sent[rule.owner]
    Text(rule.phase.label + (sent?.takeIf { rule.phase == LocalFolderDeliveries.Phase.SENDING }?.let { " · ${Units.bytes(it)} so far" } ?: "") +
        ((retryLine(rule.attempts, rule.note, LocalFolderDeliveries.nextTry(rule.owner)).takeIf { rule.phase == LocalFolderDeliveries.Phase.RETRY }
            ?: rule.note)?.let { ". $it" } ?: "") + (if (rule.files == LocalFolderDeliveries.Files.ALL) "" else " ${rule.files.label}.") +
        (if (rule.plex) " Named for Plex." else ""), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (rule.phase == LocalFolderDeliveries.Phase.REVIEW) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (rule.state.verified.isNotEmpty() && rule.unfinished) Text("${rule.state.verified.size} files delivered and read back")
    if (rule.phase == LocalFolderDeliveries.Phase.SIGN_IN) {
        DeliveryPassword(password, dav != null) { password = it }
        OutlinedButton({
            val typed = password
            password = ""
            act { if (LocalFolderDeliveries.signIn(app, rule.owner, typed)) LocalEngineService.start(app) }
        }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = password.isNotEmpty()) { Text("Sign in and continue") }
    }
    if (rule.phase == LocalFolderDeliveries.Phase.DONE) FolderDeliveryUpdate(rule)
    if (rule.phase == LocalFolderDeliveries.Phase.REVIEW && rule.state.held.isNotEmpty()) DifferentFiles(rule)
    if (rule.phase == LocalFolderDeliveries.Phase.REVIEW || rule.phase == LocalFolderDeliveries.Phase.RETRY)
        OutlinedButton({ act { LocalFolderDeliveries.again(app, rule.owner); LocalEngineService.start(app) } },
            Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Try again now") }
    if (rule.state.aside != null) Text("The replaced copy of ${rule.state.asideOf} may still be ${rule.there()} as ${rule.state.aside}.",
        style = MaterialTheme.typography.bodySmall)
    if (rule.unfinished && rule.state.folder != io.github.gamesbyian.chunks.storage.FolderDelivery.Folder.NONE)
        Text("Ending it leaves the files already ${rule.there()}.", style = MaterialTheme.typography.bodySmall)
    if (rule.phase != LocalFolderDeliveries.Phase.DONE && rule.phase != LocalFolderDeliveries.Phase.ENDING) UnfinishedFile(rule)
    if (rule.phase != LocalFolderDeliveries.Phase.ENDING) OutlinedButton({ act { LocalFolderDeliveries.forget(app, rule.owner) } }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (rule.unfinished) "End this delivery" else "Clear this result")
    }
}

private fun LocalFolderDeliveries.Rule.there() = if (SafRoute.of(route) != null) "in the folder" else "on the server"

/** Files on the server that differ from this device's, and the choice to replace some of them. */
@Composable
private fun DifferentFiles(rule: LocalFolderDeliveries.Rule) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val held = rule.state.held
    var chosen by remember(rule.id, held) { mutableStateOf(emptySet<String>()) }
    var message by remember(rule.id, held) { mutableStateOf<String?>(null) }
    val there = remember(rule.route) { rule.there() }
    Text("Different $there", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text("Your other files were delivered. Choose any of these to replace. Chunks sends your file first, moves the " +
        "one $there aside, reads yours back, and then permanently deletes the old one. A file that has changed since this review is kept.",
        style = MaterialTheme.typography.bodySmall)
    held.entries.take(MAX_DIFFERENT_SHOWN).forEach { (path, file) ->
        FilterChip(path in chosen, { chosen = if (path in chosen) chosen - path else chosen + path },
            { Text("$path · ${Units.bytes(file.size)} $there · SHA-256 ${file.sha256.take(12)}…") },
            modifier = Modifier.heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.different.$path"))
    }
    if (held.size > MAX_DIFFERENT_SHOWN) Text("${held.size - MAX_DIFFERENT_SHOWN} more are listed after these are settled.")
    OutlinedButton({
        val picked = chosen
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { LocalFolderDeliveries.replace(app, rule.owner, rule.id, held, picked) } catch (_: java.io.IOException) { false }
            }
            if (!saved) message = "The choice could not be saved. Nothing was replaced." else LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.replace"), enabled = chosen.isNotEmpty()) {
        Text(if (chosen.size == 1) "Replace 1 file $there" else "Replace ${chosen.size} files $there")
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

private const val MAX_DIFFERENT_SHOWN = 50

/** A delivery that ends can also take its unfinished private file with it. */
@Composable
private fun UnfinishedFile(rule: LocalFolderDeliveries.Rule) {
    val part = rule.state.part ?: return
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var asking by remember(rule.id) { mutableStateOf(false) }
    var password by remember(rule.id) { mutableStateOf("") }
    fun end(typed: String?) {
        password = ""
        scope.launch {
            asking = withContext(Dispatchers.IO) {
                try { !LocalFolderDeliveryRunner.end(app, rule.owner, typed) } catch (_: java.io.IOException) { true }
            } && SafRoute.of(rule.route) == null
        }
    }
    Text("An unfinished upload of a file in ${rule.folder}, named $part, may still be ${rule.there()}.", style = MaterialTheme.typography.bodySmall)
    if (asking) {
        Text("Sign in so Chunks can remove it.", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        DeliveryPassword(password, LocalFolderDeliveries.DavRoute.of(rule.route) != null) { password = it }
    }
    OutlinedButton({ end(password.takeIf { asking }) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag("$FOLDER_DELIVERY_TAG.end_unfinished"), enabled = !asking || password.isNotEmpty()) {
        Text("End and remove the unfinished file")
    }
}

/** After a finished delivery: files chosen since, or removed from the server, can be sent to the same folder. */
@Composable
private fun FolderDeliveryUpdate(rule: LocalFolderDeliveries.Rule) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember(rule.id) { mutableStateOf(false) }
    if (!open) {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.update")) {
            Text(if (SafRoute.of(rule.route) != null) "Update the delivered folder…" else "Update the folder on the server…")
        }
        return
    }
    val chosen = remember(rule.route) { SafRoute.of(rule.route) != null }
    var password by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    Text("Chunks reads the delivered files back again and sends any wanted file that is missing there, including files " +
        "chosen since. A different file there is listed for review, never replaced on its own.", style = MaterialTheme.typography.bodySmall)
    if (!chosen) {
        DeliveryPassword(password, LocalFolderDeliveries.DavRoute.of(rule.route) != null) { password = it }
        KeepPassword(keep) { keep = it }
    }
    Button({
        val typed = password
        password = ""
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { LocalFolderDeliveries.update(app, rule.owner, typed, keep) } catch (_: java.io.IOException) { false }
            }
            if (!saved) message = "The update could not be saved. Nothing was sent."
            else LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.update_confirm"),
        enabled = chosen || password.isNotEmpty()) { Text("Check and send missing files") }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

/** One choice of which files are sent; it stays with the delivery. */
@Composable
internal fun DeliveryFiles(chosen: LocalFolderDeliveries.Files, change: (LocalFolderDeliveries.Files) -> Unit) {
    for (option in LocalFolderDeliveries.Files.entries) FilterChip(option == chosen, { change(option) }, { Text(option.label) },
        modifier = Modifier.testTag("$FOLDER_DELIVERY_TAG.files.${option.name}"))
    if (chosen != LocalFolderDeliveries.Files.ALL) Text("Chosen by file name ending. Everything else stays only here.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun KeepPassword(keep: Boolean, change: (Boolean) -> Unit) {
    FilterChip(keep, { change(!keep) }, { Text("Keep the password until this finishes") },
        modifier = Modifier.testTag("$FOLDER_DELIVERY_TAG.keep"))
    Text(if (keep) "The password is encrypted on this device and erased when the delivery ends, so it can continue after a restart."
        else "The password stays in memory. After a restart Chunks asks for it again.", style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DeliveryPassword(value: String, webDav: Boolean = false, change: (String) -> Unit) = SecurePasswordInput(value, change,
    label = if (webDav) "WebDAV password" else "SFTP password", modifier = Modifier.testTag("$FOLDER_DELIVERY_TAG.password"))

internal const val DAV_OR_FTPS = "Existing https:// or ftps:// folder ending in /"

/** Shown only for an FTPS address. */
@Composable
internal fun FtpsNote(address: String) {
    if (address.trimStart().startsWith("ftps:", ignoreCase = true)) Text("FTPS needs a certificate Android trusts for this name. Chunks uses port 21 and asks for " +
        "encryption first; port 990 is encrypted from the start. FTP without encryption is never used.", style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DeliveryField(label: String, tag: String, value: String, change: (String) -> Unit) =
    OutlinedTextField(value, change, singleLine = true, label = { Text(label) },
        modifier = Modifier.fillMaxWidth().testTag("$FOLDER_DELIVERY_TAG.$tag"))

@Composable
private fun FolderDeliverySetup(transfer: LocalTransferStatus, owner: String) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    val complete = transfer.metadataKnown && transfer.progressPpm == 1_000_000
    if (!open) {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.open")) {
            Text(if (complete) "Deliver the whole folder over SFTP…" else "Deliver over SFTP when finished…")
        }
        return
    }
    // The last server used here, without its password.
    val last = remember { LocalFolderDeliveries.rules.values.firstNotNullOfOrNull { SftpReadRoutes.place(it.route) } }
    var server by remember { mutableStateOf(last?.let { it.host + if (it.port == 22) "" else ":${it.port}" }.orEmpty()) }
    var user by remember { mutableStateOf(last?.user.orEmpty()) }
    var pin by remember { mutableStateOf(last?.pin.orEmpty()) }
    var root by remember { mutableStateOf(last?.root.orEmpty()) }
    var folder by remember { mutableStateOf(transfer.name.filter { it != '/' && it != '\\' && it.code >= 32 && it.code != 127 }.take(200)) }
    var password by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf(false) }
    var conditions by remember { mutableStateOf(FolderRequirements()) }
    var files by remember { mutableStateOf(LocalFolderDeliveries.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    val roster = rememberPlexRoster(transfer, owner)
    var message by remember { mutableStateOf<String?>(null) }
    Text("Deliver to a server", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text("When every wanted file is complete, Chunks sends them to a new folder over SFTP and reads every byte back. It " +
        "replaces nothing there without asking, continues after interruptions, and keeps this transfer and its files here. " +
        "It works while Chunks is open or its transfer notification is showing.", style = MaterialTheme.typography.bodySmall)
    DeliveryField("Server or server:port", "server", server) { server = it }
    DeliveryField("SFTP account", "user", user) { user = it }
    DeliveryField("Host fingerprint (SHA256:…)", "pin", pin) { pin = it }
    DeliveryField("Existing folder on the server", "root", root) { root = it }
    DeliveryField("New folder name", "folder", folder) { folder = it }
    DeliveryPassword(password) { password = it }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, FOLDER_DELIVERY_TAG, folder.trim(), roster) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text("Only on an unmetered network") })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text("Only while charging") })
    KeepPassword(keep) { keep = it }
    val place = SftpReadPlace.of(server, user.trim(), pin.trim(), root.trim())
    val named = RemotePaths.safeSegment(folder.trim()) && '/' !in folder
    Button({
        val route = SftpReadRoutes.encode(requireNotNull(place))
        val rule = LocalFolderDeliveries.Rule(owner, transfer.infoHash, transfer.addedAtEpochMillis, route,
            folder.trim(), conditions.unmetered, conditions.charging, files = files, plex = plex)
        val typed = password
        password = ""
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { LocalFolderDeliveries.confirm(app, rule, typed, keep) } catch (_: java.io.IOException) { false }
            }
            if (!saved) message = "The delivery could not be saved. Nothing was sent."
            else if (complete) LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.confirm"),
        enabled = place != null && named && password.isNotEmpty()) { Text(if (complete) "Deliver now" else "Deliver when finished") }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    OutlinedButton({ open = false }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Not now") }
}

@Composable
private fun WebDavFolderSetup(transfer: LocalTransferStatus, owner: String) {
    var open by remember { mutableStateOf(false) }
    if (!open) {
        val complete = transfer.metadataKnown && transfer.progressPpm == 1_000_000
        OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.webdav")) {
            Text(if (complete) "Deliver the whole folder over WebDAV or FTPS…" else "Deliver over WebDAV or FTPS when finished…")
        }
    } else WebDavFolderForm(transfer, owner) { open = false }
}

@Composable
private fun rememberPlexRoster(transfer: LocalTransferStatus, owner: String): () -> List<String>? {
    val engine = LocalEngineHolder.current()
    val fence = LocalMutationFence.revision
    val blocked by fence.blockingState
    val revision = fence.snapshot()
    return remember(owner, engine, transfer.nativeReviewToken, transfer.metadataKnown, transfer.savePath, revision, blocked) {
        {
            fun current() = !blocked && engine != null && LocalEngineHolder.current() === engine && fence.isCurrent(revision)
            try {
                engine?.takeIf { current() && it.registrationCurrent(transfer) }
                    ?.let { LocalFolderDeliveryRunner.plexRoster(it, transfer.infoHash) }?.takeIf { current() }
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}

@Composable
private fun WebDavFolderForm(transfer: LocalTransferStatus, owner: String, close: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val complete = transfer.metadataKnown && transfer.progressPpm == 1_000_000
    val last = remember { LocalFolderDeliveries.rules.values.firstNotNullOfOrNull { LocalFolderDeliveries.DavRoute.of(it.route) } }
    var address by remember { mutableStateOf(last?.folder.orEmpty()) }
    var user by remember { mutableStateOf(last?.user.orEmpty()) }
    var folder by remember { mutableStateOf(transfer.name.filter { it != '/' && it != '\\' && it.code >= 32 && it.code != 127 }.take(200)) }
    var password by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf(false) }
    var conditions by remember { mutableStateOf(FolderRequirements()) }
    var files by remember { mutableStateOf(LocalFolderDeliveries.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    val roster = rememberPlexRoster(transfer, owner)
    var message by remember { mutableStateOf<String?>(null) }
    Text("Deliver to WebDAV or FTPS", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text("When every wanted file is complete, Chunks sends them to a new folder over an encrypted connection and reads every byte back. It " +
        "replaces nothing there without asking, and continues a large interrupted file where the server allows it. It keeps this transfer and its files here. " +
        "It works while Chunks is open or its transfer notification is showing.", style = MaterialTheme.typography.bodySmall)
    DeliveryField(DAV_OR_FTPS, "dav_address", address) { address = it.take(2048) }
    FtpsNote(address)
    HomeServiceAccess(address, HomeServices.Use.WEBDAV, enabled = true)
    DeliveryField("Account", "dav_user", user) { user = it.take(128) }
    DeliveryField("New folder name", "dav_folder", folder) { folder = it }
    DeliveryPassword(password, true) { password = it.take(512) }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, FOLDER_DELIVERY_TAG, folder.trim(), roster) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text("Only on an unmetered network") })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text("Only while charging") })
    KeepPassword(keep) { keep = it }
    val route = LocalFolderDeliveries.DavRoute(address.trim(), user)
    val named = RemotePaths.safeSegment(folder.trim()) && '/' !in folder
    Button({
        val rule = LocalFolderDeliveries.Rule(owner, transfer.infoHash, transfer.addedAtEpochMillis, route.encode(),
            folder.trim(), conditions.unmetered, conditions.charging, files = files, plex = plex)
        val typed = password
        password = ""
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { LocalFolderDeliveries.confirm(app, rule, typed, keep) } catch (_: java.io.IOException) { false }
            }
            if (!saved) message = "Check the folder address and sign-in. Nothing was sent."
            else if (complete) LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.dav_confirm"),
        enabled = address.isNotBlank() && user.isNotBlank() && named && password.isNotEmpty()) {
        Text(if (complete) "Deliver now" else "Deliver when finished")
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    OutlinedButton(close, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Not now") }
}

/** Picks an Android folder. Access is only kept once a delivery is confirmed. */
@Composable
internal fun ChooseDeliveryFolder(chosen: SafRoute?, tag: String, change: (SafRoute) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) scope.launch {
            change(withContext(Dispatchers.IO) { SafRoute(tree.toString(), SafRoute.label(context.contentResolver, tree)) })
        }
    }
    var missing by remember { mutableStateOf(false) }
    chosen?.let { Text("Folder: ${it.label}") }
    OutlinedButton({
        missing = try { picker.launch(null); false } catch (_: android.content.ActivityNotFoundException) { true }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)) { Text(if (chosen == null) "Choose a folder" else "Choose another folder") }
    if (missing) Text("This device has no folder picker.", color = MaterialTheme.colorScheme.error)
}

/** Keeps access to a picked folder. False when its app does not allow that. */
internal fun keepDeliveryFolder(context: android.content.Context, chosen: SafRoute): Boolean = try {
    context.contentResolver.takePersistableUriPermission(android.net.Uri.parse(chosen.tree), SafRoute.FLAGS)
    true
} catch (_: SecurityException) { false }

@Composable
private fun ChosenFolderSetup(transfer: LocalTransferStatus, owner: String) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val complete = transfer.metadataKnown && transfer.progressPpm == 1_000_000
    var open by remember { mutableStateOf(false) }
    if (!open) {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.chosen")) {
            Text(if (complete) "Deliver the whole folder to a folder or storage app…" else "Deliver to a folder or storage app when finished…")
        }
        return
    }
    var chosen by remember { mutableStateOf<SafRoute?>(null) }
    var folder by remember { mutableStateOf(transfer.name.filter { it != '/' && it != '\\' && it.code >= 32 && it.code != 127 }.take(200)) }
    var conditions by remember { mutableStateOf(FolderRequirements()) }
    var files by remember { mutableStateOf(LocalFolderDeliveries.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    val roster = rememberPlexRoster(transfer, owner)
    var message by remember { mutableStateOf<String?>(null) }
    Text("Deliver to a folder or storage app", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text("Choose a folder on an SD card, a USB drive or in a storage app such as a cloud drive. When every wanted file is complete, " +
        "Chunks copies them to a new folder there and reads every byte back through that app, which may upload them later. It " +
        "replaces nothing there without asking, and keeps this transfer and its files here. An interrupted file starts again.",
        style = MaterialTheme.typography.bodySmall)
    ChooseDeliveryFolder(chosen, "$FOLDER_DELIVERY_TAG.choose") { chosen = it }
    DeliveryField("New folder name", "chosen_folder", folder) { folder = it }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, FOLDER_DELIVERY_TAG, folder.trim(), roster) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text("Only on an unmetered network") })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text("Only while charging") })
    val named = RemotePaths.safeSegment(folder.trim()) && '/' !in folder
    Button({
        val place = requireNotNull(chosen)
        val rule = LocalFolderDeliveries.Rule(owner, transfer.infoHash, transfer.addedAtEpochMillis, place.encode(),
            folder.trim(), conditions.unmetered, conditions.charging, files = files, plex = plex)
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                val kept = keepDeliveryFolder(app, place)
                val confirmed = kept && try { LocalFolderDeliveries.confirm(app, rule, "", false) } catch (_: java.io.IOException) { false }
                if (kept && !confirmed) LocalFolderDeliveries.releaseTree(app, rule.route)
                confirmed
            }
            if (!saved) message = "Chunks could not keep access to this folder. Nothing was copied."
            else if (complete) LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.chosen_confirm"), enabled = chosen != null && named) {
        Text(if (complete) "Deliver now" else "Deliver when finished")
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    OutlinedButton({ open = false }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Not now") }
}
