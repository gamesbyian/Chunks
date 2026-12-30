package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import io.github.gamesbyian.chunks.rpc.AdvancedSetting
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.RTorrentTransferField
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.Aria2GlobalLimits
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2TransferLimit
import io.github.gamesbyian.chunks.rpc.Aria2TransferLimits
import io.github.gamesbyian.chunks.rpc.BiglyBtLimits
import io.github.gamesbyian.chunks.rpc.BiglyLimit

internal class NativeSettingsDraft(val key: String, val value: Long)

/** Portable numeric reports only: neither the client address nor the native option dictionary
 *  enters the format. Imported values are observations, never a permission or write plan. */
internal object PortableNativeSettings {
    enum class Client(val wire: String, val title: String) {
        RTORRENT_TRANSFER("rtorrent-transfer", "rTorrent transfer limits"),
        ARIA2("aria2", "aria2 daemon"), ARIA2_TRANSFER("aria2-transfer", "aria2 transfer"), BIGLYBT("biglybt", "BiglyBT"),
        TRANSMISSION_DOWNLOADS("transmission-downloads", "Transmission download defaults"),
        QBITTORRENT_DOWNLOADS("qbittorrent-downloads", "qBittorrent download defaults"),
        DELUGE_DOWNLOADS("deluge-downloads", "Deluge download defaults"),
        RTORRENT_DOWNLOADS("rtorrent-downloads", "rTorrent download defaults"),
        TRANSMISSION_SCHEDULE("transmission-schedule", "Transmission speed schedule"),
        QBITTORRENT_SCHEDULE("qbittorrent-schedule", "qBittorrent speed schedule"),
        TRANSMISSION_DISK("transmission-disk", "Transmission disk and cache"),
        QBITTORRENT_DISK("qbittorrent-disk", "qBittorrent disk and cache"),
        DELUGE_DISK("deluge-disk", "Deluge disk and cache"),
        RTORRENT_DISK("rtorrent-disk", "rTorrent disk and cache"),
        TRANSMISSION_SEEDING("transmission-seeding", "Transmission seeding limits"),
        QBITTORRENT_SEEDING("qbittorrent-seeding", "qBittorrent seeding limits"),
        DELUGE_SEEDING("deluge-seeding", "Deluge seeding limits"),
        TRANSMISSION_NETWORK("transmission-network", "Transmission peer limits"),
        RTORRENT_NETWORK("rtorrent-network", "rTorrent peer and slot settings"),
        QBITTORRENT_NETWORK("qbittorrent-network", "qBittorrent peer and slot limits"),
        DELUGE_NETWORK("deluge-network", "Deluge peer and slot limits"),
        TRANSMISSION_QUEUE("transmission-queue", "Transmission queue"),
        QBITTORRENT_QUEUE("qbittorrent-queue", "qBittorrent queue"),
        DELUGE_QUEUE("deluge-queue", "Deluge queue"),
        LOCAL_QUEUE("local-queue", "Local Device queue"),
        RTORRENT_BANDWIDTH("rtorrent-bandwidth", "rTorrent bandwidth"),
        TRANSMISSION_BANDWIDTH("transmission-bandwidth", "Transmission bandwidth"),
        TRANSMISSION_TRANSFER("transmission-transfer", "Transmission transfer settings"),
        DELUGE_TRANSFER("deluge-transfer", "Deluge transfer settings"),
        BIGLYBT_TRANSFER("biglybt-transfer", "BiglyBT transfer"),
        QBITTORRENT_TRANSFER("qbittorrent-transfer", "qBittorrent transfer limits"),
        QBITTORRENT_BANDWIDTH("qbittorrent-bandwidth", "qBittorrent bandwidth"),
        DELUGE_BANDWIDTH("deluge-bandwidth", "Deluge bandwidth"),
        TRANSMISSION_ADVANCED("transmission-advanced", "Transmission advanced settings"),
        QBITTORRENT_ADVANCED("qbittorrent-advanced", "qBittorrent advanced settings"),
        DELUGE_ADVANCED("deluge-advanced", "Deluge advanced settings"),
        RTORRENT_ADVANCED("rtorrent-advanced", "rTorrent advanced settings")
    }
    private const val HEADER = "CHUNKS-NATIVE-SETTINGS-V1"
    const val MAX_CHARS = SettingsReportInput.MAX_CHARS

    private data class Field(val label: String, val valid: (Long) -> Boolean, val display: (Long) -> String)
    private class Section(val fields: Map<String, Field>) {
        val labels = fields.mapValues { it.value.label }
    }

    private val catalog by lazy { Client.entries.associateWith { Section(defineFields(it)) } }
    private fun fields(client: Client) = catalog.getValue(client).fields

    private fun sequencePreference() = Field("Sequential download", { it in 0L..1L }, { if (it == 1L) "On" else "Off" })

    private fun defineFields(client: Client): Map<String, Field> = when (client) {
        Client.RTORRENT_TRANSFER -> RTorrentTransferField.entries.associate { field ->
            field.method to Field(field.label, { it in field.range }, Long::toString)
        }
        Client.TRANSMISSION_DOWNLOADS, Client.QBITTORRENT_DOWNLOADS, Client.DELUGE_DOWNLOADS,
        Client.RTORRENT_DOWNLOADS ->
            PortableDownloadSettings.fields(client).associate { field ->
                field.name.lowercase() to Field(downloadsFieldName(field),
                    { it in 0L..1L }, { if (it == 1L) "On" else "Off" })
            }
        Client.TRANSMISSION_SCHEDULE, Client.QBITTORRENT_SCHEDULE -> mapOf(
            "enabled" to Field("Speed schedule", { it in 0L..1L }, { if (it == 1L) "On" else "Off" }),
            "start" to Field("Start time", { it in 0L..1439L }, { scheduleTime(it.toInt()) }),
            "end" to Field("End time", { it in 0L..1439L }, { scheduleTime(it.toInt()) }),
            "days" to Field("Schedule days", { PortableScheduleSettings.days(client, it) != null },
                { daysText(requireNotNull(PortableScheduleSettings.days(client, it))) })
        )
        Client.TRANSMISSION_DISK, Client.QBITTORRENT_DISK, Client.DELUGE_DISK, Client.RTORRENT_DISK ->
            PortableDiskSettings.fields(client).associate { field ->
                field.name.lowercase() to Field(diskFieldName(field),
                    { PortableDiskSettings.valid(client, field, it) }, { diskValueText(field, it) })
            }
        Client.TRANSMISSION_SEEDING, Client.QBITTORRENT_SEEDING, Client.DELUGE_SEEDING -> buildMap {
            put(PortableSeedingLimits.RATIO, Field("Ratio limit",
                { it == PortableSeedingLimits.OFF || it in 1L..100_000L },
                { if (it == PortableSeedingLimits.OFF) "Off" else java.math.BigDecimal.valueOf(it, 2).stripTrailingZeros().toPlainString() }))
            if (client != Client.QBITTORRENT_SEEDING)
                put(PortableSeedingLimits.STORED_RATIO, Field("Stored ratio", { it in 1L..100_000L },
                    { java.math.BigDecimal.valueOf(it, 2).stripTrailingZeros().toPlainString() }))
            if (client == Client.TRANSMISSION_SEEDING)
                put(PortableSeedingLimits.STORED_IDLE, Field("Stored idle time",
                    { it in 1..io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor.MAX_MINUTES }, { "$it minutes" }))
            fun minutes(label: String) = Field(label,
                { it == PortableSeedingLimits.OFF || it in 1..io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor.MAX_MINUTES },
                { if (it == PortableSeedingLimits.OFF) "Off" else "$it minutes" })
            if (client != Client.DELUGE_SEEDING) put(PortableSeedingLimits.IDLE, minutes("Idle limit"))
            if (client == Client.QBITTORRENT_SEEDING) put(PortableSeedingLimits.TIME, minutes("Seeding time limit"))
        }
        Client.TRANSMISSION_TRANSFER, Client.DELUGE_TRANSFER -> buildMap {
            val deluge = client == Client.DELUGE_TRANSFER
            fun count(label: String) = Field(label, { it in 1..65_535L || deluge && it == -1L },
                { if (it == -1L) "Unlimited" else it.toString() })
            put("sequential", sequencePreference())
            put("peers", count("Transfer peer limit"))
            if (deluge) {
                put("upload-slots", count("Transfer upload slots"))
                put("first-last", Field("First and last piece priority", { it in 0L..1L }, { if (it == 1L) "On" else "Off" }))
            } else {
                put("session-limits", Field("Honor session speed limits", { it in 0L..1L },
                    { if (it == 1L) "On" else "Off" }))
                put("bandwidth-priority", Field("Bandwidth priority", { it in -1L..1L }, ::bandwidthPriorityName))
            }
            val step = if (client == Client.TRANSMISSION_TRANSFER) 1000L else 1024L
            val valid: (Long) -> Boolean = { it in 0L..Int.MAX_VALUE.toLong() && it % step == 0L }
            for (direction in listOf("download", "upload")) {
                put(direction, Field("Transfer $direction limit", valid, ::bandwidthPolicy))
                if (client == Client.TRANSMISSION_TRANSFER)
                    put("stored-$direction", Field("Stored $direction rate", valid, ::bandwidthBytes))
            }
        }
        Client.BIGLYBT_TRANSFER -> mapOf("sequential" to sequencePreference())
        Client.QBITTORRENT_TRANSFER -> mapOf(
            "sequential" to sequencePreference(),
            "first-last" to Field("First and last piece priority", { it in 0L..1L }, { if (it == 1L) "On" else "Off" }),
            "download" to Field("Transfer download limit", { it in 0L..Int.MAX_VALUE.toLong() }, ::bandwidthPolicy),
            "upload" to Field("Transfer upload limit", { it in 0L..Int.MAX_VALUE.toLong() }, ::bandwidthPolicy)
        )
        Client.ARIA2 -> Aria2Limit.entries.associate { it.key to Field(it.label, it::acceptsReading, it::display) }
        Client.ARIA2_TRANSFER -> Aria2TransferLimit.entries.filterNot { it == Aria2TransferLimit.REMOVE_SKIPPED }.associate { field ->
            field.key to Field(field.label, { it in field.range }, field::display)
        }
        Client.BIGLYBT -> BiglyLimit.entries.associate { field ->
            field.key to Field(field.label,
                field::plausible,
                field::display)
        } + mapOf(
            "peer-limit-global" to Field("Reported global peer limit (read-only)", { it >= 0 }, Long::toString),
            "peer-limit-per-torrent" to Field("Reported peers per transfer (read-only)", { it >= 0 }, Long::toString)
        )
        Client.TRANSMISSION_NETWORK, Client.RTORRENT_NETWORK, Client.QBITTORRENT_NETWORK, Client.DELUGE_NETWORK ->
            PortableNetworkSettings.fields(client).associate { field ->
                val inherit = field.canInherit
                val unlimited = client == Client.QBITTORRENT_NETWORK || client == Client.DELUGE_NETWORK
                field.name.lowercase() to Field(networkFieldName(field),
                    { if (field == io.github.gamesbyian.chunks.rpc.NetworkField.ATTEMPTS_PER_SECOND) it in 1L..100L
                      else if (field.slotMinimum || field.globalCeiling) it in 0..65_535L else it in 1..Int.MAX_VALUE.toLong() || ((unlimited || inherit) && it == -1L) },
                    { if (it != -1L) it.toString() else if (field == io.github.gamesbyian.chunks.rpc.NetworkField.SEED_MINIMUM)
                        "Normal minimum" else if (inherit) "Normal limit" else "Unlimited" })
            }
        Client.TRANSMISSION_QUEUE, Client.QBITTORRENT_QUEUE, Client.DELUGE_QUEUE, Client.LOCAL_QUEUE ->
            PortableQueueSettings.fields(client).associate { field ->
                val key = field.name.lowercase()
                key to if (field.thresholdKey != null)
                    Field(queueFieldName(field), { it in 0..Int.MAX_VALUE.toLong() }, { "$it ${field.thresholdUnit}" })
                else if (field == QueueField.STALLED_MINUTES)
                    Field(queueFieldName(field), { it in 1L..Int.MAX_VALUE.toLong() }, { "$it minutes" })
                else if (field.isSwitch)
                    Field(if (key == "queueing") "Queueing" else queueFieldName(field), { it in 0L..1L }, { if (it == 1L) "On" else "Off" })
                else Field(queueFieldName(field), { it in -1L..Int.MAX_VALUE.toLong() },
                    { if (it == -1L) "Unlimited" else "$it slots" })
            } + if (client == Client.TRANSMISSION_QUEUE) mapOf(
                "saved_downloads" to Field("Saved slots while downloads are unlimited", { it in 1..Int.MAX_VALUE.toLong() }, Long::toString),
                "saved_seeds" to Field("Saved slots while seeds are unlimited", { it in 1..Int.MAX_VALUE.toLong() }, Long::toString)
            ) else emptyMap()
        Client.RTORRENT_BANDWIDTH, Client.TRANSMISSION_BANDWIDTH, Client.QBITTORRENT_BANDWIDTH,
        Client.DELUGE_BANDWIDTH -> bandwidthFields
        Client.TRANSMISSION_ADVANCED, Client.QBITTORRENT_ADVANCED, Client.DELUGE_ADVANCED, Client.RTORRENT_ADVANCED ->
            advanced(client).associate { setting ->
                setting.key to Field(setting.label, { setting.value(it) != null }, { setting.show(requireNotNull(setting.value(it))) })
            }
    }

    private fun advanced(client: Client) = when (client) {
        Client.TRANSMISSION_ADVANCED -> AdvancedSetting.transmission
        Client.QBITTORRENT_ADVANCED -> AdvancedSetting.qBittorrent
        Client.DELUGE_ADVANCED -> AdvancedSetting.deluge
        else -> AdvancedSetting.rTorrent
    }

    /** The section for a client's [AdvancedSetting] table, by the client's shown name. */
    fun advancedSection(kind: String): Client? = when (kind) {
        "Transmission" -> Client.TRANSMISSION_ADVANCED
        "qBittorrent" -> Client.QBITTORRENT_ADVANCED
        "Deluge" -> Client.DELUGE_ADVANCED
        "rTorrent" -> Client.RTORRENT_ADVANCED
        else -> null
    }

    private val bandwidthFields = mapOf(
        "download-policy" to Field("Normal download limit", { it >= 0 }, ::bandwidthPolicy),
        "upload-policy" to Field("Normal upload limit", { it >= 0 }, ::bandwidthPolicy),
        "download-stored" to Field("Normal stored download rate", { it >= 0 }, ::bandwidthBytes),
        "upload-stored" to Field("Normal stored upload rate", { it >= 0 }, ::bandwidthBytes),
        "alternate-download" to Field("Alternative download rate", { it >= 0 }, ::bandwidthBytes),
        "alternate-upload" to Field("Alternative upload rate", { it >= 0 }, ::bandwidthBytes),
        "alternate-active" to Field("Alternative mode", { it in 0..1 }, { if (it == 1L) "Active" else "Inactive" }),
        "alternate-zero-unlimited" to Field("Alternative zero means unlimited", { it in 0..1 }, { if (it == 1L) "Yes" else "No" }),
        "native-step" to Field("Native rate step", { it > 0 }, ::bandwidthBytes)
    )
    private fun bandwidthBytes(bytes: Long) = "$bytes B/s"
    private fun bandwidthPolicy(bytes: Long) = if (bytes == 0L) "Unlimited" else bandwidthBytes(bytes)

    fun reviewable(limits: Aria2GlobalLimits, key: String, value: Long): Boolean {
        val field = limits.available.singleOrNull { it.key == key } ?: return false
        return value in field.range && value != limits[field] && (!field.requiresIdle || limits.idle)
    }

    fun reviewable(limits: Aria2TransferLimits, key: String, value: Long): Boolean {
        if (key == Aria2TransferLimit.REMOVE_SKIPPED.key) return false
        val field = limits.available.singleOrNull { it.key == key } ?: return false
        return value in field.range && value != limits[field]
    }

    fun reviewable(limits: BiglyBtLimits, key: String, value: Long): Boolean {
        val field = limits.reported.singleOrNull { it.key == key } ?: return false
        return value in limits.available(field) && value != limits[field]
    }

    fun labels(client: Client): Map<String, String> = catalog.getValue(client).labels

    fun accepts(client: Client, key: String, value: Long): Boolean = fields(client)[key]?.valid?.invoke(value) == true

    /** Reported for comparison. No client setting stands behind them. */
    private val reportedOnly = setOf(Client.BIGLYBT to "peer-limit-global", Client.BIGLYBT to "peer-limit-per-torrent") +
        listOf(Client.RTORRENT_BANDWIDTH, Client.TRANSMISSION_BANDWIDTH, Client.QBITTORRENT_BANDWIDTH, Client.DELUGE_BANDWIDTH)
            .flatMap { listOf(it to "native-step", it to "alternate-zero-unlimited") }

    /** O150: how this setting is chosen, from the same definition that validates and shows its value. */
    fun control(client: Client, key: String): SettingControl {
        if (client to key in reportedOnly) return SettingControl.REPORTED
        // DHT and the other discovery switches are named here without a value that a saved report may carry.
        val field = fields(client)[key] ?: return SettingControl.SWITCH
        val shape = if (advancedClients.none { it == client }) null else advanced(client).single { it.key == key }.shape
        if (shape is AdvancedSetting.Number) return SettingControl.TEXT
        if (key == "days") return SettingControl.CHOICE
        val values = (-1L..MAX_NAMED_VALUES).filter(field.valid)
        return when {
            shape is AdvancedSetting.Choice -> SettingControl.CHOICE
            values.size !in 2 until MAX_NAMED_VALUES.toInt() -> SettingControl.TEXT
            values == listOf(0L, 1L) && values.map(field.display) in switchWords -> SettingControl.SWITCH
            else -> SettingControl.CHOICE
        }
    }

    private const val MAX_NAMED_VALUES = 8L
    private val switchWords = listOf(listOf("Off", "On"), listOf("Inactive", "Active"))
    private val advancedClients = listOf(Client.TRANSMISSION_ADVANCED, Client.QBITTORRENT_ADVANCED, Client.DELUGE_ADVANCED, Client.RTORRENT_ADVANCED)

    fun display(client: Client, key: String, value: Long): String = fields(client).getValue(key).display(value)

    fun reviewLabel(client: Client, key: String, value: Long, source: String = "saved"): String {
        val field = fields(client).getValue(key)
        return "Review $source ${field.label}: ${field.display(value)}"
    }

    fun capture(limits: Aria2GlobalLimits): Map<String, Long> =
        limits.available.associate { it.key to limits[it] }

    fun capture(limits: Aria2TransferLimits): Map<String, Long> =
        limits.available.filterNot { it == Aria2TransferLimit.REMOVE_SKIPPED }.associate { it.key to limits[it] }

    fun capture(limits: BiglyBtLimits): Map<String, Long> =
        limits.reported.associate { it.key to limits[it] } + listOfNotNull(
            limits.peersGlobal?.let { "peer-limit-global" to it },
            limits.peersPerTransfer?.let { "peer-limit-per-torrent" to it }
        ).toMap()

    fun export(client: Client, values: Map<String, Long>): String {
        val allowed = fields(client)
        require(values.isNotEmpty() && values.all { (key, value) -> allowed[key]?.valid?.invoke(value) == true })
        return "$HEADER ${client.wire}\n" + values.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
    }

    fun parse(client: Client, input: String): Map<String, Long>? {
        if (input.length > MAX_CHARS) return null
        val text = input.trim().replace("\r\n", "\n")
        val lines = text.split("\n")
        if (lines.firstOrNull() != "$HEADER ${client.wire}") return null
        val allowed = fields(client)
        if (lines.size !in 2..allowed.size + 1) return null
        var canonical = text
        val values = linkedMapOf<String, Long>()
        for (line in lines.drop(1)) {
            val key = line.substringBefore("=")
            val raw = line.substringAfter("=", "")
            val value = raw.toLongOrNull() ?: return null
            if (raw != value.toString()) return null
            // Earlier rTorrent reports used whole KiB. Normalize once, before comparison and review.
            if (client == Client.RTORRENT_DISK && key == "memory_limit") {
                if (value !in 1024L..64L * 1024 * 1024 || "piece_memory_bytes" in values) return null
                values["piece_memory_bytes"] = value * 1024
                canonical = text.replace("\n$line", "\npiece_memory_bytes=${value * 1024}")
            } else {
                val field = allowed[key] ?: return null
                if (key in values || !field.valid(value)) return null
                values[key] = value
            }
        }
        if (client == Client.TRANSMISSION_QUEUE && listOf("downloads", "seeds").any {
                "saved_$it" in values && values[it] != -1L }) return null
        if (client == Client.TRANSMISSION_SEEDING || client == Client.DELUGE_SEEDING) {
            if (PortableSeedingLimits.STORED_RATIO in values && values[PortableSeedingLimits.RATIO] != PortableSeedingLimits.OFF ||
                PortableSeedingLimits.STORED_IDLE in values && values[PortableSeedingLimits.IDLE] != PortableSeedingLimits.OFF) return null
        }
        return values.takeIf { export(client, it) == canonical }
    }

    /** Only settings this client reports now and has a known default for. */
    fun compareDefaults(client: Client, current: Map<String, Long>, defaults: Map<String, Long>): List<String> =
        fields(client).mapNotNull { (key, field) ->
            val live = current[key] ?: return@mapNotNull null
            val default = defaults[key] ?: return@mapNotNull null
            if (live == default) null else "${field.label} · Current: ${field.display(live)} · Default: ${field.display(default)}"
        }

    fun compare(client: Client, current: Map<String, Long>, saved: Map<String, Long>): List<String> =
        fields(client).mapNotNull { (key, field) ->
            val live = current[key]
            val previous = saved[key]
            if (live == null && previous == null) null else
                "${field.label} · Current: ${live?.let(field.display) ?: "Not reported"}" +
                    " · Saved: ${previous?.let(field.display) ?: "Not included"}" +
                    if (live != null && live == previous) " · Same" else if (live != null && previous != null) " · Different" else ""
        }
}

/** Keep only validated numeric settings while reviewing one field at a time.
 * Never save the pasted text, a write target or a previous client's authority. */
@Composable
internal fun rememberSettingsComparison(owner: Any?, kind: String) =
    remember(owner, kind, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.visibilityRevision,
        RemoteCredentialLock.capture()) { mutableStateOf<Map<String, Long>?>(null) }

@Composable
internal fun PortableNativeSettingsControls(
    client: PortableNativeSettings.Client,
    owner: Any,
    values: Map<String, Long>,
    transferLabel: String = "Transfer native settings",
    comparison: MutableState<Map<String, Long>?>? = null,
    reviewable: (String, Long) -> Boolean = { _, _ -> false },
    onReview: (NativeSettingsDraft) -> Unit = {},
    current: () -> Boolean
) {
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val ticket = RemoteCredentialLock.capture()
    fun authorized() = current() && policy == TransferPrivacyPolicyStore.revision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(ticket)
    if (!authorized() || values.isEmpty()) return

    var open by remember(owner, policy, TransferPrivacyRuntime.visibilityRevision, ticket) { mutableStateOf(false) }
    var input by remember(owner, policy, TransferPrivacyRuntime.visibilityRevision, ticket) { mutableStateOf("") }
    val local = rememberSettingsComparison(owner, client.wire)
    var saved by (comparison ?: local)
    var invalid by remember(owner, policy, TransferPrivacyRuntime.visibilityRevision, ticket) { mutableStateOf(false) }
    val defaults = remember(client) { ClientSettingDefaults.values(client) }
    val comparisonAnchor = remember { BringIntoViewRequester() }
    var revealComparison by remember(owner, policy, TransferPrivacyRuntime.visibilityRevision, ticket) { mutableStateOf(false) }
    val sectionAnchor = remember { BringIntoViewRequester() }
    val grouped = groupedSettings(client, owner, values, { authorized() }, sectionAnchor) { report ->
        if (authorized()) {
            saved = report
            input = ""
            invalid = false
            open = true
            revealComparison = true
        }
    }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = {
        if (authorized()) {
            open = !open
            input = ""
            if (!open) saved = null
            invalid = false
        }
    }, modifier = target.bringIntoViewRequester(sectionAnchor)) { Text(when {
            open -> "Hide settings transfer"
            saved != null -> "Continue settings transfer · ${client.title}"
            else -> transferLabel
        }) }
    // Keep only a pending document request across a picker background transition.
    // Imported comparisons and the ordinary editor are still lifecycle scoped.
    key(client, owner, policy, ticket) {
        NativeReportFile(client, open, values, lifecycle, { authorized() }) { report ->
            if (authorized()) {
                open = true
                saved = report
                invalid = report == null
                input = ""
                revealComparison = report != null
            }
        }
    }
    if (!open) return

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Copy reported ${client.title} settings to compare elsewhere. No connection details, credentials, paths or job identities are included.")
        val exact = PortableNativeSettings.export(client, values)
        val clipboard = rememberInformationClipboard(listOf(owner, exact, policy, lifecycle, ticket), sensitive = true) {
            open && authorized()
        }
        SelectableInformation(clipboard) { Text(exact) }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { if (authorized()) clipboard.copy(exact) }, modifier = place) {
                Text("Copy native settings snapshot")
            }
            if (defaults != null) OutlinedButton(onClick = {
                if (authorized()) {
                    saved = defaults
                    input = ""
                    invalid = false
                }
            }, modifier = place) { Text("Compare with defaults") }
            if (grouped != null) OutlinedButton(onClick = {
                if (authorized()) {
                    saved = grouped
                    input = ""
                    invalid = false
                }
            }, modifier = place) { Text("Compare loaded ${client.title} section") }
        }
        OutlinedTextField(value = input, onValueChange = {
            if (authorized()) {
                input = it.take(PortableNativeSettings.MAX_CHARS + 1)
                saved = null
                invalid = false
            }
        }, label = { Text("Saved native settings text") }, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = {
            if (authorized()) {
                saved = PortableNativeSettings.parse(client, input)
                invalid = saved == null
                input = ""
            }
        }, enabled = input.isNotBlank(), modifier = target) { Text("Compare native settings") }
        if (invalid) Text("This is not a supported ${client.title} settings snapshot.",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        saved?.let { report ->
            Text("Review each difference separately. Comparing settings makes no changes.",
                Modifier.bringIntoViewRequester(comparisonAnchor).semantics { liveRegion = LiveRegionMode.Polite })
            if (revealComparison) LaunchedEffect(report) {
                try {
                    if (authorized() && saved === report) comparisonAnchor.bringIntoView()
                } finally { revealComparison = false }
            }
            val fromDefaults = report == defaults
            if (fromDefaults) {
                Text("Defaults of a new ${ClientSettingDefaults.source(client)} installation. A package or server image can come with others.")
                val different = PortableNativeSettings.compareDefaults(client, values, report)
                if (different.isEmpty()) Text("Every setting Chunks can compare here has its default.")
                different.forEach { Text(it) }
            } else PortableNativeSettings.compare(client, values, report).forEach { Text(it) }
            if ("alternate-active" in report && report["alternate-active"] != values["alternate-active"]) {
                Text("To restore the speed mode, first match the saved download and upload limits for that mode.")
            }
            // A portable file never authorizes a write. The caller can open only its existing
            // exact-account single-setting confirmation form, using the current observed limits.
            report.forEach { (key, value) ->
                if (reviewable(key, value)) OutlinedButton(onClick = {
                    if (authorized() && saved === report && reviewable(key, value)) {
                        open = false
                        if (comparison == null) saved = null
                        input = ""
                        onReview(NativeSettingsDraft(key, value))
                    }
                }, modifier = target) { Text(PortableNativeSettings.reviewLabel(client, key, value, if (fromDefaults) "default" else "saved")) }
            }
        }
    }
}
