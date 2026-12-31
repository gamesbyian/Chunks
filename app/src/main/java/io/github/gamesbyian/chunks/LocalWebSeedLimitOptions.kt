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
import io.github.gamesbyian.chunks.engine.LocalWebSeedLimit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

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
        val (applied, latest) = withContext(Dispatchers.IO) {
            val saved = if (before == null || target == null) false else try {
                LocalEngineHolder.changeWebSeedLimit(app, before, target)
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { false }
            val observed = try { LocalEngineHolder.webSeedReview(app) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            saved to observed
        }
        observed = latest
        confirmedTarget = null
        draft = latest?.saved?.toString().orEmpty()
        notice = when {
            latest == null -> tr("local_web_seed_limit_options.web_seed_limit_unavailable", "Web seed limit unavailable.")
            target == null -> ""
            applied && latest.saved == target && latest.editable -> tr("local_web_seed_limit_options.web_seed_limit_saved",
                "Web seed limit saved.")
            else -> tr("local_web_seed_limit_options.change_unconfirmed_check_the_current_settings_before",
                "Change unconfirmed. Check the current settings before trying again.")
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
            Text(tr("local_web_seed_limit_options.saved_per_transfer", "Saved · {saved} per transfer", current.saved))
            Text(when {
                current.engine == null -> tr("local_web_seed_limit_options.engine_stopped_the_limit_applies_at_next",
                    "Engine stopped. The limit applies at next start.")
                current.running == null -> tr("local_web_seed_limit_options.running_limit_unavailable", "Running limit unavailable.")
                else -> tr("local_web_seed_limit_options.running_per_transfer", "Running · {running} per transfer", current.running)
            })
            Text(tr("local_web_seed_limit_options.each_local_transfer_can_use_several_web",
                "Each Local transfer can use several web servers. Lowering this limit leaves open connections in place."))
            if (!current.editable) Text(tr("local_web_seed_limit_options.the_saved_and_running_settings_could_not",
                "The saved and running settings could not be matched. Refresh to check again."))
            else if (target != null) {
                Text(tr("local_web_seed_limit_options.change_the_web_seed_limit_from_to",
                    "Change the web seed limit from {saved} to {target} per transfer?",
                    current.saved, target),
                    Modifier.semantics { heading() })
                Text(tr("local_web_seed_limit_options.this_affects_future_connections_for_every_local",
                    "This affects future connections for every Local transfer. More servers may see your address and requested files. " +
                    "This does not change the mirror list or start a transfer."))
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button(onClick = {
                        busy = true
                        scope.launch { refresh(current, target) }
                    }, enabled = !busy, modifier = place) { Text(tr("local_web_seed_limit_options.apply_web_seed_limit",
                        "Apply web seed limit")) }
                    TextButton(onClick = { confirmedTarget = null }, enabled = !busy, modifier = place) { Text(tr("common.cancel", "Cancel")) }
                }
            } else {
                val value = draft.toIntOrNull()?.takeIf { it in LocalWebSeedLimit.range && it.toString() == draft }
                OutlinedTextField(value = draft, onValueChange = { draft = it; notice = "" },
                    label = { Text(tr("local_web_seed_limit_options.connections_per_transfer", "Connections per transfer")) }, singleLine = true, enabled = !busy,
                    supportingText = { Text(tr("local_web_seed_limit_options.1_to_20_native_default_3", "1 to 20 · Native default 3")) }, isError = value == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("local.webSeedLimit.value"))
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    TextButton(onClick = { draft = LocalWebSeedLimit.DEFAULT.toString(); notice = "" },
                        enabled = !busy, modifier = place) { Text(tr("local_web_seed_limit_options.use_web_seed_default",
                            "Use web seed default")) }
                    if (value != null && value != current.saved) Button(onClick = { confirmedTarget = value },
                        enabled = !busy, modifier = place) { Text(tr("local_web_seed_limit_options.review_web_seed_limit",
                            "Review web seed limit")) }
                }
            }
        }
        if (!busy && target == null) TextButton(onClick = {
            busy = true
            scope.launch { refresh() }
        }) { Text(tr("local_web_seed_limit_options.refresh_web_seed_limit", "Refresh web seed limit")) }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
