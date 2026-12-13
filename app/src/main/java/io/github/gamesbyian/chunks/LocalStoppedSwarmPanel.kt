package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ENABLED = "review-stopped-pieces"
private fun preferences(context: Context) = context.getSharedPreferences("local-swarm-review", Context.MODE_PRIVATE)

@Composable
internal fun LocalStoppedSwarmOption() {
    val prefs = preferences(LocalContext.current)
    var enabled by remember { mutableStateOf(prefs.getBoolean(ENABLED, false)) }
    Text("Stopped swarm comparison")
    Text("Compare verified pieces between two incomplete transfers on this device. Only jobs you select are checked. No automatic merging or copying.")
    OutlinedButton(onClick = {
        enabled = !enabled
        prefs.edit().putBoolean(ENABLED, enabled).apply()
    }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (enabled) "Turn off stopped swarm comparison" else "Allow stopped swarm comparison")
    }
}

@Composable
internal fun LocalStoppedSwarmPanel(observation: UnifiedTransferObservation, owner: DetailCopyOwner) {
    val prefs = preferences(LocalContext.current)
    if (!prefs.getBoolean(ENABLED, false) || observation.key.environment != EnvironmentSnapshots.LOCAL ||
        observation.started != false || observation.localRegistration.isNullOrBlank()) return
    val engine = LocalEngineHolder.current() ?: return
    val allowed by rememberUpdatedState(owner.current)
    key(observation.key, observation.localRegistration, engine, owner.generation) {
        var expanded by remember { mutableStateOf(false) }
        var id by remember { mutableStateOf("") }
        var pair by remember { mutableStateOf<Pair<LocalStoppedSwarmReview.Job, LocalStoppedSwarmReview.Job>?>(null) }
        var work by remember { mutableStateOf<Job?>(null) }
        var message by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()
        val touch = Modifier.heightIn(min = 48.dp)
        fun current() = allowed() && engine === LocalEngineHolder.current() && prefs.getBoolean(ENABLED, false)
        OutlinedButton(modifier = touch, enabled = work == null, onClick = {
            expanded = !expanded
            pair = null
            message = ""
            id = ""
        }) { Text(if (expanded) "Close stopped swarm comparison" else "Compare stopped swarms") }
        if (!expanded) return@key
        Text("Use another stopped Local transfer as the source. Both jobs need one public file of equal size, up to 8 MiB each. File names alone cannot prove a match.")
        OutlinedTextField(value = id, label = { Text("Source Local transfer ID") }, singleLine = true,
            enabled = work == null, onValueChange = {
                id = it.trim().take(41)
                pair = null
                message = ""
            })
        OutlinedButton(modifier = touch, enabled = work == null && id.matches(Regex("[0-9a-fA-F]{40}")),
            onClick = {
                if (!current() || work != null) return@OutlinedButton
                val hash = id.lowercase(java.util.Locale.ROOT)
                pair = null
                message = "Checking registrations…"
                work = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val found = withContext(Dispatchers.IO) {
                            val a = engine.status(hash)?.let(LocalStoppedSwarmReview::job)
                            val b = engine.status(observation.key.identity.legacyLocator())?.let(LocalStoppedSwarmReview::job)
                            if (a == null || b == null || a.key == b.key || a.size != b.size ||
                                b.key != observation.key || b.token != observation.localRegistration) null else a to b
                        }
                        if (current()) {
                            pair = found
                            message = if (found == null) "Check both IDs, sizes and stopped states, then refresh Transfers." else ""
                        }
                    } finally { work = null }
                }
                work?.start()
            }) { Text("Review both jobs") }
        pair?.let { (source, target) ->
            Text("Source · ${source.name}\n${source.key.storedIdentity()}\n${source.place}")
            Text("Destination · ${target.name}\n${target.key.storedIdentity()}\n${target.place}")
            Text("Two reads of each file · ${source.size * 4} bytes total. Nothing will be copied, started or announced.")
            OutlinedButton(modifier = touch, enabled = work == null, onClick = {
                if (work != null || !current()) return@OutlinedButton
                message = "Checking pieces…"
                work = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val context = currentCoroutineContext()
                            LocalStoppedSwarmReview.check(engine, source, target, { context.isActive && current() }) {
                                if (context.isActive) message = "Read $it of ${source.size * 4} bytes"
                            }
                        }
                        if (current()) message = if (result == null)
                            "No reliable comparison. Check for private jobs, shared or incomplete files, changed registrations or stale piece data."
                        else "At this check, ${result.present} destination bytes were verified and ${result.missing} were missing. " +
                            "${result.pieces.size} whole missing pieces matched the source. An independent copy would need ${result.compatible} payload bytes. No bytes recovered."
                    } finally { work = null }
                }
                work?.start()
            }) { Text("Check compatible pieces") }
        }
        if (work != null) OutlinedButton(modifier = touch, onClick = {
            work?.cancel()
            message = "Comparison cancelled. Nothing was changed."
        }) { Text("Cancel comparison") }
        if (message.isNotBlank()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
