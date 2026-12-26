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

private enum class HistoryAction { LOAD, SAVE, FORGET, IDLE }

@Composable
internal fun AtomMatchControls(url: String, expected: () -> ByteArray?, enabled: Boolean,
                               checked: Pair<String, Instant>?, current: () -> Boolean) {
    if (publicAtomAddress(url) == null) return
    val context = LocalContext.current.applicationContext
    val active by rememberUpdatedState(current)
    val bytes by rememberUpdatedState(expected)
    var previous by remember(url) { mutableStateOf<Instant?>(null) }
    var message by remember(url, checked) { mutableStateOf("") }
    var action by remember(url, checked) { mutableStateOf(HistoryAction.LOAD) }
    LaunchedEffect(url, checked, action) {
        if (action == HistoryAction.IDLE) return@LaunchedEffect
        val operation = action
        val last = previous
        val result = withContext(Dispatchers.IO) {
            val digest = bytes()?.let { io.github.gamesbyian.chunks.storage.sha256(it) }
                ?: return@withContext null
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
            message = if (result?.second == true) "" else "Could not confirm local history."
        }
        action = HistoryAction.IDLE
    }
    previous?.let {
        Text("Last saved public match for this exact export and URL · $it. Current reachability and seeding are unknown.")
        OutlinedButton({ action = HistoryAction.FORGET }, Modifier.heightIn(min = 48.dp),
            enabled = enabled && action == HistoryAction.IDLE) { Text("Forget saved match") }
    }
    if (checked != null && checked.second != previous) {
        OutlinedButton({ action = HistoryAction.SAVE }, Modifier.heightIn(min = 48.dp),
            enabled = enabled && action == HistoryAction.IDLE) { Text("Remember this match on this device") }
    }
    if (message.isNotEmpty()) Text(message)
}
