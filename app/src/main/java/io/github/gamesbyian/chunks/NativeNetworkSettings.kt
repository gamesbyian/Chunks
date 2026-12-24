package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientConnectionPreset
import io.github.gamesbyian.chunks.rpc.ClientConnectionPresetRunner
import io.github.gamesbyian.chunks.rpc.ConnectionPresetJournal
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The client's network and peer settings; switches and peer limits change one reviewed field at a time. */
@Composable
internal fun NativeNetworkSettings(
    label: String, kind: String, editor: ClientNetworkEditor, restartNote: String? = null,
    /** The caller's exact-client authority (selected profile, account), re-checked up to the wire. */
    ownerCurrent: () -> Boolean = { true },
    /** The exact verified client this screen is bound to; keeps Go back across leaving the screen. */
    presetJournalKey: String? = null,
    /** The same client when it is saved, by profile and account; keeps Go back after Chunks closes. */
    presetSavedKey: String? = null,
    load: suspend () -> NativeNetwork?
) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var network by remember(editor) { mutableStateOf<NativeNetwork?>(null) }
    var imported by remember(editor) { mutableStateOf<NetworkTarget?>(null) }
    var editing by remember(editor) { mutableStateOf<NetworkField?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    // O042: a preset under review, and the exact values from before the last preset the client confirmed.
    var presetPlan by remember(editor) { mutableStateOf<PresetPlan?>(null) }
    var beforePreset by remember(editor, presetJournalKey) {
        mutableStateOf(presetJournalKey?.let(ConnectionPresetJournal::earlier))
    }
    val presetStore = androidx.compose.ui.platform.LocalContext.current.applicationContext.let { app ->
        remember(app) { ConnectionPresetStore(app) }
    }
    LaunchedEffect(editor, presetSavedKey) {
        val saved = presetSavedKey?.let { withContext(Dispatchers.IO) { presetStore.read(it) } }
        if (saved != null && beforePreset == null && !applying) beforePreset = saved
    }
    val runner = remember(editor) { ClientConnectionPresetRunner(editor) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    // The authority this reading was taken under; Apply needs both to be current.
    var reviewedAuthority by remember(editor) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    LaunchedEffect(editor, refresh) {
        loading = true
        network = null
        reviewedAuthority = null
        try {
            val witness = guard.capture()
            network = withTimeoutOrNull(45_000) { load() }
            reviewedAuthority = witness
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            network = null // The reply may contain private account information.
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$kind · Network & peers", style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> "Changing this client's network setting…"
            loading -> "Reading this client's network settings…"
            network != null -> "Network settings confirmed by this client."
            else -> "Could not confirm network settings for this client."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = network
        current?.let {
            CopyableClientSettingValues(editor, networkLines(it), "Copy network settings") {
                network === current && !loading && !applying
            }
        }
        if (current != null) restartNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        val plan = presetPlan
        if (current != null && !loading && !applying) {
            if (plan != null) {
                PresetReview(label, current, plan, restartNote, onCancel = { presetPlan = null }) {
                    var progress: ClientConnectionPresetRunner.Run? = null
                    guard.start(scope, reviewedAuthority, stillReviewed = { presetPlan === plan && network === current },
                        begin = { applying = true },
                        edit = {
                            // Saved before the first change, so the way back survives a stop in the middle.
                            if (!plan.reversal) presetSavedKey?.let { key ->
                                withContext(Dispatchers.IO) { presetStore.write(key, ClientConnectionPreset.values(current)) }
                            }
                            runner.run(current, plan.changes) { progress = it }.outcome
                        },
                        settle = { outcome ->
                            val applied = progress?.applied.orEmpty()
                            val complete = outcome is SettingEditOutcome.Verified || outcome is SettingEditOutcome.Unchanged
                            val stoppedAt = progress?.stoppedAt
                                ?: if (complete) null else plan.changes.map { it.first }.firstOrNull { it !in applied }
                            result = presetOutcomeText(plan, applied, stoppedAt, outcome)
                            beforePreset = when {
                                plan.reversal && stoppedAt == null -> null
                                // An unconfirmed first step may still have changed the client.
                                !plan.reversal && (applied.isNotEmpty() || outcome is SettingEditOutcome.Uncertain) -> ClientConnectionPreset.values(current)
                                else -> beforePreset
                            }
                            presetJournalKey?.let { ConnectionPresetJournal.record(it, beforePreset) }
                            presetSavedKey?.let { presetStore.write(it, beforePreset, wait = false) }
                            presetPlan = null
                            refresh++ // Every outcome is followed by a fresh read; nothing is re-sent.
                        },
                        release = { applying = false })
                }
            } else if (field == null) {
                PortableNetworkSettings.client(kind)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableNetworkSettings.capture(client, current),
                        transferLabel = "Transfer peer limits",
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableNetworkSettings.review(current, key, value) != null },
                        onReview = { draft ->
                            PortableNetworkSettings.review(current, draft.key, draft.value)?.let { (choice, target) ->
                                result = null
                                imported = target
                                editing = choice
                            }
                        }) {
                        ownerCurrent() && network === current && !loading && !applying && editing == null && presetPlan == null
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NetworkField.entries.filter { ClientNetworkEditor.present(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; imported = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${networkFieldName(candidate)}") }
                    }
                }
                if (ClientConnectionPreset.available(current)) {
                    Text("Connection preset", style = MaterialTheme.typography.titleSmall)
                    Text("Changes only this client's peer limits" +
                        (if (current.uploadSlotsGlobal != null || current.uploadSlotsPerTorrent != null) " and upload slots" else "") +
                        ", one at a time, each confirmed by the client before the next.",
                        style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ClientConnectionPreset.entries.forEach { preset ->
                            val changes = preset.changes(current)
                            OutlinedButton(onClick = {
                                result = null
                                presetPlan = PresetPlan(preset.label, preset.reason, changes, false)
                            }, enabled = changes.isNotEmpty(),
                                modifier = Modifier.heightIn(min = 48.dp).testTag(NETWORK_PRESET_TAG + "." + preset.name.lowercase())) {
                                Text(if (changes.isEmpty()) "${preset.label} (already set)" else "Review ${preset.label}")
                            }
                        }
                        val earlier = beforePreset
                        val back = earlier?.let { ClientConnectionPreset.reversal(it, current) }.orEmpty()
                        if (back.isNotEmpty()) OutlinedButton(onClick = {
                            result = null
                            presetPlan = PresetPlan("the earlier values", "Puts back the exact values this client " +
                                "reported before the last preset.", back, true)
                        }, modifier = Modifier.heightIn(min = 48.dp).testTag("$NETWORK_PRESET_TAG.back")) {
                            Text("Go back to the earlier values")
                        }
                    }
                }
            } else {
                NetworkEditReview(label, current, field, restartNote, imported, onCancel = { editing = null; imported = null }) { target ->
                    guard.start(scope, reviewedAuthority, stillReviewed = { editing == field && network === current },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            result = networkOutcomeText(networkFieldName(field), outcome)
                            imported = null
                            editing = null
                            refresh++ // Every outcome is followed by a fresh read; nothing is re-sent.
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { editing = null; imported = null; presetPlan = null; loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh network settings") }
    }
}

/** qBittorrent's daemon-level status, independent of the configured port and peer-direction reads. */
@Composable
internal fun QBittorrentPeerConnectionCheck(client: QBittorrentClient) {
    var request by remember(client) { mutableIntStateOf(0) }
    var checking by remember(client) { mutableStateOf(false) }
    var report by remember(client) { mutableStateOf<String?>(null) }
    LaunchedEffect(client, request) {
        if (request == 0) return@LaunchedEffect
        report = when (withTimeoutOrNull(15_000) { client.peerConnectionStatus() }) {
            QBittorrentClient.PeerConnectionStatus.CONNECTED -> "qBittorrent reports Connected."
            QBittorrentClient.PeerConnectionStatus.FIREWALLED -> "qBittorrent reports Firewalled."
            QBittorrentClient.PeerConnectionStatus.DISCONNECTED -> "qBittorrent reports Disconnected."
            null -> "qBittorrent's peer connection status could not be confirmed."
        }
        checking = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            checking = true
            report = null
            request++
        }, enabled = !checking, modifier = Modifier.heightIn(min = 48.dp)) { Text("Check peer connection status") }
        val message = if (checking) "Reading peer connection status…" else report
        message?.let {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(it)
                if (!checking) Text("External port reachability remains unverified.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun NetworkEditReview(
    label: String, reviewed: NativeNetwork, field: NetworkField, restartNote: String?, initial: NetworkTarget?,
    onCancel: () -> Unit, onApply: (NetworkTarget) -> Unit
) {
    var draft by remember(field) { mutableStateOf("") }
    var target by remember(field, initial) { mutableStateOf(initial) }
    val chosen = target
    val switch = ClientNetworkEditor.switchOf(reviewed, field)
    if (chosen == null) {
        if (switch != null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { target = NetworkTarget.Switch(!switch) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (switch) "Review turning off" else "Review turning on")
                }
                OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            }
        } else {
            if (field == NetworkField.SEED_PEERS)
                Text("Choose ${maxOf(1L, reviewed.seedPeerMinimum ?: 1L)} to 65,535 peers, or keep the normal limit.")
            if (field == NetworkField.SEED_MINIMUM) {
                val cap = minOf(requireNotNull(ClientNetworkEditor.seedMaximum(reviewed)), ClientNetworkEditor.MAX_PEERS)
                Text("Choose 1 to $cap peers, or inherit the normal minimum of ${reviewed.normalMinimum?.count} peers.")
            }
            if (field == NetworkField.NORMAL_MINIMUM) {
                val cap = requireNotNull(reviewed.peersPerTorrent).count
                val seed = reviewed.seedPeerLimit?.takeIf { reviewed.seedInheritsMinimum && it > 0 }
                Text("Choose 1 to ${minOf(cap, seed ?: cap, ClientNetworkEditor.MAX_PEERS)} peers." +
                    if (reviewed.seedInheritsMinimum) " Seeds also inherit this minimum." else "")
            }
            if (field == NetworkField.ATTEMPTS_PER_SECOND)
                Text("Choose 1 to 100 outgoing peer connection attempts per second. Higher rates can strain a router.")
            if (field.globalCeiling) Text("Choose 0 to 65535 slots. " + GLOBAL_SLOTS)
            if (field.slotMinimum) {
                val maximum = if (field == NetworkField.MIN_UPLOAD_SLOTS) reviewed.uploadSlotsPerTorrent
                    else reviewed.downloadSlotsPerTorrent
                Text("Choose 0 to ${maximum?.count} slots. Zero sets no minimum. This default applies when loading transfers.")
            }
            val count = draft.toLongOrNull()
            val valid = count != null && ClientNetworkEditor.representable(reviewed, field, NetworkTarget.Count(count)) == null
            OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(5) },
                label = { Text("New ${networkFieldName(field)} (${networkCountUnit(field)})") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { target = NetworkTarget.Count(requireNotNull(count)) }, enabled = valid,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review limit") }
                if (field.canInherit) OutlinedButton(
                    enabled = ClientNetworkEditor.representable(reviewed, field, NetworkTarget.Inherit) == null, onClick = { target = NetworkTarget.Inherit },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(if (field == NetworkField.SEED_MINIMUM) "Review using normal minimum" else "Review using normal limit") }
                if (reviewed.unlimitedPeersExpressible && field != NetworkField.ATTEMPTS_PER_SECOND) OutlinedButton(onClick = { target = NetworkTarget.Unlimited },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review unlimited") }
                OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            }
        }
    } else {
        val value = when (chosen) {
            is NetworkTarget.Switch -> if (chosen.on) "on" else "off"
            NetworkTarget.Inherit -> if (field == NetworkField.SEED_MINIMUM) "use the normal minimum" else "use the normal limit"
            NetworkTarget.Unlimited -> "unlimited"
            is NetworkTarget.Count -> "${chosen.count} ${networkCountUnit(field)}"
        }
        val discovery = if (chosen is NetworkTarget.Switch && chosen.on &&
            field in setOf(NetworkField.DHT, NetworkField.PEX, NetworkField.LSD))
            " The client will find and announce to more peers; clients still keep this off for private torrents." else ""
        if (field.canInherit)
            Text("Set the ${networkFieldName(field)} on $label to $value? rTorrent uses it when loading complete jobs " +
                "and may apply it at download completion. Existing seeds can keep their current limits. " +
                "Restarting the client may reset this setting.")
        else if (field.globalCeiling) {
            val (up, down) = requireNotNull(reviewed.slotRatesKiB)
            Text("Set ${networkFieldName(field)} on $label to $value? " + GLOBAL_SLOTS +
                " rTorrent reapplies both rates ($up KiB/s up, $down KiB/s down). Avoid simultaneous rate edits. Restart can reset this.")
        }
        else if (reviewed.transferDefaults && chosen is NetworkTarget.Count)
            Text("Set ${networkFieldName(field)} on $label to $value? " + DEFAULT_LIMITS + restartNote?.let { " $it" }.orEmpty())
        else Text("Set ${networkFieldName(field)} on $label to $value? This changes the client itself and applies to every " +
            "transfer on it, not only those added with Chunks.$discovery" + restartNote?.let { " $it" }.orEmpty())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

private const val GLOBAL_SLOTS = "The ceiling applies across live jobs. Zero clears this ceiling. Bandwidth rules can still limit slots."
private const val DEFAULT_LIMITS = "rTorrent uses these defaults when loading transfers. Existing jobs can keep their own limits."

internal const val NETWORK_PRESET_TAG = "chunks.native_network.preset"

/** O042: what a preset (or its reversal) will change, as reviewed. */
internal class PresetPlan(
    val title: String, val reason: String, val changes: List<Pair<NetworkField, NetworkTarget>>, val reversal: Boolean
)

@Composable
private fun PresetReview(
    label: String, reviewed: NativeNetwork, plan: PresetPlan, restartNote: String?,
    onCancel: () -> Unit, onApply: () -> Unit
) {
    Text(if (plan.reversal) "Go back to the earlier values on $label?" else "Use ${plan.title} on $label?",
        style = MaterialTheme.typography.titleSmall)
    Text(plan.reason)
    plan.changes.forEach { (field, target) ->
        Text("${networkFieldTitle(field)} · ${limitText(ClientNetworkEditor.limitOf(reviewed, field))} → ${targetText(target)}")
    }
    Text((if (reviewed.transferDefaults) "$DEFAULT_LIMITS " else
        "This changes the client itself and applies to every transfer on it, not only those added with Chunks. ") +
        "Each change is confirmed by the client before the next is sent; if one is not confirmed, the rest are not sent." +
        restartNote?.let { " $it" }.orEmpty())
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onApply, modifier = Modifier.heightIn(min = 48.dp).testTag("$NETWORK_PRESET_TAG.apply")) {
            Text(if (plan.reversal) "Go back" else "Apply preset")
        }
        OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
    }
}

private fun limitText(limit: NativeNetwork.Limit?) = when {
    limit == null -> "not reported"
    limit.limited -> limit.count.toString()
    else -> "unlimited"
}

private fun targetText(target: NetworkTarget) = when (target) {
    is NetworkTarget.Count -> target.count.toString()
    NetworkTarget.Inherit -> "normal limit"
    NetworkTarget.Unlimited -> "unlimited"
    is NetworkTarget.Switch -> if (target.on) "on" else "off"
}

internal fun presetOutcomeText(
    plan: PresetPlan, applied: List<NetworkField>, stoppedAt: NetworkField?, outcome: SettingEditOutcome<NativeNetwork>
): String {
    val changed = applied.joinToString(", ") { networkFieldName(it) }
    if (stoppedAt == null) return when {
        applied.isEmpty() -> "No change sent: the client already reports these values."
        plan.reversal -> "Back to the earlier values: the client confirmed the $changed."
        else -> "${plan.title} applied: the client confirmed the $changed."
    }
    val before = if (applied.isEmpty()) "Nothing was changed before it." else "Already confirmed: the $changed."
    return "Stopped at the ${networkFieldName(stoppedAt)}. ${networkOutcomeText(networkFieldName(stoppedAt), outcome)} " +
        "$before The remaining changes were not sent."
}

/** F08.07: the client's peer port is not how Chunks reaches the client, and is not a reachability result. */
internal const val PEER_PORT_DISTINCTION = "The client reports its configured BitTorrent peer port. " +
    "Its bound listener and whether peers can reach it are unverified. Chunks connects through the management endpoint."

internal fun networkLines(network: NativeNetwork): List<String> = buildList {
    network.listenPort?.let {
        add("Configured peer port · $it (read-only here)")
        add(PEER_PORT_DISTINCTION)
    }
    network.randomPortOnRestart?.let {
        add(if (it) "Choose a random peer port on restart · on" else "Choose a random peer port on restart · off")
    }
    network.encryption?.let {
        add("Encryption · " + when (it) {
            NativeNetwork.Encryption.REQUIRED -> "required"
            NativeNetwork.Encryption.PREFERRED -> "preferred"
            NativeNetwork.Encryption.ALLOWED -> "allowed"
            NativeNetwork.Encryption.DISABLED -> "off"
            NativeNetwork.Encryption.UNKNOWN -> "not recognised"
        } + " (read-only here)")
    }
    if (network.transferDefaults) add(DEFAULT_LIMITS)
    if (network.slotRatesKiB != null) add(GLOBAL_SLOTS)
    network.seedPeerMinimum?.let {
        add("Seed peer minimum · " + if (network.seedInheritsMinimum) "Normal minimum ($it)" else it.toString())
    }
    network.seedPeerLimit?.let { add("Seed peer default · " + if (it == -1L) "Normal limit" else it.toString()) }
    for (field in NetworkField.entries) {
        ClientNetworkEditor.switchOf(network, field)?.let { add("${networkFieldTitle(field)} · ${if (it) "on" else "off"}") }
        ClientNetworkEditor.limitOf(network, field)?.let {
            add("${networkFieldTitle(field)} · ${if (it.limited) it.count.toString() else "unlimited"}")
        }
    }
}

private fun networkFieldTitle(field: NetworkField) = when (field) {
    NetworkField.DHT -> "DHT"
    NetworkField.PEX -> "Peer exchange"
    NetworkField.LSD -> "Local peer discovery"
    NetworkField.PORT_FORWARDING -> "Automatic port forwarding"
    NetworkField.PEERS_GLOBAL -> "Peer connections, all transfers"
    NetworkField.PEERS_PER_TORRENT -> "Peer connections per transfer"
    NetworkField.ATTEMPTS_PER_SECOND -> "Outgoing peer connection attempts per second"
    NetworkField.GLOBAL_UPLOAD_CEILING -> "Global upload slot ceiling"
    NetworkField.GLOBAL_DOWNLOAD_CEILING -> "Global download slot ceiling"
    NetworkField.UPLOAD_SLOTS_GLOBAL -> "Upload slots, all transfers"
    NetworkField.UPLOAD_SLOTS_PER_TORRENT -> "Upload slots per transfer"
    NetworkField.NORMAL_MINIMUM -> "Minimum peers per transfer"
    NetworkField.SEED_MINIMUM -> "Seed peer minimum"
    NetworkField.SEED_PEERS -> "Seed peer default"
    NetworkField.MIN_UPLOAD_SLOTS -> "Minimum upload slots per transfer"
    NetworkField.MIN_DOWNLOAD_SLOTS -> "Minimum download slots per transfer"
    NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> "Download slots per transfer"
}

private fun networkCountUnit(field: NetworkField) = ClientNetworkEditor.countUnit(field)

internal fun networkFieldName(field: NetworkField) = when (field) {
    NetworkField.DHT -> "DHT"
    NetworkField.PEX -> "peer exchange"
    NetworkField.LSD -> "local peer discovery"
    NetworkField.PORT_FORWARDING -> "automatic port forwarding"
    NetworkField.PEERS_GLOBAL -> "overall peer limit"
    NetworkField.PEERS_PER_TORRENT -> "per-transfer peer limit"
    NetworkField.ATTEMPTS_PER_SECOND -> "outgoing peer connection attempts per second"
    NetworkField.GLOBAL_UPLOAD_CEILING -> "global upload slot ceiling"
    NetworkField.GLOBAL_DOWNLOAD_CEILING -> "global download slot ceiling"
    NetworkField.UPLOAD_SLOTS_GLOBAL -> "overall upload-slot limit"
    NetworkField.UPLOAD_SLOTS_PER_TORRENT -> "per-transfer upload-slot limit"
    NetworkField.NORMAL_MINIMUM -> "minimum peers per transfer"
    NetworkField.SEED_MINIMUM -> "seed peer minimum"
    NetworkField.SEED_PEERS -> "seed peer default"
    NetworkField.MIN_UPLOAD_SLOTS -> "Minimum upload slots per transfer"
    NetworkField.MIN_DOWNLOAD_SLOTS -> "Minimum download slots per transfer"
    NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> "per-transfer download-slot limit"
}

private fun networkOutcomeText(name: String, outcome: SettingEditOutcome<NativeNetwork>): String = when (outcome) {
    is SettingEditOutcome.Verified -> "Changed: the client now reports the new $name setting."
    is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that $name setting."
    is SettingEditOutcome.ChangedSinceReview ->
        "No change sent: the client's network settings changed since you reviewed them. Check the current values."
    is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
    is SettingEditOutcome.Pending ->
        "The client accepted the request but does not yet report exactly the new $name setting. Check before trying again."
    is SettingEditOutcome.Uncertain ->
        "Not confirmed: the client may have changed the $name setting. Check the current values before trying again."
}
