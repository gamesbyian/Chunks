package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberTransferComparison(client: Any, profile: String, generation: String, hash: String) =
    rememberSettingsComparison(listOf(client, profile, generation, hash), "transfer")

@Composable
internal fun ClientTransferLimitsPanel(client: TorrentClient, version: String?, hash: String, label: String,
    profileId: String, generation: String, ownerCurrent: () -> Boolean,
    comparison: MutableState<Map<String, Long>?>,
    /** Only the bandwidth priority of a client that has one, for Priority & queue. */
    priorityOnly: Boolean = false,
    run: (String, ProtocolOperationKind, suspend () -> ClientOperationOutcome) -> Unit
) {
    val format = when {
        client is TransmissionClient && version in TransmissionClient.transferLimitVersions ->
            PortableNativeSettings.Client.TRANSMISSION_TRANSFER
        client is DelugeClient && version in delugeTransferSettingsVersions ->
            PortableNativeSettings.Client.DELUGE_TRANSFER
        else -> return
    }
    if (priorityOnly && client !is TransmissionClient) return
    val credentials = RemoteCredentialLock.capture()
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    key(client, version, hash, profileId, generation, credentials, policy, TransferPrivacyRuntime.visibilityRevision) {
        val scope = rememberCoroutineScope()
        val latest by rememberUpdatedState(ownerCurrent)
        fun current() = latest() && RemoteCredentialLock.current(credentials) &&
            policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
        var review by remember { mutableStateOf<ClientTransferLimits?>(null) }
        var reading by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        val shown = review
        if (shown == null) {
            OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                if (reading || !current()) return@OutlinedButton
                reading = true
                failed = false
                scope.launch {
                    try {
                        val result = withContext(RemoteWriteOwnerFence(::current)) {
                            when (client) {
                                is TransmissionClient -> client.transferLimits(hash)
                                is DelugeClient -> client.transferLimits(hash)
                                else -> error("Unavailable client")
                            }.also { require(it.settingsVersion == version) }
                        }
                        if (current()) review = result
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (current()) failed = true
                    } finally { reading = false }
                }
            }) { Text(if (reading) "Checking transfer settings…"
                else if (priorityOnly) "Review bandwidth priority" else "Review transfer settings") }
            if (failed) Text("Couldn’t verify both limits. Check this v1 transfer on $label." +
                if (client is DelugeClient) " Deluge needs a dedicated Web UI and whole KiB/s rates." else "")
        } else {
            TransferSettingsReview(priorityOnly, shown, format, label, { current() && review === shown }, {
                comparison.value = null
                review = null
            }, comparison) { field, target ->
                if (current() && review === shown) {
                    review = null
                    val kind = when (field) {
                        "sequential" -> ProtocolOperationKind.TRANSFER_SEQUENTIAL
                        "first-last" -> ProtocolOperationKind.FIRST_LAST_PRIORITY
                        else -> ProtocolOperationKind.TRANSFER_LIMIT
                    }
                    val action = when (field) {
                        "first-last" -> "Turn first and last piece priority " + if (target == 1L) "on" else "off"
                        "sequential" -> "Turn sequential download " + if (target == 1L) "on" else "off"
                        "session-limits" -> if (target == 1L) "Honor session speed limits" else "Ignore session speed limits"
                        "bandwidth-priority" -> "Bandwidth priority · ${bandwidthPriorityName(target)}"
                        else -> "Transfer limit · ${field.replace('-', ' ')}"
                    }
                    run(action, kind) {
                        when (client) {
                            is TransmissionClient -> client.changeTransferLimit(shown, field, target)
                            is DelugeClient -> client.changeTransferLimit(shown, field, target)
                            else -> ClientOperationOutcome.Refused(hash, "Client changed")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferSettingsReview(priorityOnly: Boolean, shown: ClientTransferLimits, format: PortableNativeSettings.Client,
    label: String, current: () -> Boolean, close: () -> Unit, comparison: MutableState<Map<String, Long>?>,
    submit: (String, Long) -> Unit
) {
    if (!priorityOnly) return ClientTransferLimitsForm(shown, format, label, current, close, comparison, submit)
    if (shown.bandwidthPriority == null) Text("$label did not report a bandwidth priority for this transfer.")
    else BandwidthPriorityChoice(shown.bandwidthPriority, current, submit)
    OutlinedButton(modifier = Modifier.heightIn(min = 48.dp), onClick = close) { Text("Close bandwidth priority") }
}

@Composable
internal fun ClientTransferLimitsForm(shown: ClientTransferLimits, format: PortableNativeSettings.Client, label: String,
    current: () -> Boolean, close: () -> Unit, comparison: MutableState<Map<String, Long>?>? = null,
    submit: (String, Long) -> Unit
) {
    val touch = Modifier.heightIn(min = 48.dp)
    val unit = if (shown.step == 1000L) "kB/s" else "KiB/s"
    fun display(value: Long) = "${value / shown.step} $unit"
    var draft by remember(shown) { mutableStateOf<NativeSettingsDraft?>(null) }
    Text("Settings for this transfer on $label. An active Smart Seeding rule may reapply its upload limit." +
        if (shown.running) " Changes apply at once. Stop the transfer to change its piece order." else "")
    shown.honorsSession?.let { Text(if (it) "Session limits also apply." else "This job ignores session limits.") }
    val settings = buildMap {
        putAll(shown.values)
        putAll(shown.counts)
        shown.honorsSession?.let { put("session-limits", if (it) 1L else 0L) }
        shown.bandwidthPriority?.let { put("bandwidth-priority", it) }
        shown.firstLast?.let { put("first-last", if (it) 1L else 0L) }
        shown.sequential?.let { put("sequential", if (it) 1L else 0L) }
    }
    shown.sequential?.let { on ->
        Text("Sequential download · " + if (on) "On" else "Off")
        Text("Prefers earlier pieces when you start. The client may request the last piece early. This can reduce speed and does not set file order.")
    }
    shown.firstLast?.let {
        Text("First and last piece priority · " + if (it) "On" else "Off")
        Text("Deluge gives the ends of each file higher priority. Other pieces can arrive first. Turning this off resets piece priorities to match the file list.")
    }
    val saved = draft
    if (saved != null) {
        val value = when {
            saved.key == "bandwidth-priority" -> bandwidthPriorityName(saved.value)
            saved.key in setOf("session-limits", "sequential", "first-last") -> if (saved.value == 1L) "On" else "Off"
            saved.key in shown.counts -> if (saved.value == -1L) "Unlimited" else saved.value.toString()
            saved.value == 0L && !saved.key.startsWith("stored-") -> "Unlimited"
            else -> display(saved.value)
        }
        if (saved.key == "session-limits" && saved.value == 0L)
            Text("This transfer will ignore Transmission’s session speed limits when started. Its own limits still apply. Without them, speed may be unlimited.")
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(modifier = place, onClick = {
                if (current() && draft === saved && shown.proposed(saved.key, saved.value) != null) submit(saved.key, saved.value)
            }) {
                val name = if (saved.key == "sequential") "sequential download" else saved.key.replace('-', ' ')
                Text(if (saved.key == "first-last") {
                    if (saved.value == 1L) "Turn on first and last piece priority" else "Turn off first and last piece priority"
                } else if (saved.key == "session-limits") {
                    if (saved.value == 1L) "Honor session speed limits" else "Ignore session speed limits"
                } else "Apply saved $name · $value")
            }
            OutlinedButton(modifier = place, onClick = { draft = null }) { Text(when (saved.key) {
                    "session-limits" -> "Cancel session limit change"
                    "first-last" -> "Cancel priority change"
                    else -> "Cancel saved change"
                }) }
        }
        return
    }
    PortableNativeSettingsControls(format, shown, settings, "Copy or compare transfer settings", comparison,
        reviewable = { field, target -> shown.proposed(field, target) != null }, onReview = { draft = it }, current = current)
    TransmissionBandwidthControls(shown, current, { draft = it }, submit)
    shown.firstLast?.let { on ->
        OutlinedButton(modifier = touch, onClick = {
            if (current()) draft = NativeSettingsDraft("first-last", if (on) 0L else 1L)
        }) { Text("Review first and last piece priority") }
    }
    shown.sequential?.let { on ->
        OutlinedButton(modifier = touch, onClick = { if (current()) submit("sequential", if (on) 0L else 1L) }) {
            Text(if (on) "Turn off sequential download" else "Turn on sequential download")
        }
    }
    for (field in listOf("download", "upload")) {
        val rate = shown.values.getValue(field)
        val stored = shown.values["stored-$field"]
        val value = if (rate > 0) display(rate) else if (stored != null) "Off · stored ${display(stored)}" else "Unlimited"
        Text("Current $field limit · $value")
        var input by remember(shown, field) { mutableStateOf("") }
        val target = input.toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE / shown.step }?.times(shown.step)
        OutlinedTextField(input, { if (it.length <= 7 && it.all { c -> c in '0'..'9' }) input = it },
            label = { Text("New $field limit ($unit)") }, singleLine = true)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = target != null && target != rate, modifier = place, onClick = {
                if (current() && target != null) submit(field, target)
            }) { Text(if (target == null) "Set $field limit" else "Set $field limit to ${display(target)}") }
            if (rate > 0) OutlinedButton(modifier = place, onClick = { if (current()) submit(field, 0L) }) {
                Text("Turn off this transfer’s $field limit")
            }
        }
    }
    for ((field, count) in shown.counts) {
        TransferCountControl(shown, field, count) { target ->
            if (current() && shown.proposed(field, target) != null) submit(field, target)
        }
    }
    OutlinedButton(modifier = touch, onClick = close) { Text("Close transfer settings") }
}

@Composable
private fun TransferCountControl(shown: ClientTransferLimits, field: String, count: Long, submit: (Long) -> Unit) {
    val label = if (field == "peers") "peer limit" else "upload slot limit"
    val touch = Modifier.heightIn(min = 48.dp)
    Text("Current $label · " + if (count == -1L) "Unlimited" else count.toString())
    var input by remember(shown, field) { mutableStateOf("") }
    val target = input.toLongOrNull()?.takeIf { shown.proposed(field, it) != null }
    OutlinedTextField(input, { if (it.length <= 5 && it.all { c -> c in '0'..'9' }) input = it },
        label = { Text("New $label (1–65,535)") }, singleLine = true)
    OutlinedButton(enabled = target != null, modifier = touch, onClick = { target?.let(submit) }) {
        Text(if (target == null) "Set $label" else "Set $label to $target")
    }
    if (shown.allowsUnlimitedCount && count != -1L) {
        OutlinedButton(modifier = touch, onClick = { submit(-1L) }) { Text("Turn off this transfer’s $label") }
    }
}

internal fun bandwidthPriorityName(value: Long) = when (value) {
    -1L -> "Low"
    0L -> "Normal"
    1L -> "High"
    else -> error("Unsupported bandwidth priority")
}

@Composable
private fun TransmissionBandwidthControls(shown: ClientTransferLimits, current: () -> Boolean,
    review: (NativeSettingsDraft) -> Unit, submit: (String, Long) -> Unit
) {
    val touch = Modifier.heightIn(min = 48.dp)
    shown.honorsSession?.let { on ->
        OutlinedButton(modifier = touch, onClick = {
            if (current()) review(NativeSettingsDraft("session-limits", if (on) 0L else 1L))
        }) { Text(if (on) "Review ignoring session speed limits" else "Review honoring session speed limits") }
    }
    shown.bandwidthPriority?.let { BandwidthPriorityChoice(it, current, submit) }
}

@Composable
private fun BandwidthPriorityChoice(priority: Long, current: () -> Boolean, submit: (String, Long) -> Unit) {
    val touch = Modifier.heightIn(min = 48.dp)
    Text("Bandwidth priority · ${bandwidthPriorityName(priority)}")
    Text("Affects how Transmission shares bandwidth between running transfers. Queue position and file priorities stay the same.")
    for (next in -1L..1L) if (next != priority) {
        OutlinedButton(modifier = touch, onClick = { if (current()) submit("bandwidth-priority", next) }) {
            Text("Set bandwidth priority to ${bandwidthPriorityName(next)}")
        }
    }
}
