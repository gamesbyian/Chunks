package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime

/** Every section is still a standalone, allowlisted numeric report. No profiles or transfer overrides. */
internal object NativeSettingsGroup {
    private const val HEADER = "CHUNKS-NATIVE-GROUP-V1\n"
    fun sections(kind: String) = listOfNotNull(
        PortableBandwidthSettings.client(kind), PortableQueueSettings.client(kind),
        PortableSeedingLimits.client(kind), PortableNetworkSettings.client(kind),
        PortableScheduleSettings.client(kind), PortableDownloadSettings.client(kind), PortableDiskSettings.client(kind)
    )

    fun encode(kind: String, reports: Map<Client, Map<String, Long>>): String {
        val order = sections(kind)
        require(reports.isNotEmpty() && order.containsAll(reports.keys))
        return order.filter { it in reports }.joinToString("\n\n", prefix = HEADER) {
            PortableNativeSettings.export(it, reports.getValue(it))
        }.also { require(it.length <= PortableNativeSettings.MAX_CHARS) }
    }

    fun decode(kind: String, input: String): Map<Client, Map<String, Long>>? {
        if (input.length > PortableNativeSettings.MAX_CHARS) return null
        val text = input.trim().replace("\r\n", "\n")
        if (!text.startsWith(HEADER)) return null
        val allowed = sections(kind)
        val reports = linkedMapOf<Client, Map<String, Long>>()
        val parts = text.removePrefix(HEADER).split("\n\n")
        if (parts.size !in 1..allowed.size) return null
        for (part in parts) {
            val client = allowed.singleOrNull { it.wire == part.substringBefore('\n').substringAfter(' ') } ?: return null
            if (client in reports) return null
            reports[client] = PortableNativeSettings.parse(client, part) ?: return null
        }
        return reports.takeIf { encode(kind, it) == text }
    }
}

private class GroupState(val kind: String, val current: () -> Boolean) {
    class Reading(val values: Map<String, Long>, val current: () -> Boolean)
    val readings = mutableStateMapOf<Client, Reading>()
    var imported by mutableStateOf<Map<Client, Map<String, Long>>>(emptyMap())
}

private val LocalGroup = compositionLocalOf<GroupState?> { null }

@Composable
internal fun groupedSettings(client: Client, owner: Any, values: Map<String, Long>,
    current: () -> Boolean): Map<String, Long>? {
    val group = LocalGroup.current ?: return null
    if (client !in NativeSettingsGroup.sections(group.kind)) return null
    val latest by rememberUpdatedState(current)
    DisposableEffect(group, client, owner, values) {
        val reading = GroupState.Reading(values.toMap()) { latest() }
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
    if (group.current()) key(group) { GroupControls(group) }
    CompositionLocalProvider(LocalGroup provides group, content = content)
}

@Composable
private fun GroupControls(group: GroupState) {
    var open by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = {
        if (group.current()) {
            open = !open
            input = ""
            invalid = false
        }
    }, modifier = target) {
        Text(if (open) "Hide grouped settings" else "Transfer several settings sections · ${group.kind}")
    }
    if (!open) return
    val readings = group.readings.toMap()
    Text("Only currently reported sections are included. Each is read separately. No addresses, credentials, paths or torrent identifiers.")
    val exact = try {
        NativeSettingsGroup.encode(group.kind, readings.mapValues { it.value.values })
    } catch (_: IllegalArgumentException) { null }
    if (exact == null) Text("No complete report available. Check individual sections below.")
    else {
        val clipboard = rememberInformationClipboard(listOf(group, exact), sensitive = true) {
            open && group.current() && group.readings == readings && readings.values.all { it.current() }
        }
        SelectableInformation(clipboard) { Text(exact) }
        OutlinedButton(onClick = { clipboard.copy(exact) }, modifier = target) {
            Text("Copy ${readings.size} settings sections")
        }
    }
    OutlinedTextField(value = input, onValueChange = {
        input = it.take(PortableNativeSettings.MAX_CHARS + 1)
        invalid = false
    }, label = { Text("Paste grouped settings") }, modifier = Modifier.fillMaxWidth())
    OutlinedButton(onClick = {
        if (group.current()) {
            group.imported = NativeSettingsGroup.decode(group.kind, input).orEmpty()
            invalid = group.imported.isEmpty()
            input = ""
        }
    }, enabled = input.isNotBlank(), modifier = target) { Text("Load sections for comparison") }
    if (invalid) Text("Use a complete grouped report from ${group.kind}.")
    if (group.imported.isNotEmpty()) {
        Text("Open settings transfer in each available section below to compare and review individual changes.")
        group.imported.keys.forEach { Text(it.title + if (it in readings) " · available" else " · unavailable now") }
        OutlinedButton(onClick = { group.imported = emptyMap() }, modifier = target) {
            Text("Clear loaded sections and keep individual reviews")
        }
    }
}
