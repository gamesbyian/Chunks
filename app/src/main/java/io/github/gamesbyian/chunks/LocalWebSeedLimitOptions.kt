package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalWebSeedLimit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class WebSeedLimitReview(val saved: Int, val engine: LocalTorrentEngine?, val running: Int?) {
    val editable get() = if (engine == null) running == null else saved == running
}

@Composable
internal fun LocalWebSeedLimitOptions(modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var observed by remember { mutableStateOf<WebSeedLimitReview?>(null) }
    var draft by remember { mutableStateOf("") }
    var confirmedTarget by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }

    suspend fun refresh(before: WebSeedLimitReview? = null, target: Int? = null) {
        val applied = withContext(Dispatchers.IO) {
            if (before == null || target == null) false else try {
                LocalEngineHolder.changeWebSeedLimit(app, before, target)
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { false }
        }
        val latest = withContext(Dispatchers.IO) {
            try { LocalEngineHolder.webSeedReview(app) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        observed = latest
        confirmedTarget = null
        draft = latest?.saved?.toString().orEmpty()
        notice = when {
            latest == null -> "Web seed limit unavailable."
            target == null -> ""
            applied && latest.saved == target && latest.editable -> "Web seed limit saved."
            else -> "Change unconfirmed. Check the current settings before trying again."
        }
        busy = false
    }
    LaunchedEffect(app) { refresh() }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(SettingsRegistry.localWebSeedLimit.label, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium)
        val current = observed
        val target = confirmedTarget
        if (current != null) {
            Text("Saved · ${current.saved} per transfer")
            Text(when {
                current.engine == null -> "Engine stopped. The limit applies at next start."
                current.running == null -> "Running limit unavailable."
                else -> "Running · ${current.running} per transfer"
            })
            Text("Each Local transfer can use several web servers. Lowering this limit leaves open connections in place.")
            if (!current.editable) Text("The saved and running settings could not be matched. Refresh to check again.")
            else if (target != null) {
                Text("Change the web seed limit from ${current.saved} to $target per transfer?",
                    Modifier.semantics { heading() })
                Text("This affects future connections for every Local transfer. More servers may see your address " +
                    "and requested files. This does not change the mirror list or start a transfer.")
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button(onClick = {
                        busy = true
                        scope.launch { refresh(current, target) }
                    }, enabled = !busy, modifier = place) { Text("Apply web seed limit") }
                    TextButton(onClick = { confirmedTarget = null }, enabled = !busy, modifier = place) { Text("Cancel") }
                }
            } else {
                val value = draft.toIntOrNull()?.takeIf { it in LocalWebSeedLimit.range && it.toString() == draft }
                OutlinedTextField(value = draft, onValueChange = { draft = it; notice = "" },
                    label = { Text("Connections per transfer") }, singleLine = true, enabled = !busy,
                    supportingText = { Text("1 to 20 · Native default 3") }, isError = value == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("local.webSeedLimit.value"))
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    TextButton(onClick = { draft = LocalWebSeedLimit.DEFAULT.toString(); notice = "" },
                        enabled = !busy, modifier = place) { Text("Use web seed default") }
                    if (value != null && value != current.saved) Button(onClick = { confirmedTarget = value },
                        enabled = !busy, modifier = place) { Text("Review web seed limit") }
                }
            }
        }
        if (!busy && target == null) TextButton(onClick = {
            busy = true
            scope.launch { refresh() }
        }) { Text("Refresh web seed limit") }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
