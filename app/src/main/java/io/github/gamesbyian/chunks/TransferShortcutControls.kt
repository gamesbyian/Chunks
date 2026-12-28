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
                val store = TransferShortcuts(context)
                store.recordOpened(transfer.key) { currentOwner.current() }
                store.read()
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
                                val store = TransferShortcuts(context)
                                val changed = store.setPinned(transfer.key, !pinned) { currentOwner.current() }
                                changed to store.read()
                            }
                            if (currentOwner.current()) {
                                library = observed
                                status = if (!saved) "Could not confirm the pinned transfer."
                                else if (pinned) "Transfer unpinned." else "Transfer pinned."
                            }
                        } finally {
                            pending = false
                        }
                    }
                }
            }, enabled = !pending && !full, modifier = Modifier.heightIn(min = 48.dp).semantics {
                contentDescription = if (pinned) "Unpin transfer" else "Pin transfer"
            }) {
                Text(if (pinned) "Unpin" else "Pin")
            }
        }
        if (full) Text("The pinned transfer list is full.", style = MaterialTheme.typography.bodySmall)
        if (pins == null && !pending) Text("Transfer shortcuts are unavailable.", style = MaterialTheme.typography.bodySmall)
        ShortcutStatus(status)
    }

@Composable
internal fun TransferShortcutControls(
    resolve: (UnifiedTransferKey) -> UnifiedTransferObservation?,
    label: (EnvironmentId) -> String,
    onOpen: (UnifiedTransferKey) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val currentResolve by rememberUpdatedState(resolve)
    var opened by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf<TransferShortcuts.Snapshot?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var unavailableReview by remember { mutableStateOf<List<UnifiedTransferKey>>(emptyList()) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    LaunchedEffect(opened) {
        if (!opened) return@LaunchedEffect
        busy = true
        library = withContext(Dispatchers.IO) { TransferShortcuts(context).read() }
        busy = false
    }
    fun change(message: String, apply: (TransferShortcuts) -> Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (saved, observed) = withContext(Dispatchers.IO) {
                    val store = TransferShortcuts(context)
                    apply(store) to store.read()
                }
                library = observed
                unavailableReview = emptyList()
                status = if (saved) message else "The shortcut change could not be confirmed."
            } finally {
                busy = false
            }
        }
    }

    OutlinedButton(onClick = { opened = !opened; unavailableReview = emptyList() },
        enabled = !busy, modifier = target) {
        Text(if (opened) "Hide transfer shortcuts" else "Pinned and recent transfers")
    }
    if (!opened) return
    val items = library
    if (items == null) {
        Text(if (busy) "Reading transfer shortcuts…" else "Transfer shortcuts are unavailable.")
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val availablePins = items.pins.mapNotNull(resolve)
        val unavailablePins = items.pins - availablePins.mapTo(mutableSetOf(), UnifiedTransferObservation::key)
        val availableRecent = items.recent.mapNotNull(resolve)
        Text("Pinned transfers", style = MaterialTheme.typography.labelLarge)
        ShortcutRows(availablePins, label, busy) { key -> if (currentResolve(key) != null) onOpen(key) }
        if (unavailablePins.isNotEmpty())
            Text("Some pinned transfers are unavailable.", style = MaterialTheme.typography.bodySmall)
        else if (availablePins.isEmpty())
            Text("Pin a transfer in its Details.", style = MaterialTheme.typography.bodySmall)
        if (unavailableReview.isNotEmpty()) {
            val reviewed = unavailableReview
            Text("Remove these unavailable shortcuts from the pinned list?")
            LocalTransferConfirmationActions(
                confirmLabel = "Unpin unavailable transfers", cancelLabel = "Cancel", enabled = !busy,
                onConfirm = {
                    change("Unavailable transfers unpinned.") {
                        it.removePinned(reviewed) { reviewed.none { key -> currentResolve(key) != null } }
                    }
                },
                onCancel = { unavailableReview = emptyList() }
            )
        } else if (unavailablePins.isNotEmpty()) {
            TextButton(onClick = { unavailableReview = unavailablePins }, enabled = !busy, modifier = target) {
                Text("Review unavailable pins…")
            }
        }

        Text("Recent transfers", style = MaterialTheme.typography.labelLarge)
        ShortcutRows(availableRecent, label, busy) { key -> if (currentResolve(key) != null) onOpen(key) }
        if (availableRecent.isEmpty()) {
            Text(if (items.recent.isEmpty()) "No recently opened transfers." else "Recent transfers are unavailable.",
                style = MaterialTheme.typography.bodySmall)
        }
        if (items.recent.isNotEmpty()) {
            TextButton(onClick = { change("Recent transfers cleared.", TransferShortcuts::clearRecents) },
                enabled = !busy, modifier = target) { Text("Clear recent transfers") }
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
                    Text("Info hash ${transfer.key.infoHash}", style = MaterialTheme.typography.bodySmall)
                    if (sameDisplay.count { it.key.infoHash == transfer.key.infoHash } > 1) {
                        Text("Connection ID ${transfer.key.environment.value}", style = MaterialTheme.typography.bodySmall)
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
