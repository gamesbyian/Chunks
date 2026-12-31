package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun TransferPinControl(transfer: UnifiedTransferObservation, owner: DetailCopyOwner,
                                /** Fills the rest of the line the small Pin button ends. */
                                beside: @Composable (Modifier) -> Unit) =
    key(transfer.key, owner.generation) {
        val context = LocalContext.current.applicationContext
        val scope = rememberCoroutineScope()
        val currentOwner by rememberUpdatedState(owner)
        var library by remember { mutableStateOf<TransferShortcuts.Snapshot?>(null) }
        var pending by remember { mutableStateOf(true) }
        var status by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            library = withContext(Dispatchers.IO) {
                if (!currentOwner.current()) return@withContext null
                TransferShortcuts(context).recordOpened(transfer.key) { currentOwner.current() }.snapshot
            }
            pending = false
        }
        val pins = library?.pins
        val pinned = pins != null && transfer.key in pins
        val full = pins != null && !pinned && pins.size == TransferShortcuts.MAX_PINS
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            beside(Modifier.weight(1f))
            if (pins != null) TextButton(onClick = {
                if (!pending && currentOwner.current()) {
                    pending = true
                    scope.launch {
                        try {
                            val (saved, observed) = withContext(Dispatchers.IO) {
                                TransferShortcuts(context).setPinned(transfer.key, !pinned) { currentOwner.current() }
                            }
                            if (currentOwner.current()) {
                                library = observed
                                status = if (!saved) tr("transfer_shortcut_controls.could_not_confirm_the_pinned_transfer",
                                    "Could not confirm the pinned transfer.")
                                else if (pinned) tr("transfer_shortcut_controls.transfer_unpinned", "Transfer unpinned.") else tr("transfer_shortcut_controls.transfer_pinned",
                                    "Transfer pinned.")
                            }
                        } finally {
                            pending = false
                        }
                    }
                }
            }, enabled = !pending && !full, modifier = Modifier.heightIn(min = 48.dp).semantics {
                contentDescription = if (pinned) tr("transfer_shortcut_controls.unpin_transfer", "Unpin transfer") else tr("transfer_shortcut_controls.pin_transfer", "Pin transfer")
            }) {
                Text(if (pinned) tr("common.unpin", "Unpin") else tr("common.pin", "Pin"))
            }
        }
        if (full) Text(tr("transfer_shortcut_controls.the_pinned_transfer_list_is_full", "The pinned transfer list is full."), style = MaterialTheme.typography.bodySmall)
        if (pins == null && !pending) Text(tr("transfer_shortcut_controls.transfer_shortcuts_are_unavailable",
            "Transfer shortcuts are unavailable."), style = MaterialTheme.typography.bodySmall)
        ShortcutStatus(status)
    }

@Composable
internal fun TransferShortcutControls(
    resolve: (Collection<UnifiedTransferKey>) -> Map<UnifiedTransferKey, UnifiedTransferObservation>,
    label: (EnvironmentId) -> String,
    onOpen: (UnifiedTransferKey) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val currentResolve by rememberUpdatedState(resolve)
    var busy by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf<TransferShortcuts.Snapshot?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var unavailableReview by remember { mutableStateOf<List<UnifiedTransferKey>>(emptyList()) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    LaunchedEffect(Unit) {
        busy = true
        library = withContext(Dispatchers.IO) { TransferShortcuts(context).read() }
        busy = false
    }
    fun change(message: String, apply: (TransferShortcuts) -> TransferShortcuts.Edit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (saved, observed) = withContext(Dispatchers.IO) {
                    apply(TransferShortcuts(context))
                }
                library = observed
                unavailableReview = emptyList()
                status = if (saved) message else tr("transfer_shortcut_controls.the_shortcut_change_could_not_be_confirmed",
                    "The shortcut change could not be confirmed.")
            } finally {
                busy = false
            }
        }
    }

    val items = library
    if (items == null) {
        Text(if (busy) tr("transfer_shortcut_controls.reading_transfer_shortcuts", "Reading transfer shortcuts…") else tr("transfer_shortcut_controls.transfer_shortcuts_are_unavailable",
            "Transfer shortcuts are unavailable."))
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val available = resolve(items.pins + items.recent)
        val availablePins = items.pins.mapNotNull(available::get)
        val unavailablePins = items.pins.filterNot(available::containsKey)
        val availableRecent = items.recent.mapNotNull(available::get)
        val open: (UnifiedTransferKey) -> Unit = { key -> if (currentResolve(listOf(key)).containsKey(key)) onOpen(key) }
        Text(tr("transfer_shortcut_controls.pinned_transfers", "Pinned transfers"), style = MaterialTheme.typography.labelLarge)
        ShortcutRows(availablePins, label, busy, open)
        if (unavailablePins.isNotEmpty())
            Text(tr("transfer_shortcut_controls.some_pinned_transfers_are_unavailable", "Some pinned transfers are unavailable."), style = MaterialTheme.typography.bodySmall)
        else if (availablePins.isEmpty())
            Text(tr("transfer_shortcut_controls.pin_a_transfer_in_its_details", "Pin a transfer in its Details."), style = MaterialTheme.typography.bodySmall)
        if (unavailableReview.isNotEmpty()) {
            val reviewed = unavailableReview
            Text(tr("transfer_shortcut_controls.remove_these_unavailable_shortcuts_from_the_pinned",
                "Remove these unavailable shortcuts from the pinned list?"))
            LocalTransferConfirmationActions(
                confirmLabel = tr("transfer_shortcut_controls.unpin_unavailable_transfers", "Unpin unavailable transfers"), cancelLabel = tr("common.cancel", "Cancel"), enabled = !busy,
                onConfirm = {
                    change(tr("transfer_shortcut_controls.unavailable_transfers_unpinned", "Unavailable transfers unpinned.")) {
                        it.removePinned(reviewed) { currentResolve(reviewed).isEmpty() }
                    }
                },
                onCancel = { unavailableReview = emptyList() }
            )
        } else if (unavailablePins.isNotEmpty()) {
            TextButton(onClick = { unavailableReview = unavailablePins }, enabled = !busy, modifier = target) {
                Text(tr("transfer_shortcut_controls.review_unavailable_pins", "Review unavailable pins…"))
            }
        }

        Text(tr("transfer_shortcut_controls.recent_transfers", "Recent transfers"), style = MaterialTheme.typography.labelLarge)
        ShortcutRows(availableRecent, label, busy, open)
        if (availableRecent.isEmpty()) {
            Text(if (items.recent.isEmpty()) tr("transfer_shortcut_controls.no_recently_opened_transfers", "No recently opened transfers.") else tr("transfer_shortcut_controls.recent_transfers_are_unavailable",
                "Recent transfers are unavailable."),
                style = MaterialTheme.typography.bodySmall)
        }
        if (items.recent.isNotEmpty()) {
            TextButton(onClick = { change(tr("transfer_shortcut_controls.recent_transfers_cleared", "Recent transfers cleared."), TransferShortcuts::clearRecents) },
                enabled = !busy, modifier = target) { Text(tr("transfer_shortcut_controls.clear_recent_transfers", "Clear recent transfers")) }
        }
        ShortcutStatus(status)
    }
}

@Composable
private fun ShortcutRows(rows: List<UnifiedTransferObservation>, label: (EnvironmentId) -> String,
                         busy: Boolean, onOpen: (UnifiedTransferKey) -> Unit) {
    val byDisplay = rows.groupBy { it.displayName to label(it.key.environment) }
    rows.forEach { transfer ->
        val name = transfer.displayName
        val client = label(transfer.key.environment)
        val sameDisplay = byDisplay.getValue(name to client)
        OutlinedButton(onClick = { onOpen(transfer.key) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Column {
                Text(name)
                Text(client, style = MaterialTheme.typography.bodySmall)
                if (sameDisplay.size > 1) {
                    Text(tr("transfer_shortcut_controls.info_hash", "Info hash {infoHash}", transfer.key.infoHash), style = MaterialTheme.typography.bodySmall)
                    if (sameDisplay.count { it.key.infoHash == transfer.key.infoHash } > 1) {
                        Text(tr("transfer_shortcut_controls.connection_id",
                            "Connection ID {environmentValue}",
                            transfer.key.environment.value), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutStatus(message: String?) {
    if (message != null) Text(message, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
