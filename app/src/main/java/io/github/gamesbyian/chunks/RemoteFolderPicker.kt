package io.github.gamesbyian.chunks

import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteDirectoryLookup
import io.github.gamesbyian.chunks.rpc.RemoteFolderCreateCapability
import io.github.gamesbyian.chunks.rpc.RemoteFolderCreateOutcome
import io.github.gamesbyian.chunks.rpc.RemoteFolderReadback
import io.github.gamesbyian.chunks.rpc.RuTorrentFileManager
import io.github.gamesbyian.chunks.rpc.RuTorrentDirectoryListing
import io.github.gamesbyian.chunks.rpc.rTorrentAddDestinationProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr

/** A verified-root-bounded trail; never derive a clickable parent from raw server text. */
internal data class RemoteFolderCrumb(val path: String, val label: String)

internal fun remoteFolderBreadcrumbs(root: String?, current: String?): List<RemoteFolderCrumb> {
    if (root == null || current == null ||
        !RuTorrentDirectoryListing.contains(root, current)) return emptyList()
    val result = mutableListOf(RemoteFolderCrumb(root, tr("remote_folder_picker.root", "Root")))
    var walked = root
    val remaining = current.removePrefix(root).trimStart('/')
    if (remaining.isNotEmpty()) for (segment in remaining.split('/')) {
        walked = if (walked == "/") "/" + segment else walked + "/" + segment
        result.add(RemoteFolderCrumb(walked, segment))
    }
    return result
}

/** A newly created child directly beneath / still has / as its parent. */
internal fun remoteFolderReadbackParent(target: String): String =
    target.substringBeforeLast('/', "").ifEmpty { "/" }

/**
 * Switching from verified browsing to manual input should begin at the
 * currently browsed directory. Never overwrite a person's independently
 * typed draft, including when they switch modes several times. An unavailable
 * server leaves the initial/manual draft alone.
 */
internal fun remoteManualEntrySeed(
    draft: String, typedByUser: Boolean, verifiedBrowserFolder: String?
): String = if (!typedByUser && verifiedBrowserFolder != null) verifiedBrowserFolder else draft

/** A plain read-only observation after an uncertain folder write; no success attribution. */
internal fun remoteFolderReadbackMessage(outcome: RemoteFolderReadback): String = when (outcome) {
    RemoteFolderReadback.VERIFIED_DIRECTORY ->
        tr("remote_folder_picker.folder_found_and_confirmed_you_can_select", "Folder found and confirmed. You can select it.")
    RemoteFolderReadback.NOT_PRESENT ->
        tr("remote_folder_picker.the_folder_wasnt_found_chunks_wont_try", "The folder wasn't found. Chunks won't try to create it again.")
    RemoteFolderReadback.INCONSISTENT ->
        tr("remote_folder_picker.chunks_couldnt_confirm_this_is_a_folder",
            "Chunks couldn't confirm this is a folder. It won't try to create it again.")
    RemoteFolderReadback.CANNOT_VERIFY ->
        tr("remote_folder_picker.chunks_couldnt_confirm_this_folder_exists_it",
            "Chunks couldn't confirm this folder exists. It won't try to create it again.")
}

/**
 * Read-only server-backed picker. Opening, moving between folders and cancelling
 * cannot mutate a torrent or the Add draft. _getdir has no trusted mkdir API.
 */
@Composable
internal fun RemoteFolderPicker(
    remote: RTorrentRemote,
    connectionName: String,
    initialFolder: String?,
    onChoose: (String) -> Unit,
    onDismiss: () -> Unit,
    savedDefaultMode: Boolean = false
) {
    var observedRoot by remember(remote) { mutableStateOf<String?>(null) }
    var current by remember(remote) { mutableStateOf<String?>(null) }
    var result by remember(remote) { mutableStateOf<RemoteDirectoryLookup?>(null) }
    var revision by remember(remote) { mutableIntStateOf(0) }
    var manualMode by remember(remote) { mutableStateOf(false) }
    var manualPath by remember(remote) { mutableStateOf(initialFolder.orEmpty()) }
    var manualPathEdited by remember(remote) { mutableStateOf(false) }
    var createCapability by remember(remote) { mutableStateOf<RemoteFolderCreateCapability?>(null) }
    var createCapabilityParent by remember(remote) { mutableStateOf<String?>(null) }
    var showNewFolder by remember(remote) { mutableStateOf(false) }
    var newFolderName by remember(remote) { mutableStateOf("") }
    var creating by remember(remote) { mutableStateOf(false) }
    var reconciling by remember(remote) { mutableStateOf(false) }
    var createStatus by remember(remote) { mutableStateOf<String?>(null) }
    var uncertainPath by remember(remote) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // A capability is valid only for the exact directory currently on screen.
    // Do not momentarily offer root authority after navigating elsewhere.
    val currentPage = (result as? RemoteDirectoryLookup.Ready)?.page
    val visibleCreateCapability = createCapability.takeIf {
        createCapabilityParent == currentPage?.path && currentPage != null
    }
    LaunchedEffect(remote, observedRoot, currentPage?.path) {
        createCapability = null
        createCapabilityParent = null
        val root = observedRoot ?: return@LaunchedEffect
        val parent = currentPage?.path ?: return@LaunchedEffect
        val checked = withContext(Dispatchers.IO) {
            remote.folderCreateCapability(root, parent)
        }
        createCapabilityParent = parent
        createCapability = checked
    }

    LaunchedEffect(remote, current, revision, manualMode) {
        if (manualMode) return@LaunchedEffect
        result = null
        val requested = current.orEmpty()
        val loaded = withContext(Dispatchers.IO) { remote.browseDirectories(requested) }
        if (current == null && loaded is RemoteDirectoryLookup.Ready) {
            observedRoot = loaded.page.path
            val desired = initialFolder?.let(RuTorrentDirectoryListing::canonical)
            val starting = if (desired != null &&
                RuTorrentDirectoryListing.contains(loaded.page.path, desired))
                desired else loaded.page.path
            current = starting
            if (starting == loaded.page.path) result = loaded
        } else {
            result = loaded
        }
    }

    val root = observedRoot
    val parent = currentPage?.path?.substringBeforeLast('/', "").orEmpty().ifBlank { "/" }
    val canGoUp = currentPage != null && root != null &&
        currentPage.path != root && RuTorrentDirectoryListing.contains(root, parent)
    val manualValid = rTorrentAddDestinationProblem(manualPath) == null

    Dialog(onDismissRequest = { if (!creating && !reconciling) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().padding(12.dp), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text((if (savedDefaultMode) tr("remote_folder_picker.default_folder", "Default folder · ") else tr("remote_folder_picker.save_to", "Save to · ")) + connectionName,
                    style = MaterialTheme.typography.titleLarge)
                SelectTextAction()
                if (manualMode) {
                    Text(tr("remote_folder_picker.enter_a_folder_path_chunks_will_check",
                        "Enter a folder path. Chunks will check it when you add the transfer."),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = manualPath,
                        onValueChange = { value ->
                            if (value != manualPath) {
                                manualPath = value
                                manualPathEdited = true
                            }
                        },
                        label = { Text(tr("remote_folder_picker.remote_folder_path", "Remote folder path")) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = false,
                        maxLines = 3
                    )
                } else {
                    val path = currentPage?.path
                    if (path == null) {
                        Text(current ?: tr("remote_folder_picker.checking_remote_folders", "Checking remote folders…"), style = MaterialTheme.typography.bodySmall)
                    } else {
                        val clipboard = rememberInformationClipboard(remote to currentPage, sensitive = true) {
                            !manualMode && !creating && !reconciling && (result as? RemoteDirectoryLookup.Ready)?.page === currentPage
                        }
                        SelectableInformation(clipboard) {
                            Text(path, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { clipboard.copy(path) }, enabled = !creating && !reconciling,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.copy_folder_path", "Copy folder path")) }
                    }
                    val crumbs = remoteFolderBreadcrumbs(root, currentPage?.path)
                    if (crumbs.isNotEmpty()) {
                        // Follow the selected directory so deep paths do not open with
                        // only the root visible. Jump without animation for reduced motion.
                        val breadcrumbScroll = rememberScrollState()
                        LaunchedEffect(crumbs.last().path, breadcrumbScroll.maxValue) {
                            breadcrumbScroll.scrollTo(breadcrumbScroll.maxValue)
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(breadcrumbScroll),
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            crumbs.forEachIndexed { index, crumb ->
                                val last = index == crumbs.lastIndex
                                TextButton(
                                    onClick = {
                                        result = null
                                        current = crumb.path
                                        showNewFolder = false
                                        createStatus = null
                                    },
                                    enabled = !last && !creating && !reconciling,
                                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                                        contentDescription = if (last)
                                            tr("remote_folder_picker.current_folder", "Current folder {crumbLabel}", crumb.label)
                                        else tr("remote_folder_picker.open_breadcrumb", "Open breadcrumb {crumbLabel}", crumb.label)
                                    }
                                ) {
                                    Text((if (index == 0) "" else "› ") + crumb.label)
                                }
                            }
                        }
                    }
                    when (val state = result) {
                        null -> Text(tr("remote_folder_picker.loading_remote_folders", "Loading remote folders…"))
                        is RemoteDirectoryLookup.Unavailable -> {
                            val message = when (state.reason) {
                                RemoteDirectoryLookup.Reason.UNSUPPORTED ->
                                    tr("remote_folder_picker.this_remote_client_doesnt_support_folder_browsing",
                                        "This remote client doesn't support folder browsing in Chunks.")
                                RemoteDirectoryLookup.Reason.AUTHENTICATION ->
                                    tr("remote_folder_picker.the_remote_client_wont_allow_folder_browsing",
                                        "The remote client won't allow folder browsing. Check your access settings.")
                                RemoteDirectoryLookup.Reason.OUTSIDE_SCOPE ->
                                    tr("remote_folder_picker.the_remote_client_opened_a_different_folder",
                                        "The remote client opened a different folder. Nothing was selected.")
                                RemoteDirectoryLookup.Reason.INVALID_RESPONSE ->
                                    tr("remote_folder_picker.the_remote_client_sent_a_folder_list",
                                        "The remote client sent a folder list Chunks couldn't read.")
                                RemoteDirectoryLookup.Reason.CONNECTION ->
                                    tr("remote_folder_picker.cannot_list_remote_folders_right_now", "Cannot list remote folders right now.")
                            }
                            Text(message, color = MaterialTheme.colorScheme.error)
                        }
                        is RemoteDirectoryLookup.Ready -> {
                            if (state.page.folders.isEmpty()) Text(tr("remote_folder_picker.no_subfolders_here", "No subfolders here"))
                        }
                    }
                    LazyColumn(Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (canGoUp) item {
                            TextButton(
                                onClick = {
                                    result = null
                                    current = parent
                                    showNewFolder = false
                                    createStatus = null
                                },
                                enabled = !creating && !reconciling,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text(tr("remote_folder_picker.parent_folder", "↑ Parent folder")) }
                        }
                        items(currentPage?.folders.orEmpty(), key = { it }) { folder ->
                            OutlinedButton(
                                onClick = {
                                    val next = if (currentPage?.path == "/") "/" + folder
                                        else currentPage?.path + "/" + folder
                                    result = null
                                    current = next
                                    showNewFolder = false
                                    createStatus = null
                                },
                                enabled = !creating && !reconciling, shape = MouldedButtonShape("folder.$folder", 12.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .semantics { contentDescription = tr("remote_folder_picker.open_folder", "Open folder {folder}", folder) }
                            ) { Image(painter = painterResource(R.drawable.chunks_ic_folder_yellow),
                                contentDescription = null, modifier = Modifier.size(24.dp))
                            Text(folder, Modifier.weight(1f).padding(horizontal = 10.dp))
                            ChunksGlyph(R.drawable.chunks_glyph_chevron, 18.dp) }
                        }
                    }
                    createStatus?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                    val pendingReadback = uncertainPath
                    if (pendingReadback != null && root != null) {
                        OutlinedButton(
                            onClick = {
                                val target = pendingReadback
                                val parentFolder = remoteFolderReadbackParent(target)
                                val leaf = target.substringAfterLast('/')
                                reconciling = true
                                scope.launch {
                                    try {
                                        val outcome = withContext(Dispatchers.IO) {
                                            remote.observeServerFolder(root, parentFolder, leaf)
                                        }
                                        createStatus = remoteFolderReadbackMessage(outcome)
                                        if (outcome == RemoteFolderReadback.VERIFIED_DIRECTORY) {
                                            uncertainPath = null
                                            result = null
                                            current = target
                                            revision++
                                        }
                                    } finally { reconciling = false }
                                }
                            },
                            enabled = !creating && !reconciling,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .semantics {
                                    contentDescription = tr("remote_folder_picker.check_uncertain_folder_read_only",
                                        "Check uncertain folder, read-only")
                                }
                        ) { Text(if (reconciling) tr("common.checking_folder", "Checking folder…") else tr("remote_folder_picker.check_folder_read_only",
                            "Check folder (read-only)")) }
                    }
                    if (visibleCreateCapability is RemoteFolderCreateCapability.Ready &&
                        currentPage != null) {
                        if (!showNewFolder) TextButton(
                            onClick = {
                                showNewFolder = true
                                newFolderName = ""
                                createStatus = null
                            },
                            enabled = !creating && !reconciling,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text(tr("remote_folder_picker.new_folder", "New folder")) }
                        if (showNewFolder) {
                            Text(tr("remote_folder_picker.create_folder_in", "Create folder in {path}", currentPage.path),
                                style = MaterialTheme.typography.bodySmall)
                            OutlinedTextField(
                                value = newFolderName,
                                onValueChange = { if (!creating) newFolderName = it },
                                label = { Text(tr("common.folder_name", "Folder name")) },
                                enabled = !creating,
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            if (newFolderName.isNotBlank() &&
                                RuTorrentFileManager.validLeaf(newFolderName)) {
                                Text(tr("remote_folder_picker.new_location",
                                    "New location: {trimEnd}/{newFolderName}",
                                    currentPage.path.trimEnd('/'), newFolderName),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            Row(Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ResponsiveActionGroup(maxColumns = 2) { place ->
                                    TextButton(onClick = { showNewFolder = false },
                                        enabled = !creating, modifier = place) { Text(tr("remote_folder_picker.cancel_folder",
                                            "Cancel folder")) }
                                    Button(
                                        onClick = {
                                            val rootForCreate = root
                                            val parentForCreate = currentPage.path
                                            val nameForCreate = newFolderName
                                            if (rootForCreate != null &&
                                                RuTorrentFileManager.validLeaf(nameForCreate) &&
                                                (parentForCreate.trimEnd('/') + "/" + nameForCreate) != uncertainPath) {
                                                creating = true
                                                createStatus = null
                                                scope.launch {
                                                    try {
                                                        val outcome = withContext(Dispatchers.IO) {
                                                            remote.createServerFolder(
                                                                rootForCreate, parentForCreate, nameForCreate)
                                                        }
                                                        when (outcome) {
                                                            is RemoteFolderCreateOutcome.Created -> {
                                                                showNewFolder = false
                                                                result = null
                                                                current = outcome.path
                                                                revision++
                                                                createStatus = tr("remote_folder_picker.folder_created_and_verified",
                                                                    "Folder created and verified.")
                                                                uncertainPath = null
                                                            }
                                                            RemoteFolderCreateOutcome.AlreadyExists ->
                                                                createStatus = tr("remote_folder_picker.that_folder_already_exists_choose_it_from",
                                                                    "That folder already exists. Choose it from the list.")
                                                            RemoteFolderCreateOutcome.Refused ->
                                                                createStatus = tr("remote_folder_picker.the_remote_client_refused_to_create_the",
                                                                    "The remote client refused to create the folder. Nothing was " +
                                                                    "confirmed.")
                                                            RemoteFolderCreateOutcome.Uncertain -> {
                                                                uncertainPath = parentForCreate.trimEnd('/') + "/" + nameForCreate
                                                                showNewFolder = false
                                                                createStatus = tr("remote_folder_picker.chunks_couldnt_confirm_whether_the_folder_was",
                                                                    "Chunks couldn't confirm whether the folder was created. Check " +
                                                                    "the folder list. Chunks won't try again automatically.")
                                                                revision++
                                                            }
                                                        }
                                                    } finally { creating = false }
                                                }
                                            }
                                        },
                                        enabled = !creating && !reconciling &&
                                            RuTorrentFileManager.validLeaf(newFolderName) &&
                                            (currentPage.path.trimEnd('/') + "/" + newFolderName) != uncertainPath,
                                        modifier = place) { Text(if (creating) tr("remote_folder_picker.creating", "Creating…") else tr("remote_folder_picker.create_folder",
                                            "Create folder")) }
                                }
                            }
                        }
                    } else if (currentPage != null && !manualMode) {
                        // #1786: New folder stays discoverable. In an ineligible (or not yet
                        // checked) folder it is a disabled control with its reason attached,
                        // never a hidden feature; creation authority is unchanged.
                        val reason = when (val unavailable = visibleCreateCapability) {
                            is RemoteFolderCreateCapability.Unavailable ->
                                remoteFolderCreateUnavailableText(unavailable.reason)
                            else -> if (observedRoot == null)
                                tr("remote_folder_picker.chunks_needs_to_confirm_the_remote_clients",
                                    "Chunks needs to confirm the remote client's download folder first.")
                            else tr("remote_folder_picker.checking_whether_this_folder_allows_a_new",
                                "Checking whether this folder allows a new folder…")
                        }
                        TextButton(onClick = {}, enabled = false,
                            modifier = Modifier.heightIn(min = 48.dp).testTag(ChunksSemantics.REMOTE_FOLDER_NEW_DISABLED)
                                .semantics { contentDescription = tr("remote_folder_picker.new_folder_unavailable_here",
                                    "New folder, unavailable here. {reason}",
                                    reason) }
                        ) { Text(tr("remote_folder_picker.new_folder", "New folder")) }
                        Text(reason + (if (visibleCreateCapability is RemoteFolderCreateCapability.Unavailable)
                            tr("remote_folder_picker.browsing_and_manual_paths_remain_available",
                                " Browsing and manual paths remain available.") else ""),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (currentPage != null && !manualMode) {
                        // Rename is deliberately not offered: no typed, tenant-safe rename with
                        // independent readback is verified, and live transfers may use the folder.
                        Text(tr("remote_folder_picker.renaming_remote_folders_isnt_available_in_chunks",
                            "Renaming remote folders isn't available in Chunks."),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag(ChunksSemantics.REMOTE_FOLDER_RENAME_UNAVAILABLE))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            if (!manualMode) {
                                manualPath = remoteManualEntrySeed(
                                    manualPath, manualPathEdited, currentPage?.path)
                            }
                            manualMode = !manualMode
                        },
                        enabled = !creating && !reconciling,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text(if (manualMode) tr("remote_folder_picker.browse", "Browse") else tr("remote_folder_picker.enter_path", "Enter path")) }
                    TextButton(onClick = { revision++ },
                        enabled = !manualMode && !creating && !reconciling,
                        modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = tr("remote_folder_picker.refresh_folder_listing_read_only",
                                "Refresh folder listing, read-only") }
                    ) { Text(tr("remote_folder_picker.refresh_folders", "Refresh folders")) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDismiss, enabled = !creating && !reconciling,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text(tr("common.cancel", "Cancel")) }
                    Button(
                        onClick = {
                            if (manualMode) onChoose(manualPath)
                            else currentPage?.path?.let(onChoose)
                        },
                        enabled = !creating && !reconciling &&
                            (if (manualMode) manualValid else currentPage != null),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text(if (savedDefaultMode) tr("remote_folder_picker.set_as_remote_default", "Set as remote default") else if (manualMode) tr("remote_folder_picker.use_this_path",
                        "Use this path") else tr("common.use_this_folder",
                        "Use this folder")) }
                }
            }
        }
    }
}

/** Why New folder is disabled in the current directory; creation stays capability-gated. */
internal fun remoteFolderCreateUnavailableText(reason: RemoteFolderCreateCapability.Reason): String = when (reason) {
    RemoteFolderCreateCapability.Reason.NOT_INSTALLED ->
        tr("remote_folder_picker.this_remote_client_doesnt_support_creating_folders",
            "This remote client doesn't support creating folders through Chunks.")
    RemoteFolderCreateCapability.Reason.ACCESS_DENIED ->
        tr("remote_folder_picker.the_remote_client_wont_allow_chunks_to", "The remote client won't allow Chunks to create folders.")
    RemoteFolderCreateCapability.Reason.ROOT_MISMATCH ->
        tr("remote_folder_picker.chunks_cant_confirm_access_to_this_download", "Chunks can't confirm access to this download folder.")
    RemoteFolderCreateCapability.Reason.INCOMPLETE_PARENT ->
        tr("remote_folder_picker.chunks_cant_confirm_this_folder_is_safe",
            "Chunks can't confirm this folder is safe for creating new folders. Try a folder inside it.")
    RemoteFolderCreateCapability.Reason.CANNOT_VERIFY ->
        tr("remote_folder_picker.chunks_couldnt_confirm_that_this_remote_client",
            "Chunks couldn't confirm that this remote client can create folders.")
}
