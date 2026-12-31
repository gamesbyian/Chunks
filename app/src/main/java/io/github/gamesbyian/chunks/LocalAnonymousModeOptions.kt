package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** O224 anonymous mode: the saved choice, the running engine's readback and the confirmed change. */
internal interface LocalAnonymousModePort {
    fun saved(): Boolean
    /** Null when no engine is running or its setting cannot be read. */
    fun engine(): Boolean?
    fun choose(enabled: Boolean): Boolean
}

internal class EngineLocalAnonymousModePort(private val context: Context) : LocalAnonymousModePort {
    override fun saved() = LocalEngineHolder.anonymousModePreferred(context)
    override fun engine() = LocalEngineHolder.current()?.anonymousMode()
    override fun choose(enabled: Boolean) = LocalEngineHolder.setAnonymousModePreferred(context, enabled)
}

internal const val ANONYMOUS_MODE_TAG = "chunks.options.anonymous_mode"

/**
 * What libtorrent anonymous mode does on the shipped engine, as observed by
 * LocalAnonymousModeEngineTest from a separate peer and a tracker. It is not anonymity.
 */
internal val ANONYMOUS_MODE_EXPLANATION: String get() =
    tr("local_anonymous_mode_options.optional_off_by_default_this_devices_engine",
        "Optional, off by default. This device's engine stops telling peers its version and sends public trackers a generic user " +
        "agent instead of its own. It does not hide your IP address, and it is not anonymity: peers and trackers can still tell from " +
        "its peer ID that it is a libtorrent client. Trackers of private torrents still receive the normal user agent, because many " +
        "private trackers require it. Changes apply to connections and announces made afterwards. To hide your address, use VPN " +
        "required or a peer proxy.")

@Composable
internal fun LocalAnonymousModeOptions(portFactory: (Context) -> LocalAnonymousModePort = ::EngineLocalAnonymousModePort) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<Boolean?>(null) }
    var engine by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    suspend fun read() = withContext(Dispatchers.IO) {
        runCatching { port.saved() }.getOrNull() to runCatching { port.engine() }.getOrNull()
    }
    LaunchedEffect(Unit) { read().let { (s, e) -> saved = s; engine = e } }
    Column(Modifier.fillMaxWidth().testTag(ANONYMOUS_MODE_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("common.anonymous_mode", "Anonymous mode"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(ANONYMOUS_MODE_EXPLANATION, style = MaterialTheme.typography.bodySmall)
        val current = saved
        if (current != null) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$ANONYMOUS_MODE_TAG.toggle")
                .toggleable(value = current, enabled = !busy, role = Role.Switch, onValueChange = { wanted ->
                    busy = true; message = null
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { runCatching { port.choose(wanted) }.getOrDefault(false) }
                        val (s, e) = read()
                        saved = s; engine = e; busy = false
                        message = if (ok) null else tr("local_anonymous_mode_options.the_engine_did_not_confirm_the_change",
                            "The engine did not confirm the change, so the saved choice was kept{detail}.",
                            if (s != null) tr("local_anonymous_mode_options.on", " ({s, select, yes {on} other {off}})", s) else "")
                    }
                }), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("local_anonymous_mode_options.use_anonymous_mode", "Use anonymous mode"), Modifier.weight(1f).padding(end = 8.dp))
                ChunksSwitch(identity = "anonymous-mode", checked = current, onCheckedChange = null, enabled = !busy)
            }
            Text(localAnonymousModeStatus(current, engine), style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("$ANONYMOUS_MODE_TAG.status"))
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$ANONYMOUS_MODE_TAG.message")) }
    }
}

internal fun localAnonymousModeStatus(saved: Boolean, engine: Boolean?): String {
    val choice = tr("local_anonymous_mode_options.saved_on", "Saved: {saved, select, yes {on} other {off}}.", saved)
    return when (engine) {
        null -> tr("local_anonymous_mode_options.the_engine_is_not_running_it_applies",
            "{choice} The engine is not running; it applies when the engine starts.",
            choice)
        saved -> tr("local_anonymous_mode_options.the_running_engine_reports_it_on",
            "{choice} The running engine reports it {engine, select, yes {on} other {off}}.",
            choice, engine)
        else -> tr("local_anonymous_mode_options.the_running_engine_reports_it_on_restart",
            "{choice} The running engine reports it {engine, select, yes {on} other {off}}; restart this device's engine to apply it.",
            choice, engine)
    }
}
