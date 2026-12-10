package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.snapshots.SnapshotInventoryCaptureV1
import io.github.gamesbyian.chunks.snapshots.SnapshotInventoryExportScreen
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1

@Composable
internal fun ScopedClientSnapshotExport(
    profile: CombinedReadOnlyProtocolProfile,
    transfer: UnifiedTransferObservation,
    observedAtMillis: Long,
    owner: DetailCopyOwner
) {
    val source = when (profile.backend) {
        RemoteBackendKind.TRANSMISSION -> SnapshotManifestV1.Source.TRANSMISSION
        RemoteBackendKind.QBITTORRENT -> SnapshotManifestV1.Source.QBITTORRENT
        RemoteBackendKind.DELUGE -> SnapshotManifestV1.Source.DELUGE
        RemoteBackendKind.RTORRENT -> return
    }
    val key = transfer.key
    if (key.environment != profile.environment || !key.infoHash.matches(V1_TRANSFER_HASH)) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOwner by rememberUpdatedState(owner.current)
    val session = remember(owner.generation) { Any() }
    var open by remember(session) { mutableStateOf(false) }
    fun isCurrent() = currentOwner() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    OutlinedButton(onClick = { if (isCurrent()) open = true }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Save transfer snapshot…")
    }
    if (open) {
        val readOriginal: (suspend (String) -> ByteArray?)? = if (source == SnapshotManifestV1.Source.QBITTORRENT) {
            { hash ->
                if (hash == key.infoHash && isCurrent())
                    profile.operations?.invoke()?.client?.takeIf { it.reportsMetainfo }?.metainfo(hash)
                else null
            }
        } else null
        Dialog({ open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxWidth(.94f).fillMaxHeight(.9f), shape = MaterialTheme.shapes.large) {
                SnapshotInventoryExportScreen(
                    rows = listOf(SnapshotInventoryCaptureV1.Row(key.infoHash, transfer.originalName,
                        transfer.reportedSaveFolder.orEmpty())),
                    view = profile.label,
                    snapshotRevision = observedAtMillis,
                    stale = false,
                    loading = false,
                    onBack = { open = false },
                    readOriginalMetainfo = readOriginal,
                    sourceSessionIdentity = session,
                    accountStillCurrent = ::isCurrent,
                    source = source
                )
            }
        }
    }
}
