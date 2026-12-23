package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.model.LocalNetworkIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What Android says about the default network without a location permission: never its name. */
internal enum class LocalNetworkKind(val label: String) {
    METERED("Mobile data or another metered network"),
    UNMETERED("Unmetered network, such as home Wi-Fi"),
    VPN("VPN");

    companion object {
        /** Every kind that fits now (a VPN is also metered or not), or null when there is no network to read. */
        fun observe(context: Context): Set<LocalNetworkKind>? = LocalNetworkIdentity.read(context)?.let { seen ->
            setOfNotNull(if (seen.metered == false) UNMETERED else METERED, VPN.takeIf { seen.viaVpn })
        }
    }
}

/**
 * O040 / F15.09: optional Local speed limits per kind of network. They only lower the normal or calendar limits. All
 * kinds that fit apply together; while the network is unknown every saved limit applies, so a change of network never
 * starts out faster than the person allowed. Remote clients are not affected.
 */
internal data class LocalNetworkSpeedLimits(val caps: Map<LocalNetworkKind, LocalRateLimits> = emptyMap()) {
    init { require(caps.values.none { it == LocalRateLimits() }) }

    fun cap(base: LocalRateLimits, observe: () -> Set<LocalNetworkKind>?): LocalRateLimits {
        if (caps.isEmpty()) return base
        val now = observe()
        return caps.filterKeys { now == null || it in now }.values.fold(base) { limit, next ->
            LocalRateLimits(tighter(limit.downloadBytesPerSecond, next.downloadBytesPerSecond),
                tighter(limit.uploadBytesPerSecond, next.uploadBytesPerSecond))
        }
    }

    /** Zero is unlimited. */
    private fun tighter(a: Int, b: Int) = if (a == 0) b else if (b == 0) a else minOf(a, b)
}

internal class LocalNetworkSpeedLimitStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_local_network_speed_v1", Context.MODE_PRIVATE)

    /** Null when the saved limits cannot be read. */
    fun read(): LocalNetworkSpeedLimits? = try {
        LocalNetworkSpeedLimits(LocalNetworkKind.entries.mapNotNull { kind ->
            val down = prefs.getInt(kind.name + ".down", 0)
            val up = prefs.getInt(kind.name + ".up", 0)
            require(down >= 0 && up >= 0)
            LocalRateLimits(down, up).takeIf { it != LocalRateLimits() }?.let { kind to it }
        }.toMap())
    } catch (_: RuntimeException) { null }

    fun save(limits: LocalNetworkSpeedLimits): Boolean = try {
        val edit = prefs.edit().clear()
        limits.caps.forEach { (kind, cap) ->
            edit.putInt(kind.name + ".down", cap.downloadBytesPerSecond).putInt(kind.name + ".up", cap.uploadBytesPerSecond)
        }
        edit.commit() && read() == limits
    } catch (_: RuntimeException) { false }
}

internal data class LocalNetworkSpeedStatus(
    val saved: LocalNetworkSpeedLimits?,
    val networks: Set<LocalNetworkKind>?,
    val expected: LocalRateLimits?,
    val hasLiveEngine: Boolean,
    val live: LocalRateLimits?
)

@Composable
internal fun LocalNetworkSpeedSettings() {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp).semantics {
        stateDescription = if (expanded) "Expanded" else "Collapsed"
    }) { Text(if (expanded) "Hide limits by network" else "Limits by network…") }
    if (expanded) LocalNetworkSpeedEditor()
}

@Composable
private fun LocalNetworkSpeedEditor() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<LocalNetworkSpeedStatus?>(null) }
    var saving by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context) {
        while (true) {
            status = withContext(Dispatchers.IO) { LocalEngineHolder.readNetworkSpeed(context) }
            delay(2000)
        }
    }
    val current = status ?: return Text("Reading limits by network…")
    fun save(proposed: LocalNetworkSpeedLimits) {
        if (saving) return
        saving = true
        feedback = null
        scope.launch {
            try {
                val (confirmed, read) = withContext(Dispatchers.IO) {
                    LocalEngineHolder.saveNetworkSpeed(context, current.saved, proposed) to LocalEngineHolder.readNetworkSpeed(context)
                }
                status = read
                feedback = if (confirmed) "Limits by network saved." else
                    "The limits could not be confirmed. Review the current settings before trying again."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                feedback = "The outcome is uncertain. Review the current settings before trying again."
            } finally { saving = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Lower limits for transfers on this device, by the kind of network Android reports. They only lower the " +
            "normal or calendar limits. If more than one kind fits, or Android reports no network, the lowest limits " +
            "apply. Remote clients are not affected.", style = MaterialTheme.typography.bodySmall)
        val saved = current.saved
        if (saved == null) {
            Text("The stored limits by network are unreadable.")
            OutlinedButton(onClick = { save(LocalNetworkSpeedLimits()) }, enabled = !saving,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear unreadable limits by network") }
        } else {
            Text("Network now: " + (current.networks?.joinToString(", ") { it.label } ?: "not reported"),
                style = MaterialTheme.typography.bodySmall)
            Text(when {
                !current.hasLiveEngine -> "Limits take effect when the Local engine starts."
                current.live == null -> "The Local engine's current speed limits could not be read."
                current.live != current.expected -> "The engine has not confirmed these limits yet. ${speedLimitSummary(current.live)}"
                else -> speedLimitSummary(current.live)
            }, style = MaterialTheme.typography.bodySmall)
            LocalNetworkSpeedFields(saved, saving, ::save)
        }
        feedback?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun LocalNetworkSpeedFields(saved: LocalNetworkSpeedLimits, saving: Boolean, save: (LocalNetworkSpeedLimits) -> Unit) {
    fun kib(bytes: Int?) = bytes?.takeIf { it > 0 }?.div(1024)?.toString().orEmpty()
    var drafts by remember(saved) {
        mutableStateOf(LocalNetworkKind.entries.associateWith { kind ->
            kib(saved.caps[kind]?.downloadBytesPerSecond) to kib(saved.caps[kind]?.uploadBytesPerSecond)
        })
    }
    val proposed = remember(drafts) {
        try {
            LocalNetworkSpeedLimits(drafts.mapValues { (_, text) ->
                LocalRateLimits(parseSpeedLimit(text.first) ?: -1, parseSpeedLimit(text.second) ?: -1)
            }.filterValues { it != LocalRateLimits() })
        } catch (_: RuntimeException) { null }
    }
    LocalNetworkKind.entries.forEach { kind ->
        val (down, up) = drafts.getValue(kind)
        Text(kind.label, style = MaterialTheme.typography.titleSmall)
        CalendarField("${kind.label}: download (KiB/s)", down, !saving) { drafts = drafts + (kind to (it to up)) }
        CalendarField("${kind.label}: upload (KiB/s)", up, !saving) { drafts = drafts + (kind to (down to it)) }
    }
    Text("A blank rate adds no limit.", style = MaterialTheme.typography.bodySmall)
    if (proposed == null) Text("Enter valid rates.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { proposed?.let(save) }, enabled = !saving && proposed != null && proposed != saved,
        modifier = Modifier.heightIn(min = 48.dp)) { Text("Save limits by network") }
}
