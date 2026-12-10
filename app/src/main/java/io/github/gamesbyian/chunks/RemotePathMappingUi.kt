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
import io.github.gamesbyian.chunks.media.ui.ReviewedMediaTechnicalDetails
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 * Chunks metadata; no sign-in, passkey or torrent is stored. The client's identity is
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
    storeFactory: (Context) -> RemotePathRuleStore = ::RemotePathRuleStore,
    treeFactory: (Context, String) -> MappedTree = { c, uri -> SafMappedTree(c, Uri.parse(uri)) },
    clock: () -> Long = System::currentTimeMillis,
    folderPicker: RemotePathFolderPicker = key(hash, clientId) { rememberRemotePathFolderPicker() },
    copyOwner: DetailCopyOwner? = null
) {
    val context = LocalContext.current
    val store = remember(context) { storeFactory(context) }
    val scope = rememberCoroutineScope()
    var rules by remember(clientId) { mutableStateOf<RemotePathRuleStore.Read?>(null) }
    var generation by remember(clientId) { mutableStateOf(0) }
    var busy by remember(hash, clientId) { mutableStateOf(false) }
    var status by remember(hash, clientId) { mutableStateOf<String?>(null) }
    var found by remember(hash, clientId) { mutableStateOf<List<MappingCheck.Found>>(emptyList()) }
    val currentOwner by rememberUpdatedState(copyOwner?.takeIf { current })
    val ownerId = currentOwner?.generation
    var mediaReview by remember(hash, clientId, client, ownerId) { mutableStateOf<MappedMediaReview?>(null) }
    var selectedMedia by remember(hash, clientId, client, ownerId) { mutableStateOf<MappingCheck.Found?>(null) }
    val draft = folderPicker.draft
    LaunchedEffect(clientId, generation) { rules = withContext(Dispatchers.IO) { store.read(clientId) } }

    /** One exact read of this transfer and its torrent from the client; the check itself runs on IO too. */
    suspend fun readTransfer(): Pair<ClientTorrent?, ByteArray?> = withContext(Dispatchers.IO) {
        client.torrent(hash) to metainfo(hash)
    }

    fun clientFailure(error: Exception) = "$clientLabel could not be read: ${RemoteProtocolConnect.explain(error)}"

    Column(Modifier.fillMaxWidth().testTag(REMOTE_PATHS_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Files on this device", style = MaterialTheme.typography.titleSmall)
        val saved = (rules as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
        OutlinedButton(onClick = {
            busy = true; status = null; found = emptyList()
            mediaReview = null; selectedMedia = null
            scope.launch {
                try {
                    val (torrent, metainfo) = readTransfer()
                    val dir = torrent?.downloadDirectory
                    val rule = dir?.let { d -> saved.firstOrNull { RemotePaths.below(it.remoteRoot, d) != null } }
                    when {
                        torrent == null -> status = "$clientLabel no longer lists this transfer."
                        rule == null -> status = "No folder on this device is set up for ${dir ?: "this transfer's folder"} on $clientLabel."
                        else -> {
                            val (tree, check) = withContext(Dispatchers.IO) {
                                val tree = treeFactory(context, rule.treeUri)
                                tree to RemotePathMapper.check(rule.remoteRoot, tree, torrent, metainfo)
                            }
                            when (check) {
                                is MappingCheck.Verified -> {
                                    found = check.files
                                    status = "Found ${check.files.size} " + (if (check.files.size == 1) "file" else "files") +
                                        " here; ${check.pieces} pieces match the torrent."
                                    if (metainfo != null && ownerId != null && currentOwner?.generation == ownerId &&
                                        currentOwner?.current() == true)
                                        mediaReview = MappedMediaReview(rule, tree, metainfo, check)
                                }
                                is MappingCheck.Refused -> status = RemotePathMapper.explain(check)
                            }
                        }
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel
                } catch (error: Exception) { status = clientFailure(error) }
                busy = false
            }
        }, enabled = current && !busy && saved.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.find")) {
            Text(if (busy) "Checking…" else "Find on this device")
        }
        status?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$REMOTE_PATHS_TAG.status"),
                style = MaterialTheme.typography.bodySmall)
        }
        found.take(MAX_LISTED).forEach { file ->
            OutlinedButton(onClick = {
                val open = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(file.node.uri), file.node.mime ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                try { context.startActivity(open) } catch (_: ActivityNotFoundException) {
                    status = "No app on this device opens ${file.path.substringAfterLast('/')}."
                }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.open")) {
                Text("Open ${file.path}")
            }
            val review = mediaReview?.takeIf { file in it.mapping.files }
            if (review != null && ownerId != null &&
                file.path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in LocalCompletedMediaFiles.INSPECTABLE) {
                val selected = selectedMedia == file
                OutlinedButton(onClick = { selectedMedia = file.takeUnless { selected } },
                    enabled = currentOwner?.current() == true && !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (selected) "Close media details" else "Media details for ${file.path}")
                }
                if (selected) key(review, file) {
                    fun selectionCurrent() = mediaReview === review && selectedMedia == file &&
                        currentOwner?.generation == ownerId && currentOwner?.current() == true

                    fun grantCurrent() = AndroidTreeReadGrants.hasRead(context, Uri.parse(review.rule.treeUri)) &&
                        (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules?.contains(review.rule) == true

                    var grantReady by remember { mutableStateOf(false) }
                    LaunchedEffect(review, file) {
                        while (selectionCurrent()) {
                            if (!withContext(Dispatchers.IO) { grantCurrent() }) {
                                mediaReview = null
                                selectedMedia = null
                                status = "The folder can no longer be read. Find the file again to inspect its media details."
                                break
                            }
                            grantReady = true
                            delay(1_000)
                        }
                    }
                    if (grantReady && selectionCurrent()) {
                        val reportOwner = DetailCopyOwner(ownerId to file) { selectionCurrent() && grantCurrent() }
                        ReviewedMediaTechnicalDetails(file.path, copyOwner = reportOwner, readAllowed = ::selectionCurrent,
                            readerDescription = "Checks up to 16 MiB of torrent pieces to read this file’s headers. " +
                                "The chosen folder provider may use network data.",
                            inspect = { allowed -> RemotePathMapper.inspectMedia(hash, review.metainfo, review.tree,
                                review.mapping, file) { allowed() && grantCurrent() } })
                    }
                }
            }
        }
        if (found.size > MAX_LISTED) Text("And ${found.size - MAX_LISTED} more files.", style = MaterialTheme.typography.bodySmall)

        if (rules is RemotePathRuleStore.Read.Unreadable) {
            Text("Saved folders for $clientLabel could not be read, so none is used.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                scope.launch { withContext(Dispatchers.IO) { store.remove(clientId, "") }; generation++ }
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear saved folders") }
        }
        saved.forEach { rule ->
            Text("$clientLabel's ${rule.remoteRoot} is a folder on this device, checked with ${rule.proof.pieces} pieces.",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                mediaReview = null; selectedMedia = null
                scope.launch {
                    withContext(Dispatchers.IO) {
                        store.remove(clientId, rule.remoteRoot)
                        AndroidTreeReadGrants.releaseUnused(context, Uri.parse(rule.treeUri))
                    }
                    found = emptyList(); status = "${rule.remoteRoot} is no longer mapped."; generation++
                }
            }, modifier = Modifier.heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.remove")) { Text("Remove ${rule.remoteRoot}") }
        }

        if (!draft.expanded) OutlinedButton(onClick = {
            draft.expanded = true
            scope.launch {
                try { readTransfer().first?.downloadDirectory?.let { if (draft.remoteRoot.isEmpty()) draft.remoteRoot = it } }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) { }
            }
        }, enabled = current, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.setup")) {
            Text("Set up a folder on this device…")
        } else {
            Text("If $clientLabel's files are also reachable here, for example through a shared folder, Chunks can find them. " +
                "Names are matched exactly, and the folder is only saved after this transfer's pieces match.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(draft.remoteRoot, { draft.remoteRoot = it }, label = { Text("Folder on $clientLabel") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.root"))
            OutlinedButton(onClick = folderPicker.choose, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.choose")) {
                Text(if (draft.tree == null) "Choose the same folder on this device" else "Folder chosen; choose another")
            }
            OutlinedButton(onClick = {
                val tree = draft.tree ?: return@OutlinedButton
                val root = RemotePaths.normalRoot(draft.remoteRoot.trim())
                if (root == null) { status = RemotePathMapper.explain(MappingCheck.Refused(MappingCheck.Reason.BAD_ROOT)); return@OutlinedButton }
                if (saved.any { RemotePaths.overlaps(it.remoteRoot, root) }) {
                    status = "$root overlaps a folder already set up. Remove that one first."; return@OutlinedButton
                }
                busy = true; status = null
                scope.launch {
                    try {
                        val (torrent, metainfo) = readTransfer()
                        status = if (torrent == null) "$clientLabel no longer lists this transfer." else {
                            val (check, stored) = withContext(Dispatchers.IO) {
                                AndroidTreeReadGrants.whileUsing(context, tree) {
                                    val result = RemotePathMapper.check(root, treeFactory(context, tree.toString()), torrent, metainfo)
                                    val stored = if (result is MappingCheck.Verified) {
                                        store.add(clientId, RemotePathRule(root, tree.toString(),
                                            RemotePathRule.Proof(hash.lowercase(), result.pieces, result.files.size, clock())))
                                    } else false
                                    result to stored
                                }
                            }
                            when (check) {
                                is MappingCheck.Verified -> {
                                    if (stored) {
                                        draft.expanded = false; found = check.files; generation++
                                        "Saved. $root on $clientLabel is this folder; ${check.pieces} pieces match."
                                    } else {
                                        "The pieces matched, but the folder could not be saved."
                                    }
                                }
                                is MappingCheck.Refused -> "Not saved. " + RemotePathMapper.explain(check)
                            }
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel
                    } catch (error: Exception) { status = "Not saved. " + clientFailure(error) }
                    busy = false
                }
            }, enabled = current && !busy && draft.tree != null && draft.remoteRoot.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.test")) {
                Text("Test with this transfer and save")
            }
            TextButton(onClick = { draft.expanded = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

private const val MAX_LISTED = 20

private class MappedMediaReview(val rule: RemotePathRule, val tree: MappedTree, val metainfo: ByteArray,
                                val mapping: MappingCheck.Verified)
