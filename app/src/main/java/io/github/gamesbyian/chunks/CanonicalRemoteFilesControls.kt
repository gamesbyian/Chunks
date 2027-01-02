package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/**
 * File reads in the canonical full Details must bind to the same authenticated
 * account and exact v1 job as its already-guarded Remove/Start/Stop. The UI's
 * source witness, privacy and complete main-inventory checks are additional
 * requirements supplied by the caller. This pure preflight grants no RPC.
 */
internal fun canonicalRemoteFilesEligible(
    remote: RTorrentRemote,
    transfer: RemoteTransfer,
    aliasScope: String,
    snapshotStale: Boolean,
    mainView: Boolean
): Boolean = !snapshotStale && canonicalRemoteFilesIdentityMatches(remote, transfer, aliasScope, mainView)

private val V1_HASH = Regex("[0-9a-fA-F]{40}")

/**
 * The exact account, complete main view and v1 job still match, independent of whether
 * the inventory is momentarily being re-read. A mismatch discards any displayed file list;
 * a merely stale inventory keeps it visible but read-only until the next accepted read.
 */
internal fun canonicalRemoteFilesIdentityMatches(
    remote: RTorrentRemote,
    transfer: RemoteTransfer,
    aliasScope: String,
    mainView: Boolean
): Boolean = mainView && remote.addAccountScope() == aliasScope &&
    transfer.hash.matches(V1_HASH)

/**
 * On-demand file/priorities and Finish in Order inside ONE canonical Details
 * screen. Calls the EXISTING guarded rTorrent file/policy components, never a
 * new Add coordinator or a legacy server-only list. A clicked disclosure alone
 * triggers only a bounded, read-only exact-hash file inventory. Nothing writes
 * without a separate explicit review and the parent's exact-session lease.
 */
@Composable
internal fun CanonicalRemoteFilesControls(
    remote: RTorrentRemote,
    transfer: RemoteTransfer,
    aliasScope: String,
    snapshotStale: Boolean,
    mainView: Boolean,
    snapshotRevision: Long,
    onMutationStarted: () -> Boolean,
    onSettled: () -> Unit,
    recoveryActivity: (StripItem?) -> Unit = {},
    recoveryOwnerCurrent: (() -> Boolean)? = null,
    /**
     * The owner reports only a transient out-of-date read (an ordinary refresh). An offline,
     * locked, missing or no-longer-listed job never keeps a previously read file list.
     */
    retainDuringRefresh: Boolean = false,
    /** Whose saved file access the list's file menu uses; null leaves the menu out. */
    files: RemoteFilesOwner? = null
) {
    val identityMatches = canonicalRemoteFilesIdentityMatches(remote, transfer, aliasScope, mainView)
    val permitted = !snapshotStale && identityMatches
    if (identityMatches) InSection(DetailsSection.PRIORITY) {
        RTorrentTransferPriorityControl(remote, transfer, permitted, onMutationStarted, onSettled)
    }
    if (identityMatches) InSection(DetailsSection.SPEED) {
        Text(tr("canonical_remote_files_controls.rtorrent_shared_speed_limits",
            "rTorrent sets speed limits for the whole client. You can use those settings to limit downloads and uploads."),
            style = MaterialTheme.typography.bodySmall)
        RTorrentJobSettings(remote, transfer, permitted, onMutationStarted, onSettled)
    }
    if (identityMatches) InSection(DetailsSection.STORAGE) {
        if (files != null && recoveryOwnerCurrent != null)
            RemoteMovedFileRecoveryPanel(remote, transfer, files, permitted, onMutationStarted, onSettled,
                recoveryOwnerCurrent, recoveryActivity)
        RTorrentFolderControl(remote, transfer, permitted, onMutationStarted, onSettled)
    }
    if (identityMatches) InSection(DetailsSection.PEERS) {
        RTorrentPeerExchangeControl(remote, transfer, permitted, onMutationStarted, onSettled)
    }
    InSection(DetailsSection.FILES) {
        val list = @Composable { CanonicalRemoteFileList(remote, transfer, aliasScope, snapshotRevision, mainView, permitted, identityMatches,
            retainDuringRefresh, onMutationStarted, onSettled) }
        val client = remember(remote) { io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote) }
        if (files == null) list() else RemoteFileActions(files.clientId, files.label, transfer.hash, client, permitted, files.owner,
            metainfo = { remote.readOriginalMetainfo(it) }) { list() }
    }
}

/** The saved client whose files are listed, and the Details view that lists them. */
internal class RemoteFilesOwner(val clientId: String, val label: String, val owner: DetailCopyOwner?,
                                /** The transfer's own name in Chunks, when it has one. */
                                val shownAs: String? = null)

/** The bounded, read-only file inventory of one exact job, with the reviewed priority controls. */
@Composable
private fun CanonicalRemoteFileList(
    remote: RTorrentRemote, transfer: RemoteTransfer, aliasScope: String, snapshotRevision: Long, mainView: Boolean,
    permitted: Boolean, identityMatches: Boolean, retainDuringRefresh: Boolean,
    onMutationStarted: () -> Boolean, onSettled: () -> Unit
) {
    val startOpen = startsOpen()
    var expanded by rememberSaveable(remote, aliasScope, transfer.hash) { mutableStateOf(startOpen) }
    var refreshRevision by remember(remote, aliasScope, transfer.hash) { mutableIntStateOf(0) }
    // Keyed by exact identity: another account, job, name or Place never inherits this list.
    var files by remember(remote, aliasScope, transfer.hash, transfer.name, transfer.directory) {
        mutableStateOf<List<RemoteFile>?>(null)
    }
    var loading by remember(remote, aliasScope, transfer.hash) { mutableStateOf(false) }
    var problem by remember(remote, aliasScope, transfer.hash) { mutableStateOf<String?>(null) }
    val fileEvidence = io.github.gamesbyian.chunks.media.LocalDetailFileEvidence.current

    // Each new accepted inventory revision re-reads this job's files (priority readback
    // after a change included). Like ruTorrent/Transdroid, the previous exact-job list stays
    // visible meanwhile, so page, search and selected file survive an ordinary refresh;
    // writes stay disabled until the fresh read lands. A canceled read may finish inside the
    // network transport, but it cannot publish under a new account, name, Place or gate.
    val shown = LocalDetailsPartShown.current
    LaunchedEffect(remote, aliasScope, transfer.hash, transfer.name, transfer.directory,
        expanded, refreshRevision, snapshotRevision, permitted, shown) {
        // Another view of Details is open: keep this list as it was and read it again on return.
        if (!shown) { loading = false; return@LaunchedEffect }
        problem = null
        loading = false
        if (!expanded || !identityMatches || (!permitted && !retainDuringRefresh)) {
            files = null
            return@LaunchedEffect
        }
        if (!permitted) return@LaunchedEffect
        val previous = files
        loading = true
        try {
            val observed = withContext(Dispatchers.IO) {
                withTimeoutOrNull(15_000L) { remote.listFiles(transfer.hash) }
            }
            when {
                observed == null -> {
                    // A transient timeout keeps the previous exact-job list, read-only.
                    files = previous
                    problem = tr("canonical_remote_files_controls.remote_file_list_read_timed_out_no",
                        "Remote file-list read timed out. No action was attempted.{previous, select, yes { The list shown is the " +
                        "previous verified read.} other {}}",
                        previous != null)
                }
                observed.size > 12_000 -> {
                    files = null
                    problem = tr("canonical_remote_files_controls.the_remote_client_returned_too_many_file",
                        "The remote client returned too many file records to present safely.")
                }
                remote.addAccountScope() != aliasScope -> {
                    files = null
                    problem = tr("canonical_remote_files_controls.this_connection_changed_while_reading_files_reopen",
                        "This connection changed while reading files. Reopen Details.")
                }
                else -> {
                    files = observed
                    fileEvidence?.let { sink -> withContext(Dispatchers.Default) {
                        sink.offer(transfer.hash, observed.map { io.github.gamesbyian.chunks.media.MediaFileHint(it.path, it.sizeBytes.takeIf { s -> s >= 0 }) })
                    } }
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            files = previous
            problem = tr("canonical_remote_files_controls.the_authenticated_remote_file_list_could_not",
                "The authenticated remote file list could not be read. No action was attempted.{previous, select, yes { The list " +
                "shown is the previous verified read.} other {}}",
                previous != null)
        } finally {
            loading = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!startOpen) OutlinedButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
        ) { Text(if (expanded) tr("common.hide_files_priorities", "Hide files & priorities") else tr("common.files_priorities", "Files & priorities…")) }
        if (expanded) {
            if (!identityMatches) {
                Text(tr("canonical_remote_files_controls.refresh_the_exact_authenticated_main_remote_inventory",
                    "Refresh the exact authenticated main remote inventory before reading or changing file priorities."),
                    style = MaterialTheme.typography.bodySmall)
            } else {
                if (loading) Text(tr("canonical_remote_files_controls.reading_this_transfers_files_from_the_verified",
                    "Reading this transfer's files from the verified remote client…"),
                    style = MaterialTheme.typography.bodySmall)
                else if (!permitted) Text(if (files != null) tr("canonical_remote_files_controls.the_remote_inventory_is_not_current_the",
                    "The remote inventory is not current. The file list below is the last verified read; changes wait for a fresh " +
                    "read.")
                    else tr("canonical_remote_files_controls.waiting_for_a_current_remote_inventory_before",
                        "Waiting for a current remote inventory before reading this transfer's files."),
                    style = MaterialTheme.typography.bodySmall)
                problem?.let { message ->
                    val clipboard = rememberInformationClipboard(message, sensitive = false) {
                        expanded && problem == message
                    }
                    SelectableInformation(clipboard) {
                        Text(message, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
                files?.let { currentFiles ->
                    // Read-only while the inventory or this list is being re-read.
                    val readOnly = !permitted || loading || problem != null
                    TransferFilePager(
                        remote = remote, hash = transfer.hash, files = currentFiles,
                        snapshotStale = readOnly, mainView = mainView,
                        onMutationStarted = onMutationStarted, onSettled = onSettled,
                        copyGeneration = snapshotRevision,
                        copyAuthorized = {
                            expanded && permitted && !loading && problem == null &&
                                files === currentFiles && remote.addAccountScope() == aliasScope
                        })
                    RemoteFinishInOrderPanel(
                        remote = remote, transfer = transfer, scope = aliasScope,
                        files = currentFiles, stale = readOnly,
                        onMutationStarted = onMutationStarted, onSettled = onSettled)
                    // Names only, from the exact-job list already read; nothing is renamed or re-read.
                    val namingCopy = if (readOnly) null else DetailCopyOwner(
                        Triple(aliasScope, transfer.hash, snapshotRevision)
                    ) {
                        expanded && permitted && !loading && problem == null &&
                            files === currentFiles && remote.addAccountScope() == aliasScope
                    }
                    io.github.gamesbyian.chunks.media.ui.PlexNameCheck(aliasScope + "|" + transfer.hash,
                        remember(currentFiles) { currentFiles.map { it.path } }, copyOwner = namingCopy)
                }
                if (!loading && permitted) OutlinedButton(
                    onClick = { refreshRevision++ },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("canonical_remote_files_controls.refresh_this_transfers_file_list",
                    "Refresh this transfer's file list")) }
            }
        }
    }
}
