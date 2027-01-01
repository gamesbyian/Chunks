package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Saved path rules, per exact remote client. Paths and folder links are device-private
 * Chunks metadata; no password, passkey or torrent is stored. An SFTP rule keeps the server, account name and host key. The client's identity is
 * fingerprinted before it becomes a key.
 */
internal class RemotePathRuleStore(private val context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    sealed interface Read {
        data class Rules(val rules: List<RemotePathRule>) : Read
        /** A damaged record maps nothing; the person can clear it. */
        object Unreadable : Read
    }

    fun read(clientId: String): Read = synchronized(lock) { decode(prefs.getString(key(clientId), null)) }

    /** Adds a proven route. Different transports may share the exact same root. */
    fun add(clientId: String, rule: RemotePathRule): Boolean {
        if (!RemoteStandingCopies.pinLegacySources(context, clientId)) return false
        return synchronized(lock) {
            if (RemotePaths.normalRoot(rule.remoteRoot) != rule.remoteRoot) return false
            val current = (decode(prefs.getString(key(clientId), null)) as? Read.Rules)?.rules ?: return false
            if (current.size >= MAX_RULES || current.any { !compatibleFileAccessRoutes(it, rule.remoteRoot, rule.treeUri) }) return false
            val entry = rule.copy(complementary = current.any { it.remoteRoot == rule.remoteRoot })
            prefs.edit().putString(key(clientId), encode(current + entry)).commit()
        }
    }

    /** Puts [rule] in the place of [old], after its proof. Nothing changes when it overlaps another saved root. */
    fun replace(clientId: String, old: RemotePathRule, rule: RemotePathRule): Boolean {
        if (!RemoteStandingCopies.pinLegacySources(context, clientId)) return false
        return synchronized(lock) {
            if (RemotePaths.normalRoot(rule.remoteRoot) != rule.remoteRoot) return false
            val current = (decode(prefs.getString(key(clientId), null)) as? Read.Rules)?.rules ?: return false
            val others = current - old
            if (old !in current || others.any { !compatibleFileAccessRoutes(it, rule.remoteRoot, rule.treeUri) }) return false
            RecoveryPlaceMemory(context).forget(RecoveryPlaceMemory.remote(clientId, old))
            val entry = rule.copy(complementary = if (old.remoteRoot == rule.remoteRoot) old.complementary
                else others.any { it.remoteRoot == rule.remoteRoot })
            prefs.edit().putString(key(clientId), encode(current.map { if (it == old) entry else it })).commit()
        }
    }

    /** Removes exactly the route shown to the user. Older grants must not apply to its replacement. */
    fun remove(clientId: String, rule: RemotePathRule): Boolean {
        RemoteStandingCopies.pinLegacySources(context, clientId)
        return synchronized(lock) {
            val current = (decode(prefs.getString(key(clientId), null)) as? Read.Rules)?.rules ?: return false
            if (rule !in current) return false
            RecoveryPlaceMemory(context).forget(RecoveryPlaceMemory.remote(clientId, rule))
            prefs.edit().putString(key(clientId), encode(current - rule)).commit()
        }
    }

    fun remove(clientId: String, remoteRoot: String): Boolean {
        RemoteStandingCopies.pinLegacySources(context, clientId)
        return synchronized(lock) {
            val current = (decode(prefs.getString(key(clientId), null)) as? Read.Rules)?.rules
            // Whatever the record held, none of this client's earlier finds outlive the access they came through.
            RecoveryPlaceMemory(context).forgetClient(clientId)
            val edit = prefs.edit()
            if (current == null) edit.remove(key(clientId)) else edit.putString(key(clientId), encode(current.filter { it.remoteRoot != remoteRoot }))
            edit.commit()
        }
    }

    /** True when any client's rule still uses [treeUri], so its read grant must be kept. */
    fun treeInUse(treeUri: String): Boolean = synchronized(lock) {
        prefs.all.values.any { value -> ((decode(value as? String) as? Read.Rules)?.rules ?: emptyList()).any { it.treeUri == treeUri } }
    }

    private fun key(clientId: String) = "rules_" + MessageDigest.getInstance("SHA-256")
        .digest(clientId.toByteArray()).toHexString()

    private fun encode(rules: List<RemotePathRule>) = JSONArray().apply {
        rules.forEach { r ->
            put(JSONObject().put("root", r.remoteRoot).put("tree", r.treeUri).put("hash", r.proof.infoHash)
                .put("pieces", r.proof.pieces).put("files", r.proof.files).put("at", r.proof.atMillis)
                .put("complementary", r.complementary))
        }
    }.toString()

    private fun decode(raw: String?): Read {
        if (raw == null) return Read.Rules(emptyList())
        return try {
            val array = JSONArray(raw)
            Read.Rules((0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                val root = RemotePaths.normalRoot(o.getString("root")).takeIf { it == o.getString("root") }
                    ?: return Read.Unreadable
                RemotePathRule(root, o.getString("tree"),
                    RemotePathRule.Proof(o.getString("hash"), o.getInt("pieces"), o.getInt("files"), o.getLong("at")),
                    complementary = o.optBoolean("complementary"))
            })
        } catch (_: JSONException) { Read.Unreadable }
    }

    companion object {
        const val PREFS = "chunks_remote_path_rules_v1"
        const val MAX_RULES = 8
        private val lock = Any()
    }
}

internal const val REMOTE_PATHS_TAG = "chunks.details.remote_paths"

/** Transient chooser state belongs to the open Details route and its exact client. */
internal class RemotePathFolderDraft {
    var expanded by mutableStateOf(false)
    var remoteRoot by mutableStateOf("")
    var tree by mutableStateOf<Uri?>(null)
    /** The saved folder that the next one replaces. */
    var editing by mutableStateOf<RemotePathRule?>(null)
    var pickerPending = false
    var admitPickerResult = false

    fun clear() {
        admitPickerResult = false
        expanded = false
        remoteRoot = ""
        tree = null
        editing = null
    }
}

internal class RemotePathFolderPicker(val draft: RemotePathFolderDraft, val choose: () -> Unit)

@Composable
internal fun rememberRemotePathFolderPicker(privacyAdmitted: Boolean? = true): RemotePathFolderPicker {
    val draft = remember { RemotePathFolderDraft() }
    val latestAdmission by rememberUpdatedState(privacyAdmitted)
    val contract = remember { ActivityResultContracts.OpenDocumentTree() }
    val picker = rememberLauncherForActivityResult(contract) { uri ->
        if (draft.admitPickerResult && latestAdmission != false && uri != null) draft.tree = uri
        draft.pickerPending = false
        draft.admitPickerResult = false
    }
    if (privacyAdmitted == false) SideEffect { draft.clear() }
    return RemotePathFolderPicker(draft) {
        if (latestAdmission == true && !draft.pickerPending) {
            draft.pickerPending = true
            draft.admitPickerResult = true
            picker.launch(null)
        }
    }
}

/**
 * F03.24 in a remote transfer's Details: find this complete transfer's files in a
 * folder this device can read, and open one here. Each find repeats the piece test,
 * so a changed or swapped folder is caught. Nothing on the client is changed.
 */
@Composable
internal fun RemoteFilesOnThisDevice(
    hash: String, clientLabel: String, clientId: String, current: Boolean, client: TorrentClient,
    /** The client's own original torrent for [hash]; rTorrent's comes through its read-only ruTorrent source export. */
    metainfo: suspend (String) -> ByteArray? = { client.metainfo(it) },
    /** The full identity of a job listed with a v2 hash; [hash] is then only the client's own name for it. */
    registered: io.github.gamesbyian.chunks.model.TorrentIdentity? = null,
    transfer: suspend (String) -> ClientTorrent? = { client.torrent(it) },
    storeFactory: (Context) -> RemotePathRuleStore = ::RemotePathRuleStore,
    treeFactory: (Context, String) -> MappedTree = ::mappedTree,
    clock: () -> Long = System::currentTimeMillis,
    /** The client's own file list: which files it finished, and their present names. */
    files: suspend (String) -> List<io.github.gamesbyian.chunks.rpc.ClientFile>? = { client.finishedFiles(it) },
    copyOwner: DetailCopyOwner? = null,
    folderPicker: RemotePathFolderPicker = key(hash, clientId) { rememberRemotePathFolderPicker() }
) {
    val context = LocalContext.current
    val store = remember(context) { storeFactory(context) }
    val scope = rememberCoroutineScope()
    val access = remember(hash, clientId) { FileAccessState() }
    var busy by access::busy
    var status by access::status
    var found by remember(hash, clientId) { mutableStateOf<List<MappingCheck.Found>>(emptyList()) }
    // Whether [found] is every file of the transfer.
    var whole by remember(hash, clientId) { mutableStateOf(false) }
    var checkedRoot by remember(hash, clientId) { mutableStateOf<Pair<RemotePathRule, String>?>(null) }
    var reviewing by remember(hash, clientId) { mutableStateOf<MappingCheck.Found?>(null) }
    val latestCurrent by rememberUpdatedState(current)
    val latestOwner by rememberUpdatedState(copyOwner)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    FileAccessRules(access, clientId, store)

    /** One exact read of this transfer and its torrent from the client; the check itself runs on IO too. */
    suspend fun readTransfer(): Pair<ClientTorrent?, ByteArray?> = withContext(Dispatchers.IO) {
        val row = transfer(hash)?.takeIf { it.hash.equals(hash, ignoreCase = true) }
        row to if (row != null) metainfo(hash) else null
    }

    /** Null when this client lists no files. A complete transfer is still found under its torrent's names. */
    suspend fun readFiles() = withContext(Dispatchers.IO) {
        try { files(hash) } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) { null }
    }

    fun clientFailure(error: Exception) = tr("remote_path_mapping_ui.could_not_be_read",
        "{clientLabel} could not be read: {error}",
        clientLabel, RemoteProtocolConnect.explain(error))

    Column(Modifier.fillMaxWidth().testTag(REMOTE_PATHS_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("remote_path_mapping_ui.files_on_this_device", "Files on this device"), style = MaterialTheme.typography.titleSmall)
        val saved = access.saved
        fun find(allPieces: Boolean, member: MappingCheck.Found? = null) {
            val binding = checkedRoot
            val foreground = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
            fun admitted() = member == null || (latestCurrent && copyOwner != null &&
                latestOwner?.generation == copyOwner.generation && latestOwner?.current?.invoke() == true &&
                foreground == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision &&
                lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED)
            if (member != null && (binding == null || member !in found || !admitted())) return
            if (busy || !current) return
            busy = true; status = null; found = emptyList(); checkedRoot = null; reviewing = null
            scope.launch {
                try {
                    val (torrent, metainfo) = readTransfer()
                    val listed = torrent?.let { readFiles() }
                    val dir = torrent?.downloadDirectory
                    val rule = if (member != null) binding?.first
                        else dir?.let { d -> saved.readRoutes(d).firstOrNull() }
                    when {
                        torrent == null -> status = tr("common.no_longer_lists_this_transfer",
                            "{clientLabel} no longer lists this transfer.",
                            clientLabel)
                        rule == null -> status = tr("remote_path_mapping_ui.no_folder_on_this_device_is_set",
                            "No folder on this device is set up for {dir} on {clientLabel}.",
                            dir ?: tr("remote_path_mapping_ui.this_transfers_folder",
                            "this transfer's folder"), clientLabel)
                        else -> when (val check = withContext(Dispatchers.IO) {
                            fun stillMapped() = rule in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                            val changed = MappingCheck.Refused(MappingCheck.Reason.FOLDER_UNAVAILABLE)
                            if (!admitted() || !stillMapped() || (member != null && binding != (rule to dir))) changed else {
                                val result = RemotePathMapper.check(rule.remoteRoot, treeFactory(context, rule.treeUri),
                                    torrent, metainfo, allPieces = allPieces, selected = member, registered = registered, files = listed, current = ::admitted)
                                if (admitted() && stillMapped()) result else changed
                            }
                        }) {
                            is MappingCheck.Verified -> if (admitted()) {
                                if (dir != null) checkedRoot = rule to dir
                                found = check.files
                                whole = member == null && check.others == 0
                                status = if (member != null) tr("remote_path_mapping_ui.checked_every_piece_touching_this_file_find",
                                    "Checked every piece touching this file ({pieces}). Find again to see other files.",
                                    check.pieces)
                                else tr("remote_path_mapping_ui.found_file",
                                    "Found {filesCount} {filesCount, plural, one {file} other {files}}{detail}",
                                    check.files.size, if (allPieces) tr("remote_path_mapping_ui.here_all_pieces_match_the_torrent",
                                    " here. All {pieces} pieces match the torrent.",
                                    check.pieces)
                                else tr("remote_path_mapping_ui.here_pieces_match_the_torrent",
                                    " here; {pieces} pieces match the torrent.{detail}",
                                    check.pieces, if (check.others > 0) tr("remote_path_mapping_ui.not_listed_unfinished_on_or_too_small",
                                        " {others} not listed: unfinished on {clientLabel}, or too small to check without the files " +
                                        "next to them.",
                                        check.others, clientLabel) else "")) }
                            is MappingCheck.Refused -> status = RemotePathMapper.explain(check)
                        }
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel
                } catch (error: Exception) { status = clientFailure(error) }
                busy = false
            }
        }
        OutlinedButton(onClick = { find(false) }, enabled = current && !busy && saved.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.find")) {
            Text(if (busy) tr("common.checking", "Checking…") else tr("remote_path_mapping_ui.find_on_this_device", "Find on this device"))
        }
        if (saved.isNotEmpty()) {
            Text(tr("remote_path_mapping_ui.a_full_check_reads_up_to_128",
                "A full check reads up to 128 MiB from the mapped folder. The provider may download these files."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { find(true) }, enabled = current && !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("remote_path_mapping_ui.check_every_piece",
                    "Check every piece")) }
        }
        status?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$REMOTE_PATHS_TAG.status"),
                style = MaterialTheme.typography.bodySmall)
        }
        if (busy || found.isEmpty()) RemoteFolderCopyPanel(RemoteFolderCopies.owner(clientId, hash), hash, "", emptyList()) { false }
        if (current && !busy && found.isNotEmpty()) key(clientId, hash, found) {
            val binding = checkedRoot
            val selected = reviewing
            val canReview = binding != null && copyOwner != null
            if (binding != null && selected != null && copyOwner != null && selected in found) {
                val (rule, directory) = binding
                MappedMediaReview(selected, copyOwner, { reviewing = null }) { ranges, allowed ->
                    fun access() = allowed() && rule in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                    val tree = treeFactory(context, rule.treeUri)
                    if (ranges) RemotePathMapper.inspectionRanges(rule, directory, tree, selected, ::access)
                    else RemotePathMapper.inspectionSnapshot(rule, directory, tree, selected, ::access)
                }
            }
            var handingOff by remember { mutableStateOf<RemoteHandoffFile?>(null) }
            handingOff?.let { RemoteFileHandoffDialog(it,
                binding?.first?.treeUri?.let(::serverRouteLabel)
                    ?: tr("remote_path_mapping_ui.your_folder_for", "your folder for {clientLabel}", clientLabel)) { handingOff = null } }
            val privacyScope = copyOwner?.privacyScope
            val handOff: ((MappingCheck.Found) -> Unit)? = if (binding == null || privacyScope == null) null else ({ file ->
                val rule = binding.first
                val app = context.applicationContext
                val bytes = file.checkedBytes
                val size = file.node.size
                if (bytes != null && size != null) handingOff = RemoteHandoffFile(file.path, size, file.payloadSha256, privacyScope,
                    // The saved folder is the authority. Removing it ends every open reader.
                    { rule in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty() },
                    file.unproven) { live -> bytes(treeFactory(app, rule.treeUri), live) }
            })
            if (binding != null && privacyScope != null) MappedSidecarChecks(found, {
                latestCurrent && binding.first in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
            }) { file, live -> file.checkedBytes?.invoke(treeFactory(context, binding.first.treeUri), live) }
            if (binding != null && privacyScope != null) RemoteFolderCopyPanel(RemoteFolderCopies.owner(clientId, hash), hash,
                found.first().path.substringBefore('/').ifEmpty { hash }, remember(found) { mappedCopyItems(found, context.applicationContext, binding.first, treeFactory) },
                wholeFrom = clientId.takeIf { whole && found.all { it.checkedBytes != null } }) {
                binding.first in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
            }
            val openScope = rememberCoroutineScope()
            var opening by remember { mutableStateOf(false) }
            MappedFileResults(found, copyOwner, if (canReview && !opening) ({ file -> reviewing = file }) else null,
                if (canReview && !opening && selected == null) ({ file -> find(false, file) }) else null, handOff) { file ->
                if (binding != null && !opening && !busy && file in found) {
                    val foreground = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
                    val (rule, directory) = binding
                    fun allowed() = !busy && reviewing == null && latestCurrent && latestOwner?.generation == copyOwner?.generation &&
                        latestOwner?.current?.invoke() != false && checkedRoot == binding && file in found &&
                        foreground == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision &&
                        lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
                    opening = true
                    openScope.launch {
                        try {
                            val verified = withContext(Dispatchers.IO) {
                                fun mapped() = rule in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                                mapped() && RemotePathMapper.sameNode(rule, directory,
                                    treeFactory(context, rule.treeUri), file, ::mapped)
                            }
                            if (!verified || !allowed()) {
                                found = emptyList()
                                status = tr("remote_path_mapping_ui.could_not_confirm_the_mapped_file_check",
                                    "Could not confirm the mapped file. Check the folder again.")
                            } else {
                                val open = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(file.node.uri), file.node.mime ?: "*/*")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(open)
                            }
                        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel
                        } catch (_: ActivityNotFoundException) {
                            status = tr("remote_path_mapping_ui.no_app_on_this_device_opens",
                                "No app on this device opens {substringAfterLast}.",
                                file.path.substringAfterLast('/'))
                        } catch (_: Exception) {
                            found = emptyList()
                            status = tr("remote_path_mapping_ui.access_to_the_folder_changed_check_it",
                                "Access to the folder changed. Check it again.")
                        } finally { opening = false }
                    }
                }
            }
        }

        FileAccessEditor(clientId, clientLabel, current, access, store, treeFactory, clock, folderPicker, tr("common.this_transfer",
            "this transfer"),
            suggestRoot = { readTransfer().first?.downloadDirectory },
            proofs = {
                val (torrent, metainfo) = readTransfer()
                if (torrent == null) FileProofs.None(tr("common.no_longer_lists_this_transfer",
                    "{clientLabel} no longer lists this transfer.",
                    clientLabel))
                else FileProofs.Some(FileProof(torrent, metainfo, readFiles(), registered))
            },
            changed = { found = emptyList() }, login = { savedLogin(context, clientId) }) { rule, proof, check ->
            checkedRoot = proof.torrent.downloadDirectory?.let { rule to it }
            found = check.files; whole = check.others == 0
        }
    }
}

/** Off main. A server whose password is kept here is signed in to first. */
internal fun mappedTree(context: Context, uri: String): MappedTree {
    KeptServerSignIns.resume(context, uri)
    return when {
        SftpReadRoutes.isSftp(uri) -> SftpReadRoutes.tree(uri)
        WebDavReadRoutes.isWebDav(uri) -> WebDavReadRoutes.tree(uri)
        WebFolderReadRoutes.isWebFolder(uri) -> WebFolderReadRoutes.tree(uri)
        else -> SafMappedTree(context, Uri.parse(uri))
    }
}

/** The found files whose bytes can be checked while they are read, without the transfer's own top folder. */
internal fun mappedCopyItems(found: List<MappingCheck.Found>, app: Context, rule: RemotePathRule,
                      trees: (Context, String) -> MappedTree): List<RemoteFolderCopies.Item> {
    val top = found.first().path.substringBefore('/') + "/"
    val nested = found.all { it.path.startsWith(top) }
    return found.mapNotNull { file ->
        val size = file.node.size ?: return@mapNotNull null
        val bytes = file.checkedBytes ?: return@mapNotNull null
        RemoteFolderCopies.Item(if (nested) file.path.removePrefix(top) else file.path, size, file.unproven) { live ->
            bytes(trees(app, rule.treeUri), live) }
    }
}

private const val MAX_LISTED = 20

@Composable
internal fun MappedFileResults(files: List<MappingCheck.Found>, copyOwner: DetailCopyOwner? = null,
                               inspect: ((MappingCheck.Found) -> Unit)? = null,
                               checkMember: ((MappingCheck.Found) -> Unit)? = null,
                               handOff: ((MappingCheck.Found) -> Unit)? = null,
                               open: (MappingCheck.Found) -> Unit) {
    var query by remember(files) { mutableStateOf("") }
    var start by remember(files, query) { mutableStateOf(0) }
    if (copyOwner != null && query.isEmpty()) MappedChecksumTools(files, copyOwner)
    if (files.size > 1) ClearableTransferSearchField(query, { query = it.take(256) },
        tr("remote_path_mapping_ui.search_mapped_files", "Search mapped files"), semanticTag = "$REMOTE_PATHS_TAG.search")
    val matches = rememberMatchingFileIndices(files, query) { it.path }
    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (matches == null) {
        Text(tr("remote_path_mapping_ui.searching_mapped_files", "Searching mapped files…"), modifier = feedback)
        return
    }
    if (matches.isEmpty()) {
        Text(tr("remote_path_mapping_ui.no_mapped_files_match_this_search", "No mapped files match this search."), modifier = feedback)
        return
    }
    val end = minOf(start + MAX_LISTED, matches.size)
    if (matches.size > MAX_LISTED || query.isNotBlank()) {
        Text(tr("remote_path_mapping_ui.showing_of_mapped_files",
            "Showing {start}–{end} of {matchesCount} mapped files",
            start + 1, end, matches.size), modifier = feedback)
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (start > 0) OutlinedButton(modifier = button, onClick = { start = maxOf(0, start - MAX_LISTED) }) {
        Text(tr("remote_path_mapping_ui.previous_mapped_files", "Previous mapped files"))
    }
    for (index in matches.subList(start, end)) {
        val file = files[index]
        key(index) {
            // Only a document on this device can be passed on as it is. Server files go through checked bytes.
            if (!isServerRoute(file.node.uri)) OutlinedButton(onClick = { open(file) }, modifier = button.testTag("$REMOTE_PATHS_TAG.open")) {
                Text(tr("remote_path_mapping_ui.open", "Open {path}", file.path))
            }
            if (handOff != null && file.checkedBytes != null) {
                OutlinedButton(onClick = { handOff(file) }, modifier = button.testTag("$REMOTE_PATHS_TAG.handoff")) {
                    Text((if (file.unproven > 0) tr("remote_path_mapping_ui.open_share_or_save", "Open, share or save · ") else tr("remote_path_mapping_ui.open_share_or_save_checked_bytes",
                        "Open, share or save checked bytes · ")) + file.path)
                }
            }
            if (file.unproven > 0) Text(tr("remote_path_mapping_ui.at_the_ends_of_this_file_cannot",
                "{unproven} at the ends of this file cannot be checked: those pieces are shared with files the client doesn't have. " +
                "The rest is checked as it is read.",
                Units.bytes(file.unproven)), style = MaterialTheme.typography.bodySmall)
            if (file.unproven == 0L && file.payloadSha256 == null && checkMember != null && (file.node.size ?: 0L) in 1L..RemotePathMapper.MAX_SAMPLE_BYTES) {
                Text(tr("remote_path_mapping_ui.checks_up_to_128_mib_including_shared",
                    "Checks up to 128 MiB including shared pieces in adjacent files. The provider may download data."),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { checkMember(file) }, modifier = button) { Text(tr("remote_path_mapping_ui.verify_all_bytes_of",
                    "Verify all bytes of {path}",
                    file.path)) }
            }
            if (inspect != null && file.pieceRanges != null) {
                OutlinedButton(modifier = button, onClick = { inspect(file) }) {
                    Text(tr("remote_path_mapping_ui.review_media_by_piece", "Review media by piece · {path}", file.path))
                }
            }
            file.payloadSha256?.let { digest ->
                Text(tr("remote_path_mapping_ui.sha_256_of_checked_bytes",
                    "SHA-256 of {nodeCount} checked bytes · {digest}",
                    file.node.size, digest), style = MaterialTheme.typography.bodySmall)
                CopyDetailValue(copyOwner, tr("common.copy_sha_256_for", "Copy SHA-256 for {path}", file.path), digest)
                if (inspect != null && (file.mediaEligible() || file.textEligible() || file.pictureEligible())) {
                    OutlinedButton(modifier = button, onClick = { inspect(file) }) {
                        Text(when {
                            file.textEligible() -> tr("remote_path_mapping_ui.review_text", "Review text · {path}", file.path)
                            file.pictureEligible() -> tr("remote_path_mapping_ui.show_picture", "Show picture · {path}", file.path)
                            else -> tr("remote_path_mapping_ui.review_media", "Review media · {path}", file.path)
                        })
                    }
                }
            }
        }
    }
    if (end < matches.size) OutlinedButton(modifier = button, onClick = { start = end }) {
        Text(tr("remote_path_mapping_ui.more_mapped_files", "More mapped files"))
    }
}

@Composable
private fun MappedChecksumTools(files: List<MappingCheck.Found>, owner: DetailCopyOwner) {
    val rows = remember(files) { MappedChecksums.rows(files) } ?: return
    if (files.size == 1) {
        PayloadChecksumTools(rows, owner, tr("remote_path_mapping_ui.this_mapped_file", "this mapped file"),
            tr("remote_path_mapping_ui.only_this_file_is_included_verify_it",
                "Only this file is included. Verify it again if it may have changed."))
    } else PayloadChecksumTools(rows, owner, tr("remote_path_mapping_ui.all_mapped_files", "all {filesCount} mapped files", files.size),
        tr("remote_path_mapping_ui.uses_the_last_full_check_across_all",
            "Uses the last full check across all pages. Run another full check if the files may have changed."))
}

@Composable
internal fun PayloadChecksumTools(files: List<LocalChecksumComparison.Row>, owner: DetailCopyOwner,
                                  scope: String, note: String) {
    val review = remember(files) { PayloadChecksums.review(files) } ?: return
    val manifest = review.text
    val foreground = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
    key(owner.generation, foreground, manifest) {
        var expanded by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { if (owner.current()) expanded = !expanded },
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (expanded) tr("remote_path_mapping_ui.hide_checksums", "Hide checksums") else tr("common.compare_or_copy_checksums_for",
                "Compare or copy checksums for {scope}",
                scope))
        }
        if (expanded) {
            Text(note)
            CopyDetailValue(owner, tr("common.copy_sha256sums_for", "Copy SHA256SUMS for {scope}", scope), manifest)
            var input by remember { mutableStateOf("") }
            OutlinedTextField(input, { input = it.take(PayloadChecksums.LIMIT + 1) },
                maxLines = 6, label = { Text(tr("remote_path_mapping_ui.paste_sha256sums_with_exact_relative_paths",
                    "Paste SHA256SUMS with exact relative paths")) })
            val report = remember(input, review) { review.compare(input) }
            report.forEachIndexed { index, line ->
                Text(line, modifier = if (index == 0) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier)
            }
        }
    }
}
