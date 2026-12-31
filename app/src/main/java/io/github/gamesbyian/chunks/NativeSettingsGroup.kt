package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/** Every section is still a standalone, allowlisted numeric report. No profiles or transfer overrides. */
internal object NativeSettingsGroup {
    private const val HEADER = "CHUNKS-NATIVE-GROUP-V1\n"
    enum class Category { BANDWIDTH, QUEUE, SEEDING, NETWORK, SCHEDULE, DOWNLOADS, DISK, ADVANCED }

    private val catalog by localized { mapOf(
        "rTorrent" to mapOf(
            Category.BANDWIDTH to Client.RTORRENT_BANDWIDTH,
            Category.NETWORK to Client.RTORRENT_NETWORK,
            Category.DOWNLOADS to Client.RTORRENT_DOWNLOADS,
            Category.DISK to Client.RTORRENT_DISK,
            Category.ADVANCED to Client.RTORRENT_ADVANCED
        ),
        "Transmission" to mapOf(
            Category.BANDWIDTH to Client.TRANSMISSION_BANDWIDTH,
            Category.QUEUE to Client.TRANSMISSION_QUEUE,
            Category.SEEDING to Client.TRANSMISSION_SEEDING,
            Category.NETWORK to Client.TRANSMISSION_NETWORK,
            Category.SCHEDULE to Client.TRANSMISSION_SCHEDULE,
            Category.DOWNLOADS to Client.TRANSMISSION_DOWNLOADS,
            Category.DISK to Client.TRANSMISSION_DISK,
            Category.ADVANCED to Client.TRANSMISSION_ADVANCED
        ),
        "qBittorrent" to mapOf(
            Category.BANDWIDTH to Client.QBITTORRENT_BANDWIDTH,
            Category.QUEUE to Client.QBITTORRENT_QUEUE,
            Category.SEEDING to Client.QBITTORRENT_SEEDING,
            Category.NETWORK to Client.QBITTORRENT_NETWORK,
            Category.SCHEDULE to Client.QBITTORRENT_SCHEDULE,
            Category.DOWNLOADS to Client.QBITTORRENT_DOWNLOADS,
            Category.DISK to Client.QBITTORRENT_DISK,
            Category.ADVANCED to Client.QBITTORRENT_ADVANCED
        ),
        "Deluge" to mapOf(
            Category.BANDWIDTH to Client.DELUGE_BANDWIDTH,
            Category.QUEUE to Client.DELUGE_QUEUE,
            Category.SEEDING to Client.DELUGE_SEEDING,
            Category.NETWORK to Client.DELUGE_NETWORK,
            Category.DOWNLOADS to Client.DELUGE_DOWNLOADS,
            Category.DISK to Client.DELUGE_DISK,
            Category.ADVANCED to Client.DELUGE_ADVANCED
        ),
        tr("common.this_device_2", "This device") to mapOf(
            Category.QUEUE to Client.LOCAL_QUEUE
        )
    ) }
    private val orderedSections by localized { catalog.mapValues { (_, sections) -> sections.values.toList() } }

    fun section(kind: String, category: Category): Client? = catalog[kind]?.get(category)

    fun sections(kind: String): List<Client> = orderedSections[kind].orEmpty()

    fun encode(kind: String, reports: Map<Client, Map<String, Long>>): String {
        val order = sections(kind)
        require(reports.isNotEmpty() && order.containsAll(reports.keys))
        return order.filter { it in reports }.joinToString("\n\n", prefix = HEADER) {
            PortableNativeSettings.export(it, reports.getValue(it))
        }.also { require(it.length <= PortableNativeSettings.MAX_CHARS) }
    }

    /** The complete wire vocabulary is ASCII. Reject overflow before decoding any field. */
    fun read(kind: String, input: java.io.InputStream): Map<Client, Map<String, Long>>? =
        input.use { SettingsReportInput.text(it)?.let { report -> decode(kind, report) } }

    fun decode(kind: String, input: String): Map<Client, Map<String, Long>>? {
        if (input.length > PortableNativeSettings.MAX_CHARS) return null
        val text = input.trim().replace("\r\n", "\n")
        if (!text.startsWith(HEADER)) return null
        val allowed = sections(kind)
        val reports = linkedMapOf<Client, Map<String, Long>>()
        val parts = text.removePrefix(HEADER).split("\n\n")
        if (parts.size !in 1..allowed.size) return null
        var last = -1
        for (part in parts) {
            val wire = part.substringBefore('\n').substringAfter(' ')
            val index = allowed.indexOfFirst { it.wire == wire }
            if (index <= last) return null
            val client = allowed[index]
            reports[client] = PortableNativeSettings.parseCanonical(client, part) ?: return null
            last = index
        }
        return reports
    }
}

private class GroupState(val kind: String, val current: () -> Boolean) {
    class Reading(val values: Map<String, Long>, val current: () -> Boolean, val anchor: BringIntoViewRequester,
        val compare: (Map<String, Long>) -> Unit)
    var open by mutableStateOf(false)
    var reading by mutableStateOf(false)
    var notice by mutableStateOf("")
    val readings = mutableStateMapOf<Client, Reading>()
    var imported by mutableStateOf<Map<Client, Map<String, Long>>>(emptyMap())
}

private val LocalGroup = compositionLocalOf<GroupState?> { null }

@Composable
internal fun groupedSettings(client: Client, owner: Any, values: Map<String, Long>,
    current: () -> Boolean, anchor: BringIntoViewRequester, compare: (Map<String, Long>) -> Unit): Map<String, Long>? {
    val group = LocalGroup.current ?: return null
    if (client !in NativeSettingsGroup.sections(group.kind)) return null
    val latest by rememberUpdatedState(current)
    val show by rememberUpdatedState(compare)
    DisposableEffect(group, client, owner, values) {
        val reading = GroupState.Reading(values.toMap(), { latest() }, anchor) { show(it) }
        group.readings[client] = reading
        onDispose { if (group.readings[client] === reading) group.readings.remove(client) }
    }
    return group.imported[client]
}

@Composable
internal fun GroupedNativeSettings(kind: String, owner: Any, current: () -> Boolean, content: @Composable () -> Unit) {
    val policy = TransferPrivacyPolicyStore.revision
    val life = TransferPrivacyRuntime.lifecycleRevision
    val ticket = RemoteCredentialLock.capture()
    val latest by rememberUpdatedState(current)
    val group = remember(owner, kind, policy, life, ticket) {
        GroupState(kind) { latest() && policy == TransferPrivacyPolicyStore.revision &&
            life == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(ticket) }
    }
    // The picker itself backgrounds the Activity. Only the pending request follows the
    // same account through that transition. No reading or imported report crosses it.
    key(owner, kind, policy, ticket) { GroupDocumentPicker(group) }
    CompositionLocalProvider(LocalGroup provides group, content = content)
}

@Composable
private fun GroupDocumentPicker(group: GroupState) {
    val resolver = LocalContext.current.contentResolver
    var awaiting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Uri?>(null) }
    val contract = remember { androidx.activity.result.contract.ActivityResultContracts.OpenDocument() }
    val picker = rememberLauncherForActivityResult(contract) { uri ->
        if (awaiting) selected = uri
        awaiting = false
    }
    val document = selected
    if (document != null) LaunchedEffect(group, document) {
        if (group.current()) {
            group.open = true
            group.reading = true
            group.notice = tr("common.reading_settings", "Reading settings…")
            group.imported = emptyMap()
            try {
                val reports = SettingsReportInput.readDocument(resolver, document) {
                    NativeSettingsGroup.decode(group.kind, it)
                }
                if (group.current()) {
                    group.imported = reports.orEmpty()
                    group.notice = if (reports == null) tr("native_settings_group.choose_a_complete_grouped_settings_file",
                        "Choose a complete {kind} grouped settings file.",
                        group.kind) else ""
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                group.notice = tr("native_settings_group.could_not_open_this_settings_file", "Could not open this settings file.")
            } finally {
                group.reading = false
                selected = null
            }
        } else selected = null
    }
    if (group.current()) key(group) {
        val scope = rememberCoroutineScope()
        val readings = group.readings.toMap()
        if (readings.isNotEmpty()) NativeSettingSearchField(readings.mapValues { it.value.values }, group.current) { match ->
            group.readings[match.section]?.takeIf { it.current() }?.let { scope.launch { it.anchor.bringIntoView() } }
        }
        GroupControls(group) {
            if (!awaiting && group.current()) {
                awaiting = true
                try { picker.launch(arrayOf("text/plain", "application/octet-stream")) }
                catch (_: android.content.ActivityNotFoundException) {
                    awaiting = false
                    group.notice = tr("common.no_document_picker_available", "No document picker available.")
                }
            }
        }
    }
}

@Composable
private fun GroupControls(group: GroupState, choose: () -> Unit) {
    val open = group.open
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sharing by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = {
        if (group.current()) {
            group.open = !open
            input = ""
            invalid = false
        }
    }, modifier = target) {
        Text(if (open) tr("native_settings_group.hide_grouped_settings", "Hide grouped settings") else tr("native_settings_group.transfer_several_settings_sections",
            "Transfer several settings sections · {kind}",
            group.kind))
    }
    if (!open) return
    if (group.notice.isNotEmpty()) Text(group.notice)
    if (group.reading) return
    val readings = group.readings.toMap()
    Text(tr("native_settings_group.only_currently_reported_sections_are_included_each",
        "Only currently reported sections are included. Each is read separately. No addresses, credentials, paths or torrent " +
        "identifiers."))
    val exact = try {
        NativeSettingsGroup.encode(group.kind, readings.mapValues { it.value.values })
    } catch (_: IllegalArgumentException) { null }
    if (exact == null) Text(tr("native_settings_group.no_complete_report_available_check_individual_sections",
        "No complete report available. Check individual sections below."))
    else {
        fun unchanged() = group.open && group.current() && group.readings == readings && readings.values.all { it.current() }
        val clipboard = rememberInformationClipboard(listOf(group, exact), sensitive = true) { unchanged() }
        SelectableInformation(clipboard) { Text(exact) }
        OutlinedButton(onClick = { clipboard.copy(exact) }, modifier = target) {
            Text(tr("native_settings_group.copy_settings_sections", "Copy {readingsCount} settings sections", readings.size))
        }
        val file = "chunks-${group.kind}-settings.txt"
        OutlinedButton(onClick = { if (unchanged()) SaveFile.start(context, file, "text/plain", exact.toByteArray(Charsets.UTF_8)) },
            enabled = !sharing, modifier = target) { Text(tr("common.save_file", "Save file")) }
        SaveFileNotice(file)
        OutlinedButton(onClick = {
            if (!sharing && unchanged()) {
                sharing = true
                scope.launch {
                    try {
                        val bytes = exact.toByteArray(Charsets.UTF_8)
                        check(NativeSettingsGroup.read(group.kind, bytes.inputStream()) == readings.mapValues { it.value.values })
                        OwnedDiagnosticShare.shareReviewed(context, file, bytes,
                            "text/plain", tr("native_settings_group.grouped_settings", "grouped settings"), ::unchanged)
                        group.notice = tr("common.opened_sharing_saving_depends_on_the_receiving",
                            "Opened sharing. Saving depends on the receiving app.")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        group.notice = tr("native_settings_group.could_not_share_the_current_settings_review",
                            "Could not share the current settings. Review again.")
                    } finally { sharing = false }
                }
            }
        }, enabled = !sharing, modifier = target) { Text(tr("native_settings_group.share_grouped_settings_file",
            "Share grouped settings file")) }
    }
    OutlinedButton(onClick = {
        input = ""
        invalid = false
        choose()
    }, enabled = !sharing, modifier = target) { Text(tr("native_settings_group.open_grouped_settings_file", "Open grouped settings file")) }
    OutlinedTextField(value = input, onValueChange = {
        input = it.take(PortableNativeSettings.MAX_CHARS + 1)
        invalid = false
    }, label = { Text(tr("native_settings_group.paste_grouped_settings", "Paste grouped settings")) }, modifier = Modifier.fillMaxWidth())
    OutlinedButton(onClick = {
        if (group.current()) {
            group.notice = ""
            group.imported = NativeSettingsGroup.decode(group.kind, input).orEmpty()
            invalid = group.imported.isEmpty()
            input = ""
        }
    }, enabled = input.isNotBlank(), modifier = target) { Text(tr("native_settings_group.load_sections_for_comparison",
        "Load sections for comparison")) }
    if (invalid) Text(tr("native_settings_group.use_a_complete_grouped_report_from",
        "Use a complete grouped report from {kind}.",
        group.kind))
    if (group.imported.isNotEmpty()) {
        Text(tr("native_settings_group.choose_a_comparison_each_change_still_needs",
            "Choose a comparison. Each change still needs its own review."))
        group.imported.forEach { (client, report) ->
            val reading = readings[client]
            if (reading == null) Text(tr("native_settings_group.unavailable_now", "{clientTitle} · unavailable now", client.title))
            else {
                val differences = report.count { (key, value) -> key in reading.values && reading.values[key] != value }
                val missing = report.keys.count { it !in reading.values }
                Text(tr("native_settings_group.matching_different_unavailable",
                    "{clientTitle} · {reportCount} matching · {differences} different · {missing} unavailable",
                    client.title, report.size - differences - missing, differences, missing))
                OutlinedButton(onClick = {
                    if (group.open && group.current() && group.imported[client] === report &&
                        group.readings[client] === reading && reading.current()) reading.compare(report)
                }, modifier = target) { Text(tr("native_settings_group.open_comparison", "Open comparison · {clientTitle}", client.title)) }
            }
        }
        OutlinedButton(onClick = { group.imported = emptyMap() }, modifier = target) {
            Text(tr("native_settings_group.clear_loaded_sections_and_keep_individual_reviews",
                "Clear loaded sections and keep individual reviews"))
        }
    }
}
