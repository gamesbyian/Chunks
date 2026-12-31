package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import io.github.gamesbyian.chunks.l10n.tr

private enum class HistoryAction { LOAD, SAVE, FORGET, IDLE }

@Composable
internal fun AtomMatchControls(url: String, expectedDigest: () -> String?, enabled: Boolean,
                               checked: Pair<String, Instant>?, current: () -> Boolean) {
    if (publicAtomAddress(url) == null) return
    val context = LocalContext.current.applicationContext
    val active by rememberUpdatedState(current)
    val expected by rememberUpdatedState(expectedDigest)
    var previous by remember(url) { mutableStateOf<Instant?>(null) }
    var message by remember(url, checked) { mutableStateOf("") }
    var action by remember(url, checked) { mutableStateOf(HistoryAction.LOAD) }
    LaunchedEffect(url, checked, action) {
        if (action == HistoryAction.IDLE) return@LaunchedEffect
        val operation = action
        val last = previous
        val result = withContext(Dispatchers.IO) {
            val digest = expected() ?: return@withContext null
            val folder = context.noBackupFilesDir
            if (!active()) return@withContext null
            val ok = when (operation) {
                HistoryAction.SAVE -> checked != null && checked.first == digest &&
                    AtomMatchHistory.remember(folder, url, digest, checked.second)
                HistoryAction.FORGET -> last != null && AtomMatchHistory.forget(folder, url, digest, last)
                else -> true
            }
            AtomMatchHistory.read(folder, url, digest) to ok
        }
        if (active()) {
            previous = result?.first
            message = if (result?.second == true) "" else tr("create.atom_match_controls.could_not_confirm_local_history",
                "Could not confirm local history.")
        }
        action = HistoryAction.IDLE
    }
    previous?.let {
        Text(tr("create.atom_match_controls.last_saved_public_match_for_this_exact",
            "Last saved public match for this exact export and URL · {value}. Current reachability and seeding are unknown.",
            it))
        OutlinedButton({ action = HistoryAction.FORGET }, Modifier.heightIn(min = 48.dp),
            enabled = enabled && action == HistoryAction.IDLE) { Text(tr("create.atom_match_controls.forget_saved_match",
                "Forget saved match")) }
    }
    if (checked != null && checked.second != previous) {
        OutlinedButton({ action = HistoryAction.SAVE }, Modifier.heightIn(min = 48.dp),
            enabled = enabled && action == HistoryAction.IDLE) { Text(tr("create.atom_match_controls.remember_this_match_on_this_device",
                "Remember this match on this device")) }
    }
    if (message.isNotEmpty()) Text(message)
}
