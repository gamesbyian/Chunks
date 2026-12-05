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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(folderStore) {
        folder = withContext(Dispatchers.IO) { folderStore.selected() }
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
                val confirmed = withContext(Dispatchers.IO) { folderStore.choose(candidate) }
                if (confirmed) {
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
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Watched folder", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        Text("Review .torrent files in one folder on this device. Chunks checks it when you tap Scan folder.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { picker.launch(null) }, enabled = loaded && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("chunks.options.watch_folder.choose")) {
            Text(if (selected == null) "Choose watched folder…" else "Choose another folder…")
        }
        if (selected != null) {
            scan?.folderName?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
            OutlinedButton(onClick = {
                busy = true
                scan = null
                message = "Reading .torrent files…"
                scope.launch {
                    val visibility = folderDisclosure(context)
                    val result = withContext(Dispatchers.IO) {
                        if (currentFolderDisclosure(context, visibility)) folderStore.scan(selected)
                        else LocalWatchedFolder.Scan.Unavailable
                    }
                    busy = false
                    if (!currentFolderDisclosure(context, visibility)) {
                        message = null
                        return@launch
                    }
                    when (result) {
                        is LocalWatchedFolder.Scan.Listed -> {
                            scan = result
                            message = when {
                                result.truncated -> "Showing up to ${LocalWatchedFolder.MAX_MATCHES} files from the part of the folder Chunks could inspect."
                                result.files.isEmpty() -> "No eligible .torrent files were found in this folder."
                                else -> null
                            }
                        }
                        LocalWatchedFolder.Scan.Unavailable -> message = "The folder could not be read. Choose it again to restore access."
                    }
                }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("chunks.options.watch_folder.scan")) { Text("Scan folder") }
            OutlinedButton(onClick = {
                busy = true
                scope.launch {
                    if (withContext(Dispatchers.IO) { folderStore.forget() }) {
                        folder = null
                        scan = null
                        message = null
                    } else message = "The watched folder could not be forgotten."
                    busy = false
                }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Forget watched folder")
            }
            scan?.files.orEmpty().forEach { file ->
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

private data class FolderDisclosure(
    val visibility: Int,
    val lifecycle: Int,
    val policy: Int,
    val deviceSecure: Boolean
)

private fun folderDisclosure(context: Context) = FolderDisclosure(
    TransferPrivacyRuntime.visibilityRevision,
    TransferPrivacyRuntime.lifecycleRevision,
    TransferPrivacyPolicyStore.revision,
    context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
)

private fun currentFolderDisclosure(context: Context, expected: FolderDisclosure): Boolean =
    folderDisclosure(context) == expected &&
        TransferPrivacyRuntime.session.mayView(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
