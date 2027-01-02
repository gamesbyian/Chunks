package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the pin of one transfer shows and can do now. */
internal class TransferPin(
    val pinned: Boolean,
    /** A change is being saved, or the pins are still being read. */
    val busy: Boolean,
    /** Why it can't be changed now. Pressing it then only says this. */
    val problem: String?,
    val toggle: () -> Unit
)

/**
 * The pins as they are stored, for Details and for the list. Both show the same stored pins, so a change made in one is
 * seen in the other. Nothing counts as pinned or unpinned before it is saved.
 */
internal class TransferPins(private val context: Context, private val scope: CoroutineScope) {
    private var stored by mutableStateOf<TransferShortcuts.Snapshot?>(null)
    private var read by mutableStateOf(false)
    private var saving by mutableStateOf<Set<UnifiedTransferKey>>(emptySet())

    suspend fun follow() = TransferShortcuts(context).observe().collect { stored = it; read = true }

    /** The pin of exactly [row]. [authorized] is asked again when it is saved; [failed] hears why nothing changed. */
    fun of(row: UnifiedTransferObservation, authorized: () -> Boolean, failed: (String) -> Unit): TransferPin {
        val pins = stored?.pins
        val pinned = pins != null && row.key in pins
        val problem = when {
            !canPin(row) -> tr("transfer_pins.needs_the_torrents_details",
                "This transfer can be pinned once the torrent's details have arrived.")
            !read -> null
            pins == null -> tr("transfer_shortcut_controls.transfer_shortcuts_are_unavailable", "Transfer shortcuts are unavailable.")
            !pinned && pins.size >= TransferShortcuts.MAX_PINS ->
                tr("transfer_shortcut_controls.the_pinned_transfer_list_is_full", "The pinned transfer list is full.")
            else -> null
        }
        return TransferPin(pinned, busy = problem == null && (!read || row.key in saving), problem) {
            if (problem != null) failed(problem) else if (read) change(row.key, !pinned, authorized, failed)
        }
    }

    private fun change(key: UnifiedTransferKey, pinned: Boolean, authorized: () -> Boolean, failed: (String) -> Unit) {
        if (key in saving || !authorized()) return
        saving = saving + key
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { TransferShortcuts(context).setPinned(key, pinned, authorized).saved }
                if (!saved && authorized()) failed(tr("transfer_shortcut_controls.could_not_confirm_the_pinned_transfer",
                    "Could not confirm the pinned transfer."))
            } finally {
                saving = saving - key
            }
        }
    }

    companion object {
        /** A pin is kept for a complete identity only. */
        fun canPin(row: UnifiedTransferObservation): Boolean = row.privateRecordKey != null && row.metadataPending != true
    }
}

@Composable
internal fun rememberTransferPins(): TransferPins {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val pins = remember(context, scope) { TransferPins(context, scope) }
    LaunchedEffect(pins) { pins.follow() }
    return pins
}
