package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun RemoteAddPlaceCopyOwner(generation: Any, current: () -> Boolean): DetailCopyOwner {
    val privacy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credential = RemoteCredentialLock.capture()
    return DetailCopyOwner(listOf(generation, privacy, lifecycle, credential)) {
        current() && privacy == TransferPrivacyPolicyStore.revision &&
            lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(credential)
    }
}

@Composable
internal fun CopyRemoteAddDefaultPath(exact: String, owner: DetailCopyOwner, enabled: Boolean, modifier: Modifier = Modifier) {
    val clipboard = rememberInformationClipboard(owner.generation to exact, sensitive = true) {
        enabled && owner.current()
    }
    OutlinedButton(onClick = { clipboard.copy(exact) }, enabled = enabled, modifier = modifier.heightIn(min = 48.dp)) {
        Text(tr("remote_add_place_copy.copy_default_path", "Copy default path"))
    }
}

/** Folder shortcuts choose a Place only outside this screen-local selection mode. */
@Composable
internal fun RemoteAddFolderText(
    recent: List<String>,
    observed: List<String>,
    owner: DetailCopyOwner,
    available: Boolean,
    pinned: String? = null,
    controls: @Composable () -> Unit
) {
    val paths = remember(recent, observed, pinned) { (listOfNotNull(pinned) + recent.take(8) + observed.take(8)).distinct() }
    var selecting by remember(owner.generation, paths, available) { mutableStateOf(false) }
    BackHandler(selecting) { selecting = false }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(enabled = available, onClick = { selecting = !selecting },
            modifier = Modifier.heightIn(min = 48.dp).semantics {
                stateDescription = if (selecting) tr("remote_add_place_copy.selecting_folder_text", "Selecting folder text") else tr("remote_add_place_copy.folder_suggestions_available",
                    "Folder suggestions available")
            }) { Text(if (selecting) tr("remote_add_place_copy.done_selecting_folders", "Done selecting folders") else tr("remote_add_place_copy.select_folder_text", "Select folder text")) }
        if (!selecting) {
            controls()
        } else {
            paths.forEach { path ->
                val clipboard = rememberInformationClipboard(owner.generation to path, sensitive = true) {
                    selecting && available && owner.current()
                }
                SelectableInformation(clipboard) { Text(path) }
                OutlinedButton(onClick = { clipboard.copy(path) }, enabled = available,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = tr("remote_add_place_copy.copy_folder_path",
                        "Copy folder path: {path}",
                        path) }) {
                    Text(tr("common.copy_folder_path", "Copy folder path"))
                }
            }
        }
    }
}
