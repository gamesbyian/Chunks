package io.github.gamesbyian.chunks

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalWatchedFolderPanel(
    onReview: (ExternalAddSource.TorrentDocument) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current.applicationContext
    val folderStore = remember(context) { LocalWatchedFolder(context) }
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var folder by remember { mutableStateOf<Uri?>(null) }
    var scan by remember { mutableStateOf<LocalWatchedFolder.Scan.Listed?>(null) }
    var scannedDisclosure by remember { mutableStateOf<FolderDisclosure?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var scheduled by remember { mutableStateOf(false) }

    LaunchedEffect(folderStore) {
        val (selected, jobReady) = withContext(Dispatchers.IO) {
            folderStore.selected() to LocalWatchedFolderBackground.sync(context, folderStore)
        }
        folder = selected
        scheduled = jobReady
        loaded = true
    }
    val pickLocalTree = remember {
        object : ActivityResultContracts.OpenDocumentTree() {
            override fun createIntent(context: Context, input: Uri?): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val picker = rememberLauncherForActivityResult(pickLocalTree) { candidate ->
        if (candidate != null && !busy) {
            busy = true
            scope.launch {
                val confirmed = withContext(Dispatchers.IO) {
                    val saved = folderStore.choose(candidate)
                    saved to LocalWatchedFolderBackground.sync(context, folderStore)
                }
                scheduled = confirmed.second
                if (confirmed.first) {
                    folder = candidate
                    scan = null
                    message = null
                } else {
                    message = "Read access to that folder could not be saved."
                }
                busy = false
            }
        }
    }

    val selected = folder
    var background by remember(selected) { mutableStateOf<LocalWatchedFolder.BackgroundStatus?>(null) }
    DisposableEffect(folderStore, selected) {
        val stop = selected?.let { folderStore.observeBackground(it) { status -> background = status } }
        onDispose { stop?.invoke() }
    }
    val privacyRevision = TransferPrivacyPolicyStore.revision
    val maySchedule = remember(context, privacyRevision) { LocalWatchedFolderBackground.allowed(context) }
    var reviewingNames by remember(selected, scan) { mutableStateOf(false) }
    val listing = scan
    val disclosure = scannedDisclosure
    if (selected != null && listing != null && disclosure != null &&
        folderDisclosureSessionCurrent(disclosure) && reviewingNames) {
        WatchedFolderNameCopyDialog(
            listing,
            authorized = {
                reviewingNames && scan === listing && folder == selected &&
                    currentFolderDisclosure(context, disclosure) && folderStore.canReviewNames(selected, listing)
            },
            onClose = { reviewingNames = false }
        )
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Watched folder", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        Text("Review .torrent files in one folder on this device. For v2 torrents, select This device in Add first.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { picker.launch(null) }, enabled = loaded && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("chunks.options.watch_folder.choose")) {
            Text(if (selected == null) "Choose watched folder…" else "Choose another folder…")
        }
        if (selected != null) {
            background?.let { status ->
                Text(
                    when {
                        !maySchedule -> "Background checks pause while this device’s transfer privacy lock is enabled."
                        !status.enabled -> "Optional background checks can find new files to review here."
                        !scheduled -> "The background folder check is not scheduled."
                        status.checked == null -> "Waiting for Android to run the first background check."
                        !status.checked -> "The last background check could not read the complete folder."
                        status.waiting == 0 -> "No new files from the last background check."
                        status.waiting == 1 -> "1 new .torrent file to review."
                        else -> "${status.waiting} new .torrent files to review."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = {
                        busy = true
                        scope.launch {
                            val enabled = !status.enabled
                            val (changed, jobReady, mode) = withContext(Dispatchers.IO) {
                                val saved = if (enabled && !LocalWatchedFolderBackground.allowed(context)) false
                                    else folderStore.setBackground(selected, enabled)
                                val job = LocalWatchedFolderBackground.sync(context, folderStore, scheduleIfMissing = saved && enabled)
                                Triple(saved, job, folderStore.backgroundStatus(selected))
                            }
                            scheduled = jobReady
                            scan = null
                            background = mode
                            message = when {
                                !changed -> "The background check setting could not be saved."
                                !jobReady -> "Android could not schedule the folder check."
                                else -> null
                            }
                            busy = false
                        }
                    }, enabled = !busy && (status.enabled || maySchedule),
                        modifier = place) {
                        Text(if (status.enabled) "Stop background folder checks" else "Check folder in background")
                    }
                    if (status.enabled && maySchedule && !scheduled) OutlinedButton(onClick = {
                        busy = true
                        scope.launch {
                            scheduled = withContext(Dispatchers.IO) {
                                LocalWatchedFolderBackground.allowed(context) &&
                                    LocalWatchedFolderBackground.sync(context, folderStore, scheduleIfMissing = true)
                            }
                            message = if (scheduled) null else "Android could not schedule the folder check."
                            busy = false
                        }
                    }, enabled = !busy, modifier = place) {
                        Text("Schedule background folder checks again")
                    }
                }
                if (status.enabled && (status.notices || (scheduled && maySchedule))) {
                    Text("Optional alerts show only the number of new files after the first complete check. Opening an alert does not add anything.")
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(enabled = !busy, onClick = {
                            busy = true
                            scope.launch {
                                val enabled = !status.notices
                                val saved = withContext(Dispatchers.IO) {
                                    folderStore.setNotices(selected, enabled)
                                }
                                background = folderStore.backgroundStatus(selected)
                                scan = null
                                message = when {
                                    saved -> null
                                    enabled -> "Could not enable alerts. Check Android notification access and the folder permission."
                                    else -> "Could not confirm alerts are off. Check background folder access."
                                }
                                busy = false
                            }
                        }, modifier = place) {
                            Text(if (status.notices) "Turn off new file alerts" else "Alert me about new files")
                        }
                        OutlinedButton(enabled = !busy, onClick = {
                            try {
                                context.startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: RuntimeException) {
                                message = "Open Chunks notification access in Android settings."
                            }
                        }, modifier = place) { Text("Android notification settings") }
                    }
                }
                if (status.enabled && maySchedule) Text(
                    "Android decides when to check. Open this panel to review any new files and choose what to add.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            scan?.folderName?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
            OutlinedButton(onClick = {
                busy = true
                scan = null
                message = "Reading .torrent files…"
                scope.launch {
                    val visibility = folderDisclosure(context)
                    val result = folderStore.scan(selected) { currentFolderDisclosure(context, visibility) }
                    busy = false
                    if (!currentFolderDisclosure(context, visibility)) {
                        message = null
                        return@launch
                    }
                    when (result) {
                        is LocalWatchedFolder.Scan.Listed -> {
                            scan = result
                            scannedDisclosure = visibility
                            message = when {
                                result.truncated -> "Showing up to ${LocalWatchedFolder.MAX_MATCHES} files from the part of the folder Chunks could inspect."
                                result.files.isEmpty() -> "No eligible .torrent files were found in this folder."
                                else -> null
                            }
                        }
                        LocalWatchedFolder.Scan.Unavailable -> message = "The folder could not be read. Choose it again to restore access."
                        LocalWatchedFolder.Scan.Busy -> message = "The folder provider is still reading. Try again shortly."
                    }
                }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("chunks.options.watch_folder.scan")) { Text("Scan folder") }
            if (listing != null && disclosure != null && folderDisclosureSessionCurrent(disclosure) &&
                (listing.folderName.isNotEmpty() || listing.files.isNotEmpty())) {
                OutlinedButton(onClick = {
                    if (currentFolderDisclosure(context, disclosure) &&
                        folderStore.canReviewNames(selected, listing)) reviewingNames = true
                    else {
                        scan = null
                        message = "The folder could not be confirmed. Scan again."
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Select watched folder text")
                }
            }
            OutlinedButton(onClick = {
                busy = true
                scope.launch {
                    if (withContext(Dispatchers.IO) {
                        folderStore.forget().also { LocalWatchedFolderBackground.sync(context, folderStore) }
                    }) {
                        folder = null
                        scan = null
                        message = null
                    } else message = "The watched folder could not be forgotten."
                    busy = false
                }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Forget watched folder")
            }
            fun markShown(shown: LocalWatchedFolder.Scan.Listed, entries: Set<LocalWatchedFolder.Entry>) {
                if (busy || scan !== shown || disclosure == null || !currentFolderDisclosure(context, disclosure)) return
                busy = true
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        currentFolderDisclosure(context, disclosure) && folderStore.markReviewed(selected, shown, entries)
                    }
                    if (scan === shown && currentFolderDisclosure(context, disclosure)) {
                        if (saved) scan = shown.copy(pending = shown.pending - entries)
                        message = if (saved) null else "Could not confirm the selected arrivals. Scan again."
                    }
                    busy = false
                }
            }
            if (listing != null && listing.pending.size > 1 && disclosure != null && folderDisclosureSessionCurrent(disclosure)) {
                Text("Only the new files shown below will be marked seen. Nothing is added or deleted.")
                OutlinedButton(onClick = { markShown(listing, listing.pending) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Mark ${listing.pending.size} shown arrivals as seen")
                }
            }
            listing?.files?.sortedByDescending { it in listing.pending }?.forEach { file ->
                if (file in listing.pending) {
                    Text("New from a background check", style = MaterialTheme.typography.labelLarge)
                    OutlinedButton(onClick = {
                        markShown(listing, setOf(file))
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Mark ${file.name} as seen")
                    }
                }
                OutlinedButton(onClick = {
                    busy = true
                    scope.launch {
                        val visibility = folderDisclosure(context)
                        val source = withContext(Dispatchers.IO) {
                            folderStore.review(selected, file) { currentFolderDisclosure(context, visibility) }
                        }
                        busy = false
                        if (!currentFolderDisclosure(context, visibility)) {
                            scan = null
                            message = null
                        } else if (source == null) {
                            scan = null
                            message = "The file could not be verified for Add. Scan again."
                        } else onReview(source)
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Review ${file.name} in Add")
                }
            }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun WatchedFolderNameCopyDialog(
    listing: LocalWatchedFolder.Scan.Listed,
    authorized: () -> Boolean,
    onClose: () -> Unit
) {
    val clipboard = rememberInformationClipboard(listing, sensitive = true, authorized = authorized)
    ReviewableAlertDialog(
        onDismissRequest = onClose,
        title = { Text("Watched folder names") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (listing.folderName.isNotEmpty()) {
                    WatchedFolderCopyName(listing.folderName, "Copy folder name", clipboard)
                }
                listing.files.forEach { file ->
                    key(file.uri) { WatchedFolderCopyName(file.name, "Copy file name", clipboard) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Done") } }
    )
}

@Composable
private fun WatchedFolderCopyName(name: String, label: String, clipboard: InformationClipboard) {
    SelectableInformation(clipboard) { Text(name) }
    OutlinedButton(onClick = { clipboard.copy(name) }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(label)
    }
}

internal data class FolderDisclosure(
    val visibility: Int,
    val lifecycle: Int,
    val policy: Int,
    val deviceSecure: Boolean
)

internal fun folderDisclosure(context: Context) = FolderDisclosure(
    TransferPrivacyRuntime.visibilityRevision,
    TransferPrivacyRuntime.lifecycleRevision,
    TransferPrivacyPolicyStore.revision,
    context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
)

internal fun currentFolderDisclosure(context: Context, expected: FolderDisclosure): Boolean =
    folderDisclosureSessionCurrent(expected) &&
        (context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true) == expected.deviceSecure

private fun folderDisclosureSessionCurrent(expected: FolderDisclosure): Boolean =
    TransferPrivacyRuntime.visibilityRevision == expected.visibility &&
        TransferPrivacyRuntime.lifecycleRevision == expected.lifecycle &&
        TransferPrivacyPolicyStore.revision == expected.policy &&
        TransferPrivacyRuntime.session.mayView(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
