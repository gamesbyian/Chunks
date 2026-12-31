package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.engine.deviceCommand
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.foundation.layout.Row
import io.github.gamesbyian.chunks.engine.LocalPayloadRates
import io.github.gamesbyian.chunks.engine.LocalConnectionLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F05.09: an opt-in connection preset for This device. Standard is libtorrent's own defaults; the other two move
 * only the session's connection and upload-slot limits, within fixed bounds. A preset is saved only after the
 * engine reads it back, the previous one stays one tap away, and nothing is changed while a transfer is checking
 * its files. Chunks never sends benchmark traffic: the panel compares speeds it already observes.
 */
internal enum class LocalConnectionPreset(private val labelMessage: Message, val limits: LocalConnectionLimits, private val reasonMessage: Message) {
    STANDARD(message("common.standard", "Standard"), LocalConnectionLimits(200, 8), message("local_connection_tuning.libtorrents_own_defaults",
        "libtorrent's own defaults.")),
    LIGHTER(message("local_connection_tuning.lighter_on_this_device", "Lighter on this device"), LocalConnectionLimits(60, 4),
        message("local_connection_tuning.fewer_connections_and_upload_slots_less_battery",
            "Fewer connections and upload slots: less battery, memory and router load. Large swarms are usually slower.")),
    MORE(message("common.more_connections", "More connections"), LocalConnectionLimits(400, 12),
        message("local_connection_tuning.more_connections_and_upload_slots_can_help",
            "More connections and upload slots: can help large swarms on fast Wi-Fi, and uses more battery and memory."));
    val label: String get() = labelMessage.text
    val reason: String get() = reasonMessage.text

    companion object {
        fun of(name: String?) = entries.firstOrNull { it.name == name }
    }
}

internal interface LocalConnectionPresetJournal {
    /** The verified preset and the one before it; Standard when nothing was chosen. */
    fun read(): Pair<LocalConnectionPreset, LocalConnectionPreset?>
    fun write(current: LocalConnectionPreset, previous: LocalConnectionPreset?): Boolean
}

internal class LocalConnectionPresetStore(context: Context) : LocalConnectionPresetJournal {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_local_connection_preset_v1", Context.MODE_PRIVATE)
    override fun read() = (LocalConnectionPreset.of(prefs.getString(K_CURRENT, null)) ?: LocalConnectionPreset.STANDARD) to
        LocalConnectionPreset.of(prefs.getString(K_PREVIOUS, null))
    override fun write(current: LocalConnectionPreset, previous: LocalConnectionPreset?) =
        prefs.edit().putString(K_CURRENT, current.name).putString(K_PREVIOUS, previous?.name).commit()
    private companion object { const val K_CURRENT = "current"; const val K_PREVIOUS = "previous" }
}

/** The two engine calls tuning needs, so a refused readback can be tested. */
internal interface LocalConnectionLimitsAccess {
    fun read(): LocalConnectionLimits
    fun write(limits: LocalConnectionLimits): LocalConnectionLimits
}

internal fun LocalTorrentEngine.connectionAccess() = object : LocalConnectionLimitsAccess {
    override fun read() = connectionLimits()
    override fun write(limits: LocalConnectionLimits) = setConnectionLimits(limits)
}

internal object LocalConnectionTuning {
    sealed interface Result {
        data class Applied(val before: LocalConnectionLimits, val after: LocalConnectionLimits) : Result
        data class Refused(val reason: String) : Result
    }

    /** At engine start: only a saved, previously verified preset other than Standard is applied. */
    fun apply(engine: LocalTorrentEngine, store: LocalConnectionPresetJournal) {
        val (current, _) = store.read()
        if (current != LocalConnectionPreset.STANDARD) engine.setConnectionLimits(current.limits)
    }

    fun choose(engine: LocalConnectionLimitsAccess?, store: LocalConnectionPresetJournal, preset: LocalConnectionPreset,
               observed: List<LocalTransferStatus>?): Result = deviceCommand(TransferActionKind.CLIENT_CONNECTION, { result: Result ->
        if (result is Result.Applied) TransferActionResult.VERIFIED else TransferActionResult.UNCERTAIN
    }) { chooseNow(engine, store, preset, observed) }

    private fun chooseNow(engine: LocalConnectionLimitsAccess?, store: LocalConnectionPresetJournal, preset: LocalConnectionPreset,
                          observed: List<LocalTransferStatus>?): Result {
        if (engine == null || observed == null)
            return Result.Refused(tr("local_connection_tuning.the_local_engine_is_not_running_so",
                "The local engine is not running, so nothing was changed."))
        if (observed.any { it.state == LocalTransferState.CHECKING })
            return Result.Refused(tr("local_connection_tuning.a_transfer_is_checking_its_files_change",
                "A transfer is checking its files. Change this once the check has finished."))
        val (current, previous) = store.read()
        if (preset == current) return Result.Refused(tr("local_connection_tuning.is_already_in_use",
            "{presetLabel} is already in use.",
            preset.label))
        val before = engine.read()
        val requested = preset.limits.copy(rateBased = before.rateBased)
        val after = engine.write(requested)
        if (after != requested) {
            // The engine did not take it: put back what it had, and keep the saved choice as it was.
            runCatching { engine.write(before) }
            return Result.Refused(tr("local_connection_tuning.the_engine_reported_connections_and_upload_slots",
                "The engine reported {connections} connections and {unchokeSlots} upload slots instead, so nothing was saved.",
                after.connections, after.unchokeSlots))
        }
        if (!store.write(preset, current)) {
            runCatching { engine.write(before) }
            return Result.Refused(tr("local_connection_tuning.the_choice_could_not_be_saved_so",
                "The choice could not be saved, so the engine was set back."))
        }
        return Result.Applied(before, after)
    }

    fun describe(limits: LocalConnectionLimits) = if (limits.rateBased)
        tr("local_connection_tuning.connections_rate_based_upload_slots_fixed_preset",
            "{connections} connections, rate-based upload slots (fixed preset of {unchokeSlots} inactive)",
            limits.connections, limits.unchokeSlots)
    else tr("local_connection_tuning.connections_upload_slots",
        "{connections} connections, {unchokeSlots} upload slots",
        limits.connections, limits.unchokeSlots)
}

/** Total observed payload rates across running transfers, sampled only while the panel is open. */
internal class LocalRateSampler(private val windowMs: Long = 60_000) {
    data class Sample(val at: Long, val down: Long, val up: Long)
    private val samples = ArrayDeque<Sample>()
    var changedAt: Long? = null
        private set
    private var beforeChange: Pair<Long, Long>? = null
    private var beforeSeconds = 0L

    fun add(at: Long, rates: LocalPayloadRates) {
        samples.addLast(Sample(at, rates.downloadBytesPerSecond, rates.uploadBytesPerSecond))
        while (samples.isNotEmpty() && at - samples.first().at > windowMs && changedAt == null) samples.removeFirst()
        while (samples.size > 2_000) samples.removeFirst()
    }

    fun markChange(at: Long) {
        val before = samples.filter { it.at <= at }
        beforeChange = if (before.size >= 3) before.average() else null
        beforeSeconds = if (before.isEmpty()) 0 else (at - before.first().at) / 1000
        samples.clear(); changedAt = at
    }

    private fun List<Sample>.average() = sumOf { it.down } / size to sumOf { it.up } / size

    /** Null until there are enough samples on both sides of the change. */
    fun comparison(): String? {
        val before = beforeChange ?: return null
        if (samples.size < 3) return null
        val after = samples.average()
        val seconds = (samples.last().at - samples.first().at) / 1000
        return tr("local_connection_tuning.observed_on_this_screen_in_the_s",
            "Observed on this screen: ↓ {beforeFirst} ↑ {second} in the {beforeSeconds} s before the change; ↓ {afterFirst} ↑ " +
            "{second2} in the {seconds} s since. Speeds also change with the swarm, so compare over a few minutes.",
            rate(before.first), rate(before.second), beforeSeconds, rate(after.first), rate(after.second), seconds)
    }

    private fun rate(bytesPerSecond: Long): String = when {
        bytesPerSecond < 1024 -> "$bytesPerSecond B/s"
        bytesPerSecond < 1024 * 1024 -> "${bytesPerSecond / 1024} KiB/s"
        else -> String.format(java.util.Locale.ROOT, "%.1f MiB/s", bytesPerSecond / 1048576.0)
    }
}

internal interface LocalConnectionPort {
    fun read(): Pair<LocalConnectionPreset, LocalConnectionPreset?>
    fun limits(): LocalConnectionLimits?
    fun payloadRates(): LocalPayloadRates?
    fun choose(preset: LocalConnectionPreset): LocalConnectionTuning.Result
}

internal class EngineLocalConnectionPort(private val context: Context) : LocalConnectionPort {
    private val store = LocalConnectionPresetStore(context)
    override fun read() = store.read()
    override fun limits() = LocalEngineHolder.current()?.connectionLimits()
    override fun payloadRates() = LocalEngineHolder.current()?.payloadRates()
    override fun choose(preset: LocalConnectionPreset): LocalConnectionTuning.Result {
        val current = LocalEngineHolder.current()
        return LocalConnectionTuning.choose(current?.connectionAccess(), store, preset, current?.baseInventory())
    }
}

@Composable
internal fun LocalConnectionPresetOptions(
    portFactory: (Context) -> LocalConnectionPort = ::EngineLocalConnectionPort,
    clock: () -> Long = System::currentTimeMillis,
    sampleEveryMs: Long = 2_000,
    reviewVisible: () -> Boolean = { true }
) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val sampler = remember { LocalRateSampler() }
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<Pair<LocalConnectionPreset, LocalConnectionPreset?>?>(null) }
    var limits by remember { mutableStateOf<LocalConnectionLimits?>(null) }
    var comparison by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var sampleRevision by remember { mutableIntStateOf(0) }
    var copying by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    suspend fun <T> io(fallback: T, work: () -> T): T = withContext(Dispatchers.IO) {
        try { work() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { fallback }
    }
    LaunchedEffect(Unit) {
        saved = io(null) { port.read() }
        while (true) {
            if (!busy) {
                val revision = sampleRevision
                val read = io(null) { port.limits() to port.payloadRates() }
                if (!busy && revision == sampleRevision) {
                    limits = read?.first
                    read?.second?.let { sampler.add(clock(), it) }
                    comparison = sampler.comparison()
                }
            }
            delay(sampleEveryMs)
        }
    }
    fun choose(preset: LocalConnectionPreset) {
        busy = true
        sampleRevision++
        message = null
        scope.launch {
            val result = io<LocalConnectionTuning.Result>(LocalConnectionTuning.Result.Refused(tr("common.the_change_could_not_be_made",
                "The change could not be made."))) {
                port.choose(preset) }
            message = when (result) {
                is LocalConnectionTuning.Result.Applied -> {
                    sampler.markChange(clock())
                    comparison = null
                    tr("local_connection_tuning.is_in_use_before_now_as_the",
                        "{presetLabel} is in use: {before} before, {after} now, as the engine reports.",
                        preset.label, LocalConnectionTuning.describe(result.before), LocalConnectionTuning.describe(result.after))
                }
                is LocalConnectionTuning.Result.Refused -> result.reason
            }
            saved = io(saved) { port.read() }
            limits = io(limits) { port.limits() }
            busy = false
        }
    }
    Column(Modifier.fillMaxWidth().testTag(CONNECTION_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("common.connections", "Connections"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(tr("local_connection_tuning.optional_standard_keeps_libtorrents_defaults_chunks_does",
            "Optional. Standard keeps libtorrent's defaults. Chunks does not run speed tests; it only compares speeds it already sees " +
            "while this screen is open."), style = MaterialTheme.typography.bodySmall)
        if (limits?.rateBased == true) Text(tr("local_connection_tuning.rate_based_upload_slots_are_active_presets",
            "Rate-based upload slots are active. Presets change the connection limit and store a fixed slot count for when fixed " +
            "slots are enabled again."))
        val choice = saved
        val current = limits
        if (choice != null && current != null) {
            val line = tr("local_connection_tuning.the_engine_now_uses",
                "The engine now uses {current}.",
                LocalConnectionTuning.describe(current))
            val report = tr("local_connection_tuning.saved_preset", "Saved preset · {choiceFirstLabel}\n{line}", choice.first.label, line)
            val stillDisplayed = { reviewVisible() && !busy && saved == choice && limits == current }
            val clipboard = rememberInformationClipboard(choice to current, sensitive = true, authorized = stillDisplayed)
            SelectableInformation(clipboard) {
                Text(line, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$CONNECTION_TAG.current"))
            }
            OutlinedButton(onClick = {
                if (copying || !stillDisplayed()) return@OutlinedButton
                copying = true
                scope.launch {
                    try {
                        val checked = io(null) {
                            val stored = port.read()
                            val live = port.limits()
                            (stored to live).takeIf { port.read() == stored }
                        }
                        if (stillDisplayed()) {
                            if (checked != null && checked.first == choice && checked.second == current) {
                                clipboard.copy(report)
                            } else {
                                limits = checked?.second
                                checked?.first?.let { saved = it }
                                message = tr("local_connection_tuning.the_current_connection_limits_need_a_fresh",
                                    "The current connection limits need a fresh reading.")
                            }
                        }
                    } finally {
                        copying = false
                    }
                }
            }, enabled = !busy && !copying, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("local_connection_tuning.copy_current_connection_limits", "Copy current connection limits"))
            }
        } else if (current != null) {
            Text(tr("local_connection_tuning.the_engine_now_uses",
                "The engine now uses {current}.",
                LocalConnectionTuning.describe(current)),
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$CONNECTION_TAG.current"))
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            LocalConnectionPreset.entries.forEach { preset ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = choice?.first == preset,
                    enabled = choice != null && !busy, role = Role.RadioButton, onClick = { choose(preset) })
                    .testTag("$CONNECTION_TAG.${preset.name.lowercase()}"), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton("LocalConnectionTuning.1", selected = choice?.first == preset, onClick = null, modifier = Modifier.padding(end = 10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(preset.label + " · " + LocalConnectionTuning.describe(preset.limits), style = MaterialTheme.typography.bodyMedium)
                        Text(preset.reason, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        PeerTuningOptions()
        val previous = choice?.second
        if (previous != null && previous != choice.first) OutlinedButton(onClick = { choose(previous) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$CONNECTION_TAG.revert")) {
            Text(tr("local_connection_tuning.go_back_to", "Go back to {previousLabel}", previous.label))
        }
        comparison?.let { shown ->
            val clipboard = rememberInformationClipboard(shown, sensitive = true) { reviewVisible() && !busy && comparison == shown }
            SelectableInformation(clipboard) {
                Text(shown, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("$CONNECTION_TAG.compare"))
            }
        }
        message?.let { shown ->
            val clipboard = rememberInformationClipboard(shown, sensitive = true) { reviewVisible() && !busy && message == shown }
            SelectableInformation(clipboard) {
                Text(shown, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$CONNECTION_TAG.message"))
            }
        }
    }
}

internal const val CONNECTION_TAG = "chunks.options.connection_preset"
