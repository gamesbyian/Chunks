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
import io.github.gamesbyian.chunks.l10n.tr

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
                                else -> error(tr("client_transfer_limits_panel.unavailable_client", "Unavailable client"))
                            }.also { require(it.settingsVersion == version) }
                        }
                        if (current()) review = result
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (current()) failed = true
                    } finally { reading = false }
                }
            }) { Text(if (reading) tr("client_transfer_limits_panel.checking_transfer_settings", "Checking transfer settings…")
                else if (priorityOnly) tr("client_transfer_limits_panel.review_bandwidth_priority", "Review bandwidth priority") else tr("client_transfer_limits_panel.review_transfer_settings",
                    "Review transfer settings")) }
            if (failed) Text(tr("client_transfer_limits_panel.couldnt_verify_both_limits_check_this_v1",
                "Couldn’t verify both limits. Check this v1 transfer on {label}.{value, select, yes { Deluge needs a dedicated Web UI " +
                "and whole KiB/s rates.} other {}}",
                label, client is DelugeClient))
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
                        "first-last" -> tr("client_transfer_limits_panel.turn_first_and_last_piece_priority_on",
                            "Turn first and last piece priority {target, plural, one {on} other {off}}",
                            target)
                        "sequential" -> tr("client_transfer_limits_panel.turn_sequential_download_on",
                            "Turn sequential download {target, plural, one {on} other {off}}",
                            target)
                        "session-limits" -> if (target == 1L) tr("common.honor_session_speed_limits", "Honor session speed limits") else tr("client_transfer_limits_panel.ignore_session_speed_limits",
                            "Ignore session speed limits")
                        "bandwidth-priority" -> tr("client_transfer_limits_panel.bandwidth_priority",
                            "Bandwidth priority · {bandwidthPriorityName}",
                            bandwidthPriorityName(target))
                        else -> tr("client_transfer_limits_panel.transfer_limit", "Transfer limit · {replace}", field.replace('-', ' '))
                    }
                    run(action, kind) {
                        when (client) {
                            is TransmissionClient -> client.changeTransferLimit(shown, field, target)
                            is DelugeClient -> client.changeTransferLimit(shown, field, target)
                            else -> ClientOperationOutcome.Refused(hash, tr("client_transfer_limits_panel.client_changed", "Client changed"))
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
    if (shown.bandwidthPriority == null) Text(tr("client_transfer_limits_panel.did_not_report_a_bandwidth_priority_for",
        "{label} did not report a bandwidth priority for this transfer.",
        label))
    else BandwidthPriorityChoice(shown.bandwidthPriority, current, submit)
    OutlinedButton(modifier = Modifier.heightIn(min = 48.dp), onClick = close) { Text(tr("client_transfer_limits_panel.close_bandwidth_priority",
        "Close bandwidth priority")) }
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
    Text(tr("client_transfer_limits_panel.settings_for_this_transfer_on_an_active",
        "Settings for this transfer on {label}. An active Smart Seeding rule may reapply its upload limit.{running, select, yes { " +
        "Changes apply at once. Stop the transfer to change its piece order.} other {}}",
        label, shown.running))
    shown.honorsSession?.let { Text(if (it) tr("client_transfer_limits_panel.session_limits_also_apply", "Session limits also apply.") else tr("client_transfer_limits_panel.this_job_ignores_session_limits",
        "This job ignores session limits.")) }
    val settings = buildMap {
        putAll(shown.values)
        putAll(shown.counts)
        shown.honorsSession?.let { put("session-limits", if (it) 1L else 0L) }
        shown.bandwidthPriority?.let { put("bandwidth-priority", it) }
        shown.firstLast?.let { put("first-last", if (it) 1L else 0L) }
        shown.sequential?.let { put("sequential", if (it) 1L else 0L) }
    }
    shown.sequential?.let { on ->
        Text(tr("client_transfer_limits_panel.sequential_download_on", "Sequential download · {on, select, yes {On} other {Off}}", on))
        Text(tr("client_transfer_limits_panel.prefers_earlier_pieces_when_you_start_the",
            "Prefers earlier pieces when you start. The client may request the last piece early. This can reduce speed and does not " +
            "set file order."))
    }
    shown.firstLast?.let {
        Text(tr("client_transfer_limits_panel.first_and_last_piece_priority_on",
            "First and last piece priority · {value, select, yes {On} other {Off}}",
            it))
        Text(tr("client_transfer_limits_panel.deluge_gives_the_ends_of_each_file",
            "Deluge gives the ends of each file higher priority. Other pieces can arrive first. Turning this off resets piece " +
            "priorities to match the file list."))
    }
    val saved = draft
    if (saved != null) {
        val value = when {
            saved.key == "bandwidth-priority" -> bandwidthPriorityName(saved.value)
            saved.key in setOf("session-limits", "sequential", "first-last") -> if (saved.value == 1L) tr("common.on", "On") else tr("common.off", "Off")
            saved.key in shown.counts -> if (saved.value == -1L) tr("common.unlimited", "Unlimited") else saved.value.toString()
            saved.value == 0L && !saved.key.startsWith("stored-") -> tr("common.unlimited", "Unlimited")
            else -> display(saved.value)
        }
        if (saved.key == "session-limits" && saved.value == 0L)
            Text(tr("client_transfer_limits_panel.this_transfer_will_ignore_transmissions_session_speed",
                "This transfer will ignore Transmission’s session speed limits when started. Its own limits still apply. Without " +
                "them, speed may be unlimited."))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(modifier = place, onClick = {
                if (current() && draft === saved && shown.proposed(saved.key, saved.value) != null) submit(saved.key, saved.value)
            }) {
                val name = if (saved.key == "sequential") tr("common.sequential_download", "sequential download") else saved.key.replace('-', ' ')
                Text(if (saved.key == "first-last") {
                    if (saved.value == 1L) tr("client_transfer_limits_panel.turn_on_first_and_last_piece_priority",
                        "Turn on first and last piece priority") else tr("client_transfer_limits_panel.turn_off_first_and_last_piece_priority",
                        "Turn off first and last piece priority")
                } else if (saved.key == "session-limits") {
                    if (saved.value == 1L) tr("common.honor_session_speed_limits", "Honor session speed limits") else tr("client_transfer_limits_panel.ignore_session_speed_limits",
                        "Ignore session speed limits")
                } else tr("client_transfer_limits_panel.apply_saved", "Apply saved {name} · {value}", name, value))
            }
            OutlinedButton(modifier = place, onClick = { draft = null }) { Text(when (saved.key) {
                    "session-limits" -> tr("client_transfer_limits_panel.cancel_session_limit_change", "Cancel session limit change")
                    "first-last" -> tr("client_transfer_limits_panel.cancel_priority_change", "Cancel priority change")
                    else -> tr("client_transfer_limits_panel.cancel_saved_change", "Cancel saved change")
                }) }
        }
        return
    }
    PortableNativeSettingsControls(format, shown, settings, tr("client_transfer_limits_panel.copy_or_compare_transfer_settings",
        "Copy or compare transfer settings"), comparison,
        reviewable = { field, target -> shown.proposed(field, target) != null }, onReview = { draft = it }, current = current)
    TransmissionBandwidthControls(shown, current, { draft = it }, submit)
    shown.firstLast?.let { on ->
        OutlinedButton(modifier = touch, onClick = {
            if (current()) draft = NativeSettingsDraft("first-last", if (on) 0L else 1L)
        }) { Text(tr("client_transfer_limits_panel.review_first_and_last_piece_priority", "Review first and last piece priority")) }
    }
    shown.sequential?.let { on ->
        OutlinedButton(modifier = touch, onClick = { if (current()) submit("sequential", if (on) 0L else 1L) }) {
            Text(if (on) tr("client_transfer_limits_panel.turn_off_sequential_download", "Turn off sequential download") else tr("client_transfer_limits_panel.turn_on_sequential_download",
                "Turn on sequential download"))
        }
    }
    for (field in listOf("download", "upload")) {
        val rate = shown.values.getValue(field)
        val stored = shown.values["stored-$field"]
        val value = if (rate > 0) display(rate) else if (stored != null) tr("client_transfer_limits_panel.off_stored",
            "Off · stored {stored}",
            display(stored)) else tr("common.unlimited",
            "Unlimited")
        Text(tr("client_transfer_limits_panel.current_limit", "Current {field} limit · {value}", field, value))
        var input by remember(shown, field) { mutableStateOf("") }
        val target = input.toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE / shown.step }?.times(shown.step)
        OutlinedTextField(input, { if (it.length <= 7 && it.all { c -> c in '0'..'9' }) input = it },
            label = { Text(tr("client_transfer_limits_panel.new_limit", "New {field} limit ({unit})", field, unit)) }, singleLine = true)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = target != null && target != rate, modifier = place, onClick = {
                if (current() && target != null) submit(field, target)
            }) { Text(if (target == null) tr("client_transfer_limits_panel.set_limit", "Set {field} limit", field) else tr("client_transfer_limits_panel.set_limit_to",
                "Set {field} limit to {target}",
                field, display(target))) }
            if (rate > 0) OutlinedButton(modifier = place, onClick = { if (current()) submit(field, 0L) }) {
                Text(tr("client_transfer_limits_panel.turn_off_this_transfers_limit", "Turn off this transfer’s {field} limit", field))
            }
        }
    }
    for ((field, count) in shown.counts) {
        TransferCountControl(shown, field, count) { target ->
            if (current() && shown.proposed(field, target) != null) submit(field, target)
        }
    }
    OutlinedButton(modifier = touch, onClick = close) { Text(tr("client_transfer_limits_panel.close_transfer_settings",
        "Close transfer settings")) }
}

@Composable
private fun TransferCountControl(shown: ClientTransferLimits, field: String, count: Long, submit: (Long) -> Unit) {
    val label = if (field == "peers") tr("client_transfer_limits_panel.peer_limit", "peer limit") else tr("client_transfer_limits_panel.upload_slot_limit", "upload slot limit")
    val touch = Modifier.heightIn(min = 48.dp)
    Text(tr("client_transfer_limits_panel.current",
        "Current {label} · {detail}",
        label, if (count == -1L) tr("common.unlimited", "Unlimited") else count.toString()))
    var input by remember(shown, field) { mutableStateOf("") }
    val target = input.toLongOrNull()?.takeIf { shown.proposed(field, it) != null }
    OutlinedTextField(input, { if (it.length <= 5 && it.all { c -> c in '0'..'9' }) input = it },
        label = { Text(tr("client_transfer_limits_panel.new_1_65_535", "New {label} (1–65,535)", label)) }, singleLine = true)
    OutlinedButton(enabled = target != null, modifier = touch, onClick = { target?.let(submit) }) {
        Text(if (target == null) tr("client_transfer_limits_panel.set", "Set {label}", label) else tr("client_transfer_limits_panel.set_to", "Set {label} to {target}", label, target))
    }
    if (shown.allowsUnlimitedCount && count != -1L) {
        OutlinedButton(modifier = touch, onClick = { submit(-1L) }) { Text(tr("client_transfer_limits_panel.turn_off_this_transfers",
            "Turn off this transfer’s {label}",
            label)) }
    }
}

internal fun bandwidthPriorityName(value: Long) = when (value) {
    -1L -> tr("common.low", "Low")
    0L -> tr("common.normal", "Normal")
    1L -> tr("common.high", "High")
    else -> error(tr("client_transfer_limits_panel.unsupported_bandwidth_priority", "Unsupported bandwidth priority"))
}

@Composable
private fun TransmissionBandwidthControls(shown: ClientTransferLimits, current: () -> Boolean,
    review: (NativeSettingsDraft) -> Unit, submit: (String, Long) -> Unit
) {
    val touch = Modifier.heightIn(min = 48.dp)
    shown.honorsSession?.let { on ->
        OutlinedButton(modifier = touch, onClick = {
            if (current()) review(NativeSettingsDraft("session-limits", if (on) 0L else 1L))
        }) { Text(if (on) tr("client_transfer_limits_panel.review_ignoring_session_speed_limits", "Review ignoring session speed limits") else tr("client_transfer_limits_panel.review_honoring_session_speed_limits",
            "Review honoring session speed limits")) }
    }
    shown.bandwidthPriority?.let { BandwidthPriorityChoice(it, current, submit) }
}

@Composable
private fun BandwidthPriorityChoice(priority: Long, current: () -> Boolean, submit: (String, Long) -> Unit) {
    val touch = Modifier.heightIn(min = 48.dp)
    Text(tr("client_transfer_limits_panel.bandwidth_priority",
        "Bandwidth priority · {bandwidthPriorityName}",
        bandwidthPriorityName(priority)))
    Text(tr("client_transfer_limits_panel.affects_how_transmission_shares_bandwidth_between_runnin",
        "Affects how Transmission shares bandwidth between running transfers. Queue position and file priorities stay the same."))
    for (next in -1L..1L) if (next != priority) {
        OutlinedButton(modifier = touch, onClick = { if (current()) submit("bandwidth-priority", next) }) {
            Text(tr("client_transfer_limits_panel.set_bandwidth_priority_to",
                "Set bandwidth priority to {bandwidthPriorityName}",
                bandwidthPriorityName(next)))
        }
    }
}
