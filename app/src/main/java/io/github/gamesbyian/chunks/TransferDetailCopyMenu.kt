package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import java.time.Instant
import io.github.gamesbyian.chunks.l10n.tr

/** [privacyScope] names the exact client whose lock governs these details, when a caller hands files to another app. */
internal class DetailCopyOwner(val generation: Any, val privacyScope: String? = null, val current: () -> Boolean)

internal data class CombinedDetailActionScope(
    val server: CombinedServerSource?,
    val serverId: EnvironmentId?,
    val focus: UnifiedTransferKey?,
    val localMayShow: Boolean,
    val serverMayShow: Boolean
)

internal fun combinedDetailCopyOwner(
    detail: UnifiedTransferDetail,
    current: State<CombinedDetailActionScope>,
    localEngine: Any?,
    server: RTorrentRemote?,
    protocol: CombinedReadOnlyProtocolProfile?,
    privacyScope: String?,
    protocolCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
): DetailCopyOwner? = detailCopyOwner(
    detail, localEngine, server, protocol,
    isCurrent = { current.value.focus == detail.key },
    localCurrent = { current.value.localMayShow && LocalEngineHolder.current() === localEngine },
    remoteCurrent = {
        val observed = current.value
        observed.serverMayShow && observed.serverId == detail.key.environment &&
            verifiedCombinedLifecycleOwner(observed.server, observed.serverId) === server
    },
    protocolCurrent = protocolCurrent,
    privacyScope = privacyScope
)

/** Bind to the exact observed transfer and active client. No connection or engine reads. */
internal fun detailCopyOwner(
    detail: UnifiedTransferDetail,
    localEngine: Any?,
    remote: Any?,
    protocol: CombinedReadOnlyProtocolProfile?,
    isCurrent: () -> Boolean,
    localCurrent: () -> Boolean,
    remoteCurrent: () -> Boolean,
    protocolCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    privacyScope: String? = null
): DetailCopyOwner? {
    if (detail.readState != TransferDetailReadState.CURRENT || detail.observation == null) return null
    val stamp = detail.observedAtEpochMillis ?: return null
    val isLocal = detail.key.environment == EnvironmentSnapshots.LOCAL
    val owner = if (isLocal) localEngine else protocol?.identityWitness ?: remote
    if (owner == null) return null
    return DetailCopyOwner(detail.key to owner, privacyScope) {
        val age = System.currentTimeMillis() - stamp
        age in 0..EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS && isCurrent() && when {
            isLocal -> localCurrent()
            protocol != null -> protocolCurrent(protocol)
            else -> remoteCurrent()
        }
    }
}

@Composable
internal fun SelectableDetailText(owner: DetailCopyOwner?, displayed: Any, content: @Composable () -> Unit) {
    if (owner == null) {
        content()
        return
    }
    val clipboard = rememberInformationClipboard(owner.generation to displayed, sensitive = true, owner.current)
    SelectableInformation(clipboard, content)
}

@Composable
internal fun CopyDetailValue(owner: DetailCopyOwner?, label: String, value: String) {
    if (owner == null) return
    val clipboard = rememberInformationClipboard(owner.generation to value, sensitive = true, owner.current)
    OutlinedButton(onClick = { clipboard.copy(value) }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(label)
    }
}

internal fun transferDetailCopyValues(
    transfer: UnifiedTransferObservation, observedAtEpochMillis: Long?
): List<Pair<String, String>> = buildList {
    val idLabel = if (transfer.key.environment == EnvironmentSnapshots.LOCAL) tr("transfer_detail_copy_menu.copy_local_transfer_id",
        "Copy Local transfer ID") else tr("common.copy_infohash",
        "Copy infohash")
    add(idLabel to transfer.key.displayedClientId)
    add(tr("transfer_detail_copy_menu.copy_display_name", "Copy display name") to transfer.displayName)
    if (transfer.originalName != transfer.displayName)
        add(tr("transfer_detail_copy_menu.copy_original_torrent_name", "Copy original torrent name") to transfer.originalName)
    add(tr("transfer_detail_copy_menu.copy_reported_transfer_status", "Copy reported transfer status") to transferAtAGlance(transfer))
    transfer.sizeBytes?.let {
        add(tr("transfer_detail_copy_menu.copy_displayed_size", "Copy displayed size") to Units.bytes(it))
        add(tr("transfer_detail_copy_menu.copy_exact_size_in_bytes", "Copy exact size in bytes") to it.toString())
    }
    transfer.downloadBytesPerSecond?.let { add(tr("transfer_detail_copy_menu.copy_download_rate_in_bytes_per_second",
        "Copy download rate in bytes per second") to it.toString()) }
    transfer.uploadBytesPerSecond?.let { add(tr("transfer_detail_copy_menu.copy_upload_rate_in_bytes_per_second",
        "Copy upload rate in bytes per second") to it.toString()) }
    transfer.reportedSaveFolder?.let { add(tr("transfer_detail_copy_menu.copy_reported_save_folder", "Copy reported save folder") to it) }
    transfer.addedAtEpochMillis?.let { add(tr("transfer_detail_copy_menu.copy_added_time_in_utc", "Copy added time in UTC") to Instant.ofEpochMilli(it).toString()) }
    observedAtEpochMillis?.let { add(tr("transfer_detail_copy_menu.copy_last_observation_time_in_utc", "Copy last observation time in UTC") to Instant.ofEpochMilli(it).toString()) }
}

@Composable
internal fun TransferDetailCopyMenu(
    owner: DetailCopyOwner, transfer: UnifiedTransferObservation, observedAtEpochMillis: Long?
) {
    var open by remember(owner.generation) { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("transfer_detail_copy_menu.copy_transfer_information", "Copy transfer information"))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val choices = remember(transfer, observedAtEpochMillis) {
                transferDetailCopyValues(transfer, observedAtEpochMillis)
            }
            val clipboard = rememberInformationClipboard(owner.generation to choices, sensitive = true, owner.current)
            choices.forEach { (label, value) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        open = false
                        clipboard.copy(value)
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}
