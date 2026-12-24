package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A folder chosen with the Android folder picker, read through its documents provider. */
internal class SafMappedTree(private val context: Context, private val tree: Uri) : MappedTree {
    private val resolver get() = context.contentResolver

    override fun root(): MappedTree.Node? = root(requireReportedId = true)

    fun root(requireReportedId: Boolean): MappedTree.Node? = provider {
        if (!AndroidTreeReadGrants.hasRead(context, tree)) return@provider null
        val id = DocumentsContract.getTreeDocumentId(tree)
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        resolver.query(uri, COLUMNS, null as android.os.Bundle?, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val reportedId = c.getString(0)
            if (requireReportedId && reportedId != id) return@use null
            val root = node(reportedId ?: id, c)
            if (requireReportedId && c.moveToNext()) null else root
        }
    }

    /** Limits provider rows examined, including malformed rows lacking a document ID. */
    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing = provider {
        require(rowLimit > 0)
        checkActive()
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder.id), COLUMNS, null as android.os.Bundle?, null)?.use { c ->
            val nodes = ArrayList<MappedTree.Node>()
            var examined = 0
            while (c.moveToNext()) {
                checkActive()
                if (examined == rowLimit) return@use MappedTree.Listing(nodes, examined, truncated = true)
                examined++
                c.getString(0)?.let { nodes.add(node(it, c)) }
            }
            MappedTree.Listing(nodes, examined, truncated = c.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
        } ?: throw IOException("This folder could not be listed")
    }

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream = provider {
        val asset = resolver.openAssetFileDescriptor(Uri.parse(file.uri), "r")
            ?: throw FileNotFoundException("not readable")
        try {
            val declared = asset.declaredLength
            if (declared >= 0 && (offset > declared || length > declared - offset))
                throw IOException("The document range is unavailable")
            val start = Math.addExact(asset.startOffset, offset)
            val stream = ParcelFileDescriptor.AutoCloseInputStream(asset.parcelFileDescriptor)
            if (start != 0L) {
                try {
                    stream.channel.position(start)
                } catch (failure: IOException) {
                    if (asset.startOffset == 0L) throw MappedTree.NonSeekable()
                    throw failure
                }
            }
            // The mapper reads at most length bytes from this positioned descriptor.
            stream
        } catch (failure: Exception) {
            runCatching { asset.close() }
            throw failure
        }
    }

    /** Another app's provider can refuse with any runtime error; each is an unreadable folder, never a crash. */
    private inline fun <T> provider(read: () -> T): T = try { read() }
        catch (error: IllegalArgumentException) { throw IOException("The folder's app refused the read", error) }
        catch (error: UnsupportedOperationException) { throw IOException("The folder's app refused the read", error) }

    private fun node(id: String, c: android.database.Cursor): MappedTree.Node {
        val mime = c.getString(2)
        return MappedTree.Node(id, c.getString(1).orEmpty(), mime == DocumentsContract.Document.MIME_TYPE_DIR,
            if (c.isNull(3)) null else c.getLong(3), DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), mime)
    }

    private companion object {
        val COLUMNS = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
    }
}

/**
 * Saved path rules, per exact remote client. Paths and folder links are device-private
 * Chunks metadata; no password, passkey or torrent is stored. An SFTP rule keeps the server, account name and host key. The client's identity is
 * fingerprinted before it becomes a key.
 */
internal class RemotePathRuleStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    sealed interface Read {
        data class Rules(val rules: List<RemotePathRule>) : Read
        /** A damaged record maps nothing; the person can clear it. */
        object Unreadable : Read
    }

    fun read(clientId: String): Read = synchronized(lock) { decode(prefs.getString(key(clientId), null)) }

    /** Adds [rule] after its proof. Refused when it overlaps a saved root, so two rules never disagree. */
    fun add(clientId: String, rule: RemotePathRule): Boolean = synchronized(lock) {
        if (RemotePaths.normalRoot(rule.remoteRoot) != rule.remoteRoot) return false
        val current = (decode(prefs.getString(key(clientId), null)) as? Read.Rules)?.rules ?: return false
        if (current.size >= MAX_RULES || current.any { RemotePaths.overlaps(it.remoteRoot, rule.remoteRoot) }) return false
        prefs.edit().putString(key(clientId), encode(current + rule)).commit()
    }

    fun remove(clientId: String, remoteRoot: String): Boolean = synchronized(lock) {
        val current = (decode(prefs.getString(key(clientId), null)) as? Read.Rules)?.rules
        val edit = prefs.edit()
        if (current == null) edit.remove(key(clientId)) else edit.putString(key(clientId), encode(current.filter { it.remoteRoot != remoteRoot }))
        edit.commit()
    }

    /** True when any client's rule still uses [treeUri], so its read grant must be kept. */
    fun treeInUse(treeUri: String): Boolean = synchronized(lock) {
        prefs.all.values.any { value -> ((decode(value as? String) as? Read.Rules)?.rules ?: emptyList()).any { it.treeUri == treeUri } }
    }

    private fun key(clientId: String) = "rules_" + MessageDigest.getInstance("SHA-256")
        .digest(clientId.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun encode(rules: List<RemotePathRule>) = JSONArray().apply {
        rules.forEach { r ->
            put(JSONObject().put("root", r.remoteRoot).put("tree", r.treeUri).put("hash", r.proof.infoHash)
                .put("pieces", r.proof.pieces).put("files", r.proof.files).put("at", r.proof.atMillis))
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
                    RemotePathRule.Proof(o.getString("hash"), o.getInt("pieces"), o.getInt("files"), o.getLong("at")))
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
    var pickerPending = false
    var admitPickerResult = false

    fun clear() {
        admitPickerResult = false
        expanded = false
        remoteRoot = ""
        tree = null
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
    var rules by remember(clientId) { mutableStateOf<RemotePathRuleStore.Read?>(null) }
    var generation by remember(clientId) { mutableStateOf(0) }
    var busy by remember(hash, clientId) { mutableStateOf(false) }
    var status by remember(hash, clientId) { mutableStateOf<String?>(null) }
    var found by remember(hash, clientId) { mutableStateOf<List<MappingCheck.Found>>(emptyList()) }
    // Whether [found] is every file of the transfer.
    var whole by remember(hash, clientId) { mutableStateOf(false) }
    var checkedRoot by remember(hash, clientId) { mutableStateOf<Pair<RemotePathRule, String>?>(null) }
    var reviewing by remember(hash, clientId) { mutableStateOf<MappingCheck.Found?>(null) }
    val latestCurrent by rememberUpdatedState(current)
    val latestOwner by rememberUpdatedState(copyOwner)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val draft = folderPicker.draft
    LaunchedEffect(clientId, generation) { rules = withContext(Dispatchers.IO) { store.read(clientId) } }

    /** One exact read of this transfer and its torrent from the client; the check itself runs on IO too. */
    suspend fun readTransfer(): Pair<ClientTorrent?, ByteArray?> = withContext(Dispatchers.IO) {
        val row = transfer(hash)?.takeIf { it.hash.equals(hash, ignoreCase = true) }
        row to if (row != null) metainfo(hash) else null
    }

    /** Null when this client lists no files. A complete transfer is still found under its torrent's names. */
    suspend fun readFiles() = withContext(Dispatchers.IO) {
        try { files(hash) } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) { null }
    }

    fun clientFailure(error: Exception) = "$clientLabel could not be read: ${RemoteProtocolConnect.explain(error)}"

    Column(Modifier.fillMaxWidth().testTag(REMOTE_PATHS_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Files on this device", style = MaterialTheme.typography.titleSmall)
        val saved = (rules as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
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
                    val rule = dir?.let { d -> saved.firstOrNull { RemotePaths.below(it.remoteRoot, d) != null } }
                    when {
                        torrent == null -> status = "$clientLabel no longer lists this transfer."
                        rule == null -> status = "No folder on this device is set up for ${dir ?: "this transfer's folder"} on $clientLabel."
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
                                status = if (member != null) "Checked every piece touching this file (${check.pieces}). Find again to see other files."
                                else "Found ${check.files.size} " +
                                (if (check.files.size == 1) "file" else "files") +
                                if (allPieces) " here. All ${check.pieces} pieces match the torrent."
                                else " here; ${check.pieces} pieces match the torrent." +
                                    if (check.others > 0) " ${check.others} not listed: unfinished on $clientLabel, or too small to check without the files next to them." else "" }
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
            Text(if (busy) "Checking…" else "Find on this device")
        }
        if (saved.isNotEmpty()) {
            Text("A full check reads up to 128 MiB from the mapped folder. The provider may download these files.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { find(true) }, enabled = current && !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Check every piece") }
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
                binding?.first?.treeUri?.let { SftpReadRoutes.place(it)?.label ?: WebDavReadRoutes.label(it) }
                    ?: "your folder for $clientLabel") { handingOff = null } }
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
                                status = "Could not confirm the mapped file. Check the folder again."
                            } else {
                                val open = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(file.node.uri), file.node.mime ?: "*/*")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(open)
                            }
                        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel
                        } catch (_: ActivityNotFoundException) {
                            status = "No app on this device opens ${file.path.substringAfterLast('/')}."
                        } catch (_: Exception) {
                            found = emptyList()
                            status = "Access to the folder changed. Check it again."
                        } finally { opening = false }
                    }
                }
            }
        }

        if (rules is RemotePathRuleStore.Read.Unreadable) {
            Text("Saved folders for $clientLabel could not be read, so none is used.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                scope.launch { withContext(Dispatchers.IO) { store.remove(clientId, "") }; generation++ }
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear saved folders") }
        }
        saved.forEach { rule ->
            val sftp = SftpReadRoutes.place(rule.treeUri)
            val webDav = WebDavReadRoutes.label(rule.treeUri)
            Text(when {
                sftp != null -> "$clientLabel's ${rule.remoteRoot} is read over SFTP from ${sftp.label}, checked with ${rule.proof.pieces} pieces."
                webDav != null -> "$clientLabel's ${rule.remoteRoot} is read over WebDAV from $webDav, checked with ${rule.proof.pieces} pieces."
                else -> "$clientLabel's ${rule.remoteRoot} is a folder on this device, checked with ${rule.proof.pieces} pieces."
            }, style = MaterialTheme.typography.bodySmall)
            if (sftp != null) SftpReadSignIn(rule.treeUri, sftp, enabled = current && !busy)
            if (webDav != null) WebDavReadSignIn(rule.treeUri, enabled = current && !busy)
            TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        store.remove(clientId, rule.remoteRoot)
                        if (!isServerRoute(rule.treeUri)) AndroidTreeReadGrants.releaseUnused(context, Uri.parse(rule.treeUri))
                        else if (!store.treeInUse(rule.treeUri)) signOutServerRoute(rule.treeUri)
                    }
                    found = emptyList(); status = "${rule.remoteRoot} is no longer mapped."; generation++
                }
            }, modifier = Modifier.heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.remove")) { Text("Remove ${rule.remoteRoot}") }
        }

        fun testAndSave(tree: String) {
            val root = RemotePaths.normalRoot(draft.remoteRoot.trim())
            // A server setup signs in first; a setup that cannot be tested must not keep that sign-in.
            fun abandon() { if (isServerRoute(tree) && saved.none { it.treeUri == tree }) signOutServerRoute(tree) }
            if (busy) return abandon()
            if (root == null) { status = RemotePathMapper.explain(MappingCheck.Refused(MappingCheck.Reason.BAD_ROOT)); return abandon() }
            if (saved.any { RemotePaths.overlaps(it.remoteRoot, root) }) {
                status = "$root overlaps a folder already set up. Remove that one first."; return abandon()
            }
            busy = true; status = null
            scope.launch {
                try {
                    val (torrent, metainfo) = readTransfer()
                    status = if (torrent == null) "$clientLabel no longer lists this transfer." else {
                        suspend fun test(): Pair<MappingCheck, RemotePathRule?> {
                            val result = RemotePathMapper.check(root, treeFactory(context, tree), torrent, metainfo, registered = registered, files = readFiles())
                            return result to if (result is MappingCheck.Verified) RemotePathRule(root, tree,
                                RemotePathRule.Proof(hash.lowercase(), result.pieces, result.files.size, clock()))
                                .takeIf { store.add(clientId, it) } else null
                        }
                        val (check, stored) = withContext(Dispatchers.IO) {
                            if (isServerRoute(tree)) test()
                            else AndroidTreeReadGrants.whileUsing(context, Uri.parse(tree)) { test() }
                        }
                        when (check) {
                            is MappingCheck.Verified -> if (stored != null) {
                                checkedRoot = torrent.downloadDirectory?.let { stored to it }
                                draft.expanded = false; found = check.files; whole = check.others == 0; generation++
                                "Saved. $root on $clientLabel is this folder; ${check.pieces} pieces match."
                            } else "The pieces matched, but the folder could not be saved."
                            is MappingCheck.Refused -> "Not saved. " + RemotePathMapper.explain(check)
                        }
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel
                } catch (error: Exception) { status = "Not saved. " + clientFailure(error) }
                if (isServerRoute(tree)) withContext(Dispatchers.IO) {
                    if (!store.treeInUse(tree)) signOutServerRoute(tree)
                }
                busy = false
            }
        }

        if (!draft.expanded) OutlinedButton(onClick = {
            draft.expanded = true
            scope.launch {
                try { readTransfer().first?.downloadDirectory?.let { if (draft.remoteRoot.isEmpty()) draft.remoteRoot = it } }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) { }
            }
        }, enabled = current, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.setup")) {
            Text("Set up a folder, SFTP or WebDAV…")
        } else {
            Text("If $clientLabel's files are also reachable here, through a shared folder, SFTP or WebDAV, Chunks can find them. " +
                "Names are matched exactly, and the folder is only saved after this transfer's pieces match.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(draft.remoteRoot, { draft.remoteRoot = it }, label = { Text("Folder on $clientLabel") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.root"))
            Text("Folder on this device", style = MaterialTheme.typography.titleSmall)
            OutlinedButton(onClick = folderPicker.choose, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.choose")) {
                Text(if (draft.tree == null) "Choose the same folder on this device" else "Folder chosen; choose another")
            }
            OutlinedButton(onClick = { draft.tree?.let { testAndSave(it.toString()) } },
                enabled = current && !busy && draft.tree != null && draft.remoteRoot.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.test")) {
                Text("Test with this transfer and save")
            }
            SftpReadSetup(draft.remoteRoot, enabled = current && !busy) { testAndSave(it) }
            WebDavReadSetup(enabled = current && !busy && draft.remoteRoot.isNotBlank()) { testAndSave(it) }
            TextButton(onClick = { draft.expanded = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

internal fun mappedTree(context: Context, uri: String): MappedTree = when {
    SftpReadRoutes.isSftp(uri) -> SftpReadRoutes.tree(uri)
    WebDavReadRoutes.isWebDav(uri) -> WebDavReadRoutes.tree(uri)
    else -> SafMappedTree(context, Uri.parse(uri))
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
    val paths = remember(files) { files.map { it.path } }
    if (copyOwner != null && query.isEmpty()) MappedChecksumTools(files, copyOwner)
    if (files.size > 1) ClearableTransferSearchField(query, { query = it.take(256) },
        "Search mapped files", semanticTag = "$REMOTE_PATHS_TAG.search")
    val matches = rememberMatchingFileIndices(paths, query)
    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (matches == null) {
        Text("Searching mapped files…", modifier = feedback)
        return
    }
    if (matches.isEmpty()) {
        Text("No mapped files match this search.", modifier = feedback)
        return
    }
    val end = minOf(start + MAX_LISTED, matches.size)
    if (matches.size > MAX_LISTED || query.isNotBlank()) {
        Text("Showing ${start + 1}–$end of ${matches.size} mapped files", modifier = feedback)
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (start > 0) OutlinedButton(modifier = button, onClick = { start = maxOf(0, start - MAX_LISTED) }) {
        Text("Previous mapped files")
    }
    for (index in matches.subList(start, end)) {
        val file = files[index]
        key(index) {
            // Only a document on this device can be passed on as it is. Server files go through checked bytes.
            if (!isServerRoute(file.node.uri)) OutlinedButton(onClick = { open(file) }, modifier = button.testTag("$REMOTE_PATHS_TAG.open")) {
                Text("Open ${file.path}")
            }
            if (handOff != null && file.checkedBytes != null) {
                OutlinedButton(onClick = { handOff(file) }, modifier = button.testTag("$REMOTE_PATHS_TAG.handoff")) {
                    Text((if (file.unproven > 0) "Open, share or save · " else "Open, share or save checked bytes · ") + file.path)
                }
            }
            if (file.unproven > 0) Text("${Units.bytes(file.unproven)} at the ends of this file cannot be checked: those pieces are " +
                "shared with files the client doesn't have. The rest is checked as it is read.", style = MaterialTheme.typography.bodySmall)
            if (file.unproven == 0L && file.payloadSha256 == null && checkMember != null && (file.node.size ?: 0L) in 1L..RemotePathMapper.MAX_SAMPLE_BYTES) {
                Text("Checks up to 128 MiB including shared pieces in adjacent files. The provider may download data.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { checkMember(file) }, modifier = button) { Text("Verify all bytes of ${file.path}") }
            }
            if (inspect != null && file.pieceRanges != null) {
                OutlinedButton(modifier = button, onClick = { inspect(file) }) {
                    Text("Review media by piece · ${file.path}")
                }
            }
            file.payloadSha256?.let { digest ->
                Text("SHA-256 of ${file.node.size} checked bytes · $digest", style = MaterialTheme.typography.bodySmall)
                CopyDetailValue(copyOwner, "Copy SHA-256 for ${file.path}", digest)
                if (inspect != null && (file.mediaEligible() || file.textEligible() || file.pictureEligible())) {
                    OutlinedButton(modifier = button, onClick = { inspect(file) }) {
                        Text(when {
                            file.textEligible() -> "Review text · ${file.path}"
                            file.pictureEligible() -> "Show picture · ${file.path}"
                            else -> "Review media · ${file.path}"
                        })
                    }
                }
            }
        }
    }
    if (end < matches.size) OutlinedButton(modifier = button, onClick = { start = end }) {
        Text("More mapped files")
    }
}

@Composable
private fun MappedChecksumTools(files: List<MappingCheck.Found>, owner: DetailCopyOwner) {
    val rows = remember(files) { MappedChecksums.rows(files) } ?: return
    if (files.size == 1) {
        PayloadChecksumTools(rows, owner, "this mapped file",
            "Only this file is included. Verify it again if it may have changed.")
    } else PayloadChecksumTools(rows, owner, "all ${files.size} mapped files",
        "Uses the last full check across all pages. Run another full check if the files may have changed.")
}

@Composable
internal fun PayloadChecksumTools(files: List<LocalChecksumComparison.Row>, owner: DetailCopyOwner,
                                  scope: String, note: String) {
    val manifest = remember(files) { PayloadChecksums.export(files) } ?: return
    val foreground = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
    key(owner.generation, foreground, manifest) {
        var expanded by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { if (owner.current()) expanded = !expanded },
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (expanded) "Hide checksums" else "Compare or copy checksums for $scope")
        }
        if (expanded) {
            Text(note)
            CopyDetailValue(owner, "Copy SHA256SUMS for $scope", manifest)
            var input by remember { mutableStateOf("") }
            OutlinedTextField(input, { input = it.take(PayloadChecksums.LIMIT + 1) },
                maxLines = 6, label = { Text("Paste SHA256SUMS with exact relative paths") })
            val report = remember(input) { PayloadChecksums.compare(files, input) }
            report.forEachIndexed { index, line ->
                Text(line, modifier = if (index == 0) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier)
            }
        }
    }
}
