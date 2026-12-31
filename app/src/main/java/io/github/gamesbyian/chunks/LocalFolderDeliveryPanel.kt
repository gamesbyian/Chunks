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
import io.github.gamesbyian.chunks.l10n.tr

internal const val FOLDER_DELIVERY_TAG = "chunks.details.folder_delivery"

/** Local Details: set, watch or end one transfer's delivery. */
@Composable
internal fun LocalFolderDeliveryPanel(transfer: LocalTransferStatus) {
    val owner = transfer.seedingIdentity() ?: return
    val app = LocalContext.current.applicationContext
    // Both say whether a chosen folder is still needed when a delivery ends.
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { FolderDeliveryTreeGrants.loadOwners(app) } }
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
private fun FolderDeliveryStatus(rule: FolderDeliveryRecord.Rule) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val place = remember(rule.route) { SftpReadRoutes.place(rule.route) }
    var password by remember(rule.id) { mutableStateOf("") }
    fun act(block: () -> Unit) { scope.launch { withContext(Dispatchers.IO) { block() } } }
    val dav = remember(rule.route) { LocalFolderDeliveries.DavRoute.of(rule.route) }
    val chosen = remember(rule.route) { SafRoute.of(rule.route) }
    Text(if (chosen != null) tr("local_folder_delivery_panel.deliver_to_a_folder", "Deliver to a folder") else tr("local_folder_delivery_panel.deliver_to_a_server", "Deliver to a server"), style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { heading() })
    Text(if (chosen != null) "${chosen.label}/${SafFolderDelivery.shown(rule.folder)}" else if (dav != null) "${dav.user} · ${dav.folder}${rule.folder}"
        else "${place?.label.orEmpty()} · ${place?.root.orEmpty()}/${rule.folder}")
    val sent = LocalFolderDeliveries.sent[rule.owner]
    Text(rule.phase.label + (sent?.takeIf { rule.phase == FolderDeliveryRecord.Phase.SENDING }?.let { tr("common.so_far",
        " · {value} so far",
        Units.bytes(it)) } ?: "") +
        ((retryLine(rule.attempts, rule.note, LocalFolderDeliveries.nextTry(rule.owner)).takeIf { rule.phase == FolderDeliveryRecord.Phase.RETRY }
            ?: rule.note)?.let { ". $it" } ?: "") + (if (rule.files == FolderDeliveryRecord.Files.ALL) "" else " ${rule.files.label}.") +
        (if (rule.plex) tr("local_folder_delivery_panel.named_for_plex", " Named for Plex.") else ""), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (rule.phase == FolderDeliveryRecord.Phase.REVIEW) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (rule.state.verified.isNotEmpty() && rule.unfinished) Text(tr("local_folder_delivery_panel.files_delivered_and_read_back",
        "{verifiedCount} files delivered and read back",
        rule.state.verified.size))
    if (rule.phase == FolderDeliveryRecord.Phase.SIGN_IN) {
        DeliveryPassword(password, dav != null) { password = it }
        OutlinedButton({
            val typed = password
            password = ""
            act { if (LocalFolderDeliveries.signIn(app, rule.owner, typed)) LocalEngineService.start(app) }
        }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = password.isNotEmpty()) { Text(tr("local_folder_delivery_panel.sign_in_and_continue",
            "Sign in and continue")) }
    }
    if (rule.phase == FolderDeliveryRecord.Phase.DONE) FolderDeliveryUpdate(rule)
    if (rule.phase == FolderDeliveryRecord.Phase.REVIEW && rule.state.held.isNotEmpty()) DifferentFiles(rule)
    if (rule.phase == FolderDeliveryRecord.Phase.REVIEW || rule.phase == FolderDeliveryRecord.Phase.RETRY)
        OutlinedButton({ act { LocalFolderDeliveries.again(app, rule.owner); LocalEngineService.start(app) } },
            Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_folder_delivery_panel.try_again_now", "Try again now")) }
    if (rule.state.aside != null) Text(tr("local_folder_delivery_panel.the_replaced_copy_of_may_still_be",
        "The replaced copy of {asideOf} may still be {there} as {aside}.",
        rule.state.asideOf, rule.there(), rule.state.aside),
        style = MaterialTheme.typography.bodySmall)
    if (rule.unfinished && rule.state.folder != io.github.gamesbyian.chunks.storage.FolderDelivery.Folder.NONE)
        Text(tr("local_folder_delivery_panel.ending_it_leaves_the_files_already",
            "Ending it leaves the files already {there}.",
            rule.there()), style = MaterialTheme.typography.bodySmall)
    if (rule.phase != FolderDeliveryRecord.Phase.DONE && rule.phase != FolderDeliveryRecord.Phase.ENDING) UnfinishedFile(rule)
    if (rule.phase != FolderDeliveryRecord.Phase.ENDING) OutlinedButton({ act { LocalFolderDeliveries.forget(app, rule.owner) } }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (rule.unfinished) tr("local_folder_delivery_panel.end_this_delivery", "End this delivery") else tr("common.clear_this_result", "Clear this result"))
    }
}

private fun FolderDeliveryRecord.Rule.there() = if (SafRoute.of(route) != null) tr("local_folder_delivery_panel.in_the_folder",
    "in the folder") else tr("local_folder_delivery_panel.on_the_server",
    "on the server")

/** Files on the server that differ from this device's, and the choice to replace some of them. */
@Composable
private fun DifferentFiles(rule: FolderDeliveryRecord.Rule) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val held = rule.state.held
    var chosen by remember(rule.id, held) { mutableStateOf(emptySet<String>()) }
    var message by remember(rule.id, held) { mutableStateOf<String?>(null) }
    val there = remember(rule.route) { rule.there() }
    Text(tr("local_folder_delivery_panel.different", "Different {there}", there), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text(tr("local_folder_delivery_panel.your_other_files_were_delivered_choose_any",
        "Your other files were delivered. Choose any of these to replace. Chunks sends your file first, moves the one {there} aside, " +
        "reads yours back, and then permanently deletes the old one. A file that has changed since this review is kept.",
        there),
        style = MaterialTheme.typography.bodySmall)
    held.entries.take(MAX_DIFFERENT_SHOWN).forEach { (path, file) ->
        FilterChip(path in chosen, { chosen = if (path in chosen) chosen - path else chosen + path },
            { Text(tr("local_folder_delivery_panel.sha_256",
                "{path} · {fileCount} {there} · SHA-256 {sha256}…",
                path, Units.bytes(file.size), there, file.sha256.take(12))) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.different.$path"))
    }
    if (held.size > MAX_DIFFERENT_SHOWN) Text(tr("local_folder_delivery_panel.more_are_listed_after_these_are_settled",
        "{heldCount} more are listed after these are settled.",
        held.size - MAX_DIFFERENT_SHOWN))
    OutlinedButton({
        val picked = chosen
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { LocalFolderDeliveries.replace(app, rule.owner, rule.id, held, picked) } catch (_: java.io.IOException) { false }
            }
            if (!saved) message = tr("local_folder_delivery_panel.the_choice_could_not_be_saved_nothing",
                "The choice could not be saved. Nothing was replaced.") else LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.replace"), enabled = chosen.isNotEmpty()) {
        Text(if (chosen.size == 1) tr("local_folder_delivery_panel.replace_1_file", "Replace 1 file {there}", there) else tr("local_folder_delivery_panel.replace_files",
            "Replace {chosenCount} files {there}",
            chosen.size, there))
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

private const val MAX_DIFFERENT_SHOWN = 50

/** A delivery that ends can also take its unfinished private file with it. */
@Composable
private fun UnfinishedFile(rule: FolderDeliveryRecord.Rule) {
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
    Text(tr("local_folder_delivery_panel.an_unfinished_upload_of_a_file_in",
        "An unfinished upload of a file in {folder}, named {part}, may still be {there}.",
        rule.folder, part, rule.there()), style = MaterialTheme.typography.bodySmall)
    if (asking) {
        Text(tr("local_folder_delivery_panel.sign_in_so_chunks_can_remove_it", "Sign in so Chunks can remove it."), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        DeliveryPassword(password, LocalFolderDeliveries.DavRoute.of(rule.route) != null) { password = it }
    }
    OutlinedButton({ end(password.takeIf { asking }) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag("$FOLDER_DELIVERY_TAG.end_unfinished"), enabled = !asking || password.isNotEmpty()) {
        Text(tr("local_folder_delivery_panel.end_and_remove_the_unfinished_file", "End and remove the unfinished file"))
    }
}

/** After a finished delivery: files chosen since, or removed from the server, can be sent to the same folder. */
@Composable
private fun FolderDeliveryUpdate(rule: FolderDeliveryRecord.Rule) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember(rule.id) { mutableStateOf(false) }
    if (!open) {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.update")) {
            Text(if (SafRoute.of(rule.route) != null) tr("local_folder_delivery_panel.update_the_delivered_folder",
                "Update the delivered folder…") else tr("local_folder_delivery_panel.update_the_folder_on_the_server",
                "Update the folder on the server…"))
        }
        return
    }
    val chosen = remember(rule.route) { SafRoute.of(rule.route) != null }
    var password by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    Text(tr("local_folder_delivery_panel.chunks_reads_the_delivered_files_back_again",
        "Chunks reads the delivered files back again and sends any wanted file that is missing there, including files chosen since. A " +
        "different file there is listed for review, never replaced on its own."), style = MaterialTheme.typography.bodySmall)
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
            if (!saved) message = tr("local_folder_delivery_panel.the_update_could_not_be_saved_nothing",
                "The update could not be saved. Nothing was sent.")
            else LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.update_confirm"),
        enabled = chosen || password.isNotEmpty()) { Text(tr("local_folder_delivery_panel.check_and_send_missing_files",
            "Check and send missing files")) }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

/** One choice of which files are sent; it stays with the delivery. */
@Composable
internal fun DeliveryFiles(chosen: FolderDeliveryRecord.Files, change: (FolderDeliveryRecord.Files) -> Unit) {
    for (option in FolderDeliveryRecord.Files.entries) FilterChip(option == chosen, { change(option) }, { Text(option.label) },
        modifier = Modifier.testTag("$FOLDER_DELIVERY_TAG.files.${option.name}"))
    if (chosen != FolderDeliveryRecord.Files.ALL) Text(tr("local_folder_delivery_panel.chosen_by_file_name_ending_everything_else",
        "Chosen by file name ending. Everything else stays only here."), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun KeepPassword(keep: Boolean, change: (Boolean) -> Unit) {
    FilterChip(keep, { change(!keep) }, { Text(tr("local_folder_delivery_panel.keep_the_password_until_this_finishes",
        "Keep the password until this finishes")) },
        modifier = Modifier.testTag("$FOLDER_DELIVERY_TAG.keep"))
    Text(if (keep) tr("local_folder_delivery_panel.the_password_is_encrypted_on_this_device",
        "The password is encrypted on this device and erased when the delivery ends, so it can continue after a restart.")
        else tr("local_folder_delivery_panel.the_password_stays_in_memory_after_a",
            "The password stays in memory. After a restart Chunks asks for it again."), style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DeliveryPassword(value: String, webDav: Boolean = false, change: (String) -> Unit) = SecurePasswordInput(value, change,
    label = if (webDav) tr("common.webdav_password", "WebDAV password") else tr("common.sftp_password", "SFTP password"), modifier = Modifier.testTag("$FOLDER_DELIVERY_TAG.password"))

internal val DAV_OR_FTPS: String get() = tr("local_folder_delivery_panel.existing_https_or_ftps_folder_ending_in",
    "Existing https:// or ftps:// folder ending in /")

/** Shown only for an FTPS address. */
@Composable
internal fun FtpsNote(address: String) {
    if (address.trimStart().startsWith("ftps:", ignoreCase = true)) Text(tr("local_folder_delivery_panel.ftps_needs_a_certificate_android_trusts_for",
        "FTPS needs a certificate Android trusts for this name. Chunks uses port 21 and asks for encryption first; port 990 is " +
        "encrypted from the start. FTP without encryption is never used."), style = MaterialTheme.typography.bodySmall)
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
            Text(if (complete) tr("local_folder_delivery_panel.deliver_the_whole_folder_over_sftp", "Deliver the whole folder over SFTP…") else tr("local_folder_delivery_panel.deliver_over_sftp_when_finished",
                "Deliver over SFTP when finished…"))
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
    var files by remember { mutableStateOf(FolderDeliveryRecord.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    val roster = rememberPlexRoster(transfer, owner)
    var message by remember { mutableStateOf<String?>(null) }
    Text(tr("local_folder_delivery_panel.deliver_to_a_server", "Deliver to a server"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text(tr("local_folder_delivery_panel.when_every_wanted_file_is_complete_chunks",
        "When every wanted file is complete, Chunks sends them to a new folder over SFTP and reads every byte back. It replaces " +
        "nothing there without asking, continues after interruptions, and keeps this transfer and its files here. It works while " +
        "Chunks is open or its transfer notification is showing."), style = MaterialTheme.typography.bodySmall)
    DeliveryField(tr("common.server_or_server_port", "Server or server:port"), "server", server) { server = it }
    DeliveryField(tr("common.sftp_account", "SFTP account"), "user", user) { user = it }
    DeliveryField(tr("common.host_fingerprint_sha256", "Host fingerprint (SHA256:…)"), "pin", pin) { pin = it }
    DeliveryField(tr("common.existing_folder_on_the_server", "Existing folder on the server"), "root", root) { root = it }
    DeliveryField(tr("common.new_folder_name", "New folder name"), "folder", folder) { folder = it }
    DeliveryPassword(password) { password = it }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, FOLDER_DELIVERY_TAG, folder.trim(), roster) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text(tr("common.only_on_an_unmetered_network",
        "Only on an unmetered network")) })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text(tr("common.only_while_charging",
        "Only while charging")) })
    KeepPassword(keep) { keep = it }
    val place = SftpReadPlace.of(server, user.trim(), pin.trim(), root.trim())
    val named = RemotePaths.safeSegment(folder.trim()) && '/' !in folder
    Button({
        val route = SftpReadRoutes.encode(requireNotNull(place))
        val rule = FolderDeliveryRecord.Rule(owner, transfer.infoHash, transfer.addedAtEpochMillis, route,
            folder.trim(), conditions.unmetered, conditions.charging, files = files, plex = plex)
        val typed = password
        password = ""
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { LocalFolderDeliveries.confirm(app, rule, typed, keep) } catch (_: java.io.IOException) { false }
            }
            if (!saved) message = tr("local_folder_delivery_panel.the_delivery_could_not_be_saved_nothing",
                "The delivery could not be saved. Nothing was sent.")
            else if (complete) LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.confirm"),
        enabled = place != null && named && password.isNotEmpty()) { Text(if (complete) tr("local_folder_delivery_panel.deliver_now",
            "Deliver now") else tr("local_folder_delivery_panel.deliver_when_finished",
            "Deliver when finished")) }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    OutlinedButton({ open = false }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.not_now", "Not now")) }
}

@Composable
private fun WebDavFolderSetup(transfer: LocalTransferStatus, owner: String) {
    var open by remember { mutableStateOf(false) }
    if (!open) {
        val complete = transfer.metadataKnown && transfer.progressPpm == 1_000_000
        OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.webdav")) {
            Text(if (complete) tr("local_folder_delivery_panel.deliver_the_whole_folder_over_webdav_or",
                "Deliver the whole folder over WebDAV or FTPS…") else tr("local_folder_delivery_panel.deliver_over_webdav_or_ftps_when_finished",
                "Deliver over WebDAV or FTPS when finished…"))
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
    var files by remember { mutableStateOf(FolderDeliveryRecord.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    val roster = rememberPlexRoster(transfer, owner)
    var message by remember { mutableStateOf<String?>(null) }
    Text(tr("local_folder_delivery_panel.deliver_to_webdav_or_ftps", "Deliver to WebDAV or FTPS"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text(tr("local_folder_delivery_panel.when_every_wanted_file_is_complete_chunks_2",
        "When every wanted file is complete, Chunks sends them to a new folder over an encrypted connection and reads every byte " +
        "back. It replaces nothing there without asking, and continues a large interrupted file where the server allows it. It keeps " +
        "this transfer and its files here. It works while Chunks is open or its transfer notification is showing."), style = MaterialTheme.typography.bodySmall)
    DeliveryField(DAV_OR_FTPS, "dav_address", address) { address = it.take(2048) }
    FtpsNote(address)
    HomeServiceAccess(address, HomeServices.Use.WEBDAV, enabled = true)
    DeliveryField(tr("common.account_2", "Account"), "dav_user", user) { user = it.take(128) }
    DeliveryField(tr("common.new_folder_name", "New folder name"), "dav_folder", folder) { folder = it }
    DeliveryPassword(password, true) { password = it.take(512) }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, FOLDER_DELIVERY_TAG, folder.trim(), roster) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text(tr("common.only_on_an_unmetered_network",
        "Only on an unmetered network")) })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text(tr("common.only_while_charging",
        "Only while charging")) })
    KeepPassword(keep) { keep = it }
    val route = LocalFolderDeliveries.DavRoute(address.trim(), user)
    val named = RemotePaths.safeSegment(folder.trim()) && '/' !in folder
    Button({
        val rule = FolderDeliveryRecord.Rule(owner, transfer.infoHash, transfer.addedAtEpochMillis, route.encode(),
            folder.trim(), conditions.unmetered, conditions.charging, files = files, plex = plex)
        val typed = password
        password = ""
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { LocalFolderDeliveries.confirm(app, rule, typed, keep) } catch (_: java.io.IOException) { false }
            }
            if (!saved) message = tr("local_folder_delivery_panel.check_the_folder_address_and_sign_in",
                "Check the folder address and sign-in. Nothing was sent.")
            else if (complete) LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.dav_confirm"),
        enabled = address.isNotBlank() && user.isNotBlank() && named && password.isNotEmpty()) {
        Text(if (complete) tr("local_folder_delivery_panel.deliver_now", "Deliver now") else tr("local_folder_delivery_panel.deliver_when_finished", "Deliver when finished"))
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    OutlinedButton(close, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.not_now", "Not now")) }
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
    chosen?.let { Text(tr("local_folder_delivery_panel.folder", "Folder: {label}", it.label)) }
    OutlinedButton({
        missing = try { picker.launch(null); false } catch (_: android.content.ActivityNotFoundException) { true }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)) { Text(if (chosen == null) tr("common.choose_a_folder",
        "Choose a folder") else tr("local_folder_delivery_panel.choose_another_folder",
        "Choose another folder")) }
    if (missing) Text(tr("local_folder_delivery_panel.this_device_has_no_folder_picker", "This device has no folder picker."), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun ChosenFolderSetup(transfer: LocalTransferStatus, owner: String) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val complete = transfer.metadataKnown && transfer.progressPpm == 1_000_000
    var open by remember { mutableStateOf(false) }
    if (!open) {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.chosen")) {
            Text(if (complete) tr("local_folder_delivery_panel.deliver_the_whole_folder_to_a_folder",
                "Deliver the whole folder to a folder or storage app…") else tr("local_folder_delivery_panel.deliver_to_a_folder_or_storage_app",
                "Deliver to a folder or storage app when finished…"))
        }
        return
    }
    var chosen by remember { mutableStateOf<SafRoute?>(null) }
    var folder by remember { mutableStateOf(transfer.name.filter { it != '/' && it != '\\' && it.code >= 32 && it.code != 127 }.take(200)) }
    var conditions by remember { mutableStateOf(FolderRequirements()) }
    var files by remember { mutableStateOf(FolderDeliveryRecord.Files.ALL) }
    var plex by remember { mutableStateOf(false) }
    val roster = rememberPlexRoster(transfer, owner)
    var message by remember { mutableStateOf<String?>(null) }
    Text(tr("local_folder_delivery_panel.deliver_to_a_folder_or_storage_app_2", "Deliver to a folder or storage app"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text(tr("local_folder_delivery_panel.choose_a_folder_on_an_sd_card",
        "Choose a folder on an SD card, a USB drive or in a storage app such as a cloud drive. When every wanted file is complete, " +
        "Chunks copies them to a new folder there and reads every byte back through that app, which may upload them later. It " +
        "replaces nothing there without asking, and keeps this transfer and its files here. An interrupted file starts again."),
        style = MaterialTheme.typography.bodySmall)
    ChooseDeliveryFolder(chosen, "$FOLDER_DELIVERY_TAG.choose") { chosen = it }
    DeliveryField(tr("common.new_folder_name", "New folder name"), "chosen_folder", folder) { folder = it }
    DeliveryFiles(files) { files = it }
    DeliveryNames(plex, FOLDER_DELIVERY_TAG, folder.trim(), roster) { plex = it }
    FilterChip(conditions.unmetered, { conditions = conditions.copy(unmetered = !conditions.unmetered) }, { Text(tr("common.only_on_an_unmetered_network",
        "Only on an unmetered network")) })
    FilterChip(conditions.charging, { conditions = conditions.copy(charging = !conditions.charging) }, { Text(tr("common.only_while_charging",
        "Only while charging")) })
    val named = RemotePaths.safeSegment(folder.trim()) && '/' !in folder
    Button({
        val place = requireNotNull(chosen)
        val rule = FolderDeliveryRecord.Rule(owner, transfer.infoHash, transfer.addedAtEpochMillis, place.encode(),
            folder.trim(), conditions.unmetered, conditions.charging, files = files, plex = plex)
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                FolderDeliveryTreeGrants.confirm(app, place) {
                    try { LocalFolderDeliveries.confirm(app, rule, "", false) } catch (_: java.io.IOException) { false }
                }
            }
            if (!saved) message = tr("local_folder_delivery_panel.chunks_could_not_keep_access_to_this",
                "Chunks could not keep access to this folder. Nothing was copied.")
            else if (complete) LocalEngineService.start(app)
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$FOLDER_DELIVERY_TAG.chosen_confirm"), enabled = chosen != null && named) {
        Text(if (complete) tr("local_folder_delivery_panel.deliver_now", "Deliver now") else tr("local_folder_delivery_panel.deliver_when_finished", "Deliver when finished"))
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    OutlinedButton({ open = false }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.not_now", "Not now")) }
}
