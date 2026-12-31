package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.model.LocalNetworkIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** What Android says about the default network without a location permission: never its name. */
internal enum class LocalNetworkKind(private val labelMessage: Message) {
    METERED(message("local_network_speed_limits.mobile_data_or_another_metered_network", "Mobile data or another metered network")),
    UNMETERED(message("local_network_speed_limits.unmetered_network_such_as_home_wi_fi", "Unmetered network, such as home Wi-Fi")),
    VPN(Message { "VPN" });
    val label: String get() = labelMessage.text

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
        var download = base.downloadBytesPerSecond
        var upload = base.uploadBytesPerSecond
        for ((kind, limit) in caps) if (now == null || kind in now) {
            download = tighter(download, limit.downloadBytesPerSecond)
            upload = tighter(upload, limit.uploadBytesPerSecond)
        }
        return if (download == base.downloadBytesPerSecond && upload == base.uploadBytesPerSecond) base
        else LocalRateLimits(download, upload)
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

@Composable
internal fun LocalNetworkSpeedEditor(current: LocalSpeedStatus?, read: () -> LocalSpeedStatus,
                                     observed: (LocalSpeedStatus) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    if (current == null) return Text(tr("local_network_speed_limits.reading_limits_by_network", "Reading limits by network…"))
    fun save(proposed: LocalNetworkSpeedLimits) {
        if (saving) return
        saving = true
        feedback = null
        scope.launch {
            try {
                val (confirmed, sample) = withContext(Dispatchers.IO) {
                    LocalEngineHolder.saveNetworkSpeed(context, current.networkLimits, proposed) to read()
                }
                observed(sample)
                feedback = if (confirmed) tr("local_network_speed_limits.limits_by_network_saved", "Limits by network saved.") else
                    tr("local_network_speed_limits.the_limits_could_not_be_confirmed_review",
                        "The limits could not be confirmed. Review the current settings before trying again.")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                feedback = tr("local_network_speed_limits.the_outcome_is_uncertain_review_the_current",
                    "The outcome is uncertain. Review the current settings before trying again.")
            } finally { saving = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("local_network_speed_limits.lower_limits_for_transfers_on_this_device",
            "Lower limits for transfers on this device, by the kind of network Android reports. They only lower the normal or " +
            "calendar limits. If more than one kind fits, or Android reports no network, the lowest limits apply. Remote clients are " +
            "not affected."), style = MaterialTheme.typography.bodySmall)
        val saved = current.networkLimits
        if (saved == null) {
            Text(tr("local_network_speed_limits.the_stored_limits_by_network_are_unreadable",
                "The stored limits by network are unreadable."))
            OutlinedButton(onClick = { save(LocalNetworkSpeedLimits()) }, enabled = !saving,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_network_speed_limits.clear_unreadable_limits_by_network",
                    "Clear unreadable limits by network")) }
        } else {
            Text(tr("local_network_speed_limits.network_now",
                "Network now: {networks}",
                (current.networks?.joinToString(", ") { it.label } ?: tr("common.not_reported", "not reported"))),
                style = MaterialTheme.typography.bodySmall)
            Text(when {
                !current.hasLiveEngine -> tr("common.limits_take_effect_when_the_local_engine",
                    "Limits take effect when the Local engine starts.")
                current.liveLimits == null -> tr("common.the_local_engines_current_speed_limits_could",
                    "The Local engine's current speed limits could not be read.")
                current.liveLimits != current.expectedLimits -> tr("local_network_speed_limits.the_engine_has_not_confirmed_these_limits",
                    "The engine has not confirmed these limits yet. {speedLimitSummary}",
                    speedLimitSummary(current.liveLimits))
                else -> speedLimitSummary(current.liveLimits)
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
        CalendarField(tr("local_network_speed_limits.download_kib_s", "{kindLabel}: download (KiB/s)", kind.label), down, !saving) { drafts = drafts + (kind to (it to up)) }
        CalendarField(tr("local_network_speed_limits.upload_kib_s", "{kindLabel}: upload (KiB/s)", kind.label), up, !saving) { drafts = drafts + (kind to (down to it)) }
    }
    Text(tr("local_network_speed_limits.a_blank_rate_adds_no_limit", "A blank rate adds no limit."), style = MaterialTheme.typography.bodySmall)
    if (proposed == null) Text(tr("local_network_speed_limits.enter_valid_rates", "Enter valid rates."), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { proposed?.let(save) }, enabled = !saving && proposed != null && proposed != saved,
        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_network_speed_limits.save_limits_by_network", "Save limits by network")) }
}
