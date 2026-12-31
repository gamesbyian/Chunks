package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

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
    val read = rememberReviewedSettingRead(guard, load = load)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("native_network_settings.network_peers", "{kind} · Network & peers", kind), style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> tr("native_network_settings.changing_this_clients_network_setting", "Changing this client's network setting…")
            read.loading -> tr("native_network_settings.reading_this_clients_network_settings", "Reading this client's network settings…")
            read.current != null -> tr("native_network_settings.network_settings_confirmed_by_this_client",
                "Network settings confirmed by this client.")
            else -> tr("native_network_settings.could_not_confirm_network_settings_for_this",
                "Could not confirm network settings for this client.")
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = read.current
        current?.let {
            CopyableClientSettingValues(editor, networkLines(it), tr("native_network_settings.copy_network_settings",
                "Copy network settings")) {
                read.current === current && !read.loading && !applying
            }
        }
        if (current != null) restartNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        val plan = presetPlan
        if (current != null && !read.loading && !applying) {
            if (plan != null) {
                PresetReview(label, current, plan, restartNote, onCancel = { presetPlan = null }) {
                    var progress: ClientConnectionPresetRunner.Run? = null
                    guard.start(scope, read.witness, stillReviewed = { presetPlan === plan && read.current === current },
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
                            read.refresh() // Every outcome is followed by a fresh read; nothing is re-sent.
                        },
                        release = { applying = false })
                }
            } else if (field == null) {
                NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.NETWORK)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableNetworkSettings.capture(client, current),
                        transferLabel = tr("native_network_settings.transfer_peer_limits", "Transfer peer limits"),
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableNetworkSettings.review(client, current, key, value) != null },
                        onReview = { draft ->
                            PortableNetworkSettings.review(client, current, draft.key, draft.value)?.let { (choice, target) ->
                                result = null
                                imported = target
                                editing = choice
                            }
                        }) {
                        ownerCurrent() && read.current === current && !read.loading && !applying && editing == null && presetPlan == null
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NetworkField.entries.filter { ClientNetworkEditor.present(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; imported = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_network_settings.change",
                                "Change {networkFieldName}",
                                networkFieldName(candidate))) }
                    }
                }
                if (ClientConnectionPreset.available(current)) {
                    Text(tr("common.connection_preset", "Connection preset"), style = MaterialTheme.typography.titleSmall)
                    Text(tr("native_network_settings.changes_only_this_clients_peer_limits_and",
                        "Changes only this client's peer limits{uploadSlotsGlobal, select, yes { and upload slots} other {}}, one at " +
                        "a time, each confirmed by the client before the next.",
                        current.uploadSlotsGlobal != null || current.uploadSlotsPerTorrent != null),
                        style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ClientConnectionPreset.entries.forEach { preset ->
                            val changes = preset.changes(current)
                            OutlinedButton(onClick = {
                                result = null
                                presetPlan = PresetPlan(preset.label, preset.reason, changes, false)
                            }, enabled = changes.isNotEmpty(),
                                modifier = Modifier.heightIn(min = 48.dp).testTag(NETWORK_PRESET_TAG + "." + preset.name.lowercase())) {
                                Text(if (changes.isEmpty()) tr("common.already_set", "{presetLabel} (already set)", preset.label) else tr("common.review_2",
                                    "Review {presetLabel}",
                                    preset.label))
                            }
                        }
                        val earlier = beforePreset
                        val back = earlier?.let { ClientConnectionPreset.reversal(it, current) }.orEmpty()
                        if (back.isNotEmpty()) OutlinedButton(onClick = {
                            result = null
                            presetPlan = PresetPlan(tr("native_network_settings.the_earlier_values", "the earlier values"), tr("native_network_settings.puts_back_the_exact_values_this_client",
                                "Puts back the exact values this client reported before the last preset."), back, true)
                        }, modifier = Modifier.heightIn(min = 48.dp).testTag("$NETWORK_PRESET_TAG.back")) {
                            Text(tr("native_network_settings.go_back_to_the_earlier_values", "Go back to the earlier values"))
                        }
                    }
                }
            } else {
                NetworkEditReview(label, current, field, restartNote, imported, onCancel = { editing = null; imported = null }) { target ->
                    guard.start(scope, read.witness, stillReviewed = { editing == field && read.current === current },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            result = networkOutcomeText(networkFieldName(field), outcome)
                            imported = null
                            editing = null
                            read.refresh() // Every outcome is followed by a fresh read; nothing is re-sent.
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { editing = null; imported = null; presetPlan = null; read.refresh() }, enabled = !read.loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("native_network_settings.refresh_network_settings",
                "Refresh network settings")) }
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
            QBittorrentClient.PeerConnectionStatus.CONNECTED -> tr("native_network_settings.qbittorrent_reports_connected",
                "qBittorrent reports Connected.")
            QBittorrentClient.PeerConnectionStatus.FIREWALLED -> tr("native_network_settings.qbittorrent_reports_firewalled",
                "qBittorrent reports Firewalled.")
            QBittorrentClient.PeerConnectionStatus.DISCONNECTED -> tr("native_network_settings.qbittorrent_reports_disconnected",
                "qBittorrent reports Disconnected.")
            null -> tr("native_network_settings.qbittorrents_peer_connection_status_could_not_be",
                "qBittorrent's peer connection status could not be confirmed.")
        }
        checking = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            checking = true
            report = null
            request++
        }, enabled = !checking, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_network_settings.check_peer_connection_status",
            "Check peer connection status")) }
        val message = if (checking) tr("native_network_settings.reading_peer_connection_status", "Reading peer connection status…") else report
        message?.let {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(it)
                if (!checking) Text(tr("native_network_settings.external_port_reachability_remains_unverified",
                    "External port reachability remains unverified."), style = MaterialTheme.typography.bodySmall)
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
                    Text(if (switch) tr("native_network_settings.review_turning_off", "Review turning off") else tr("native_network_settings.review_turning_on", "Review turning on"))
                }
                OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
            }
        } else {
            if (field == NetworkField.SEED_PEERS)
                Text(tr("native_network_settings.choose_to_65_535_peers_or_keep",
                    "Choose {maxOf} to 65,535 peers, or keep the normal limit.",
                    maxOf(1L, reviewed.seedPeerMinimum ?: 1L)))
            if (field == NetworkField.SEED_MINIMUM) {
                val cap = minOf(requireNotNull(ClientNetworkEditor.seedMaximum(reviewed)), ClientNetworkEditor.MAX_PEERS)
                Text(tr("native_network_settings.choose_1_to_peers_or_inherit_the",
                    "Choose 1 to {cap} peers, or inherit the normal minimum of {normalMinimumCount} peers.",
                    cap, reviewed.normalMinimum?.count))
            }
            if (field == NetworkField.NORMAL_MINIMUM) {
                val cap = requireNotNull(reviewed.peersPerTorrent).count
                val seed = reviewed.seedPeerLimit?.takeIf { reviewed.seedInheritsMinimum && it > 0 }
                Text(tr("native_network_settings.choose_1_to_peers_seeds_also_inherit",
                    "Choose 1 to {minOf} peers.{seedInheritsMinimum, select, yes { Seeds also inherit this minimum.} other {}}",
                    minOf(cap, seed ?: cap, ClientNetworkEditor.MAX_PEERS), reviewed.seedInheritsMinimum))
            }
            if (field == NetworkField.ATTEMPTS_PER_SECOND)
                Text(tr("native_network_settings.choose_1_to_100_outgoing_peer_connection",
                    "Choose 1 to 100 outgoing peer connection attempts per second. Higher rates can strain a router."))
            if (field.globalCeiling) Text(tr("native_network_settings.choose_0_to_65535_slots",
                "Choose 0 to 65535 slots. {globalSLOTS}",
                GLOBAL_SLOTS))
            if (field.slotMinimum) {
                val maximum = if (field == NetworkField.MIN_UPLOAD_SLOTS) reviewed.uploadSlotsPerTorrent
                    else reviewed.downloadSlotsPerTorrent
                Text(tr("native_network_settings.choose_0_to_slots_zero_sets_no",
                    "Choose 0 to {maximumCount} slots. Zero sets no minimum. This default applies when loading transfers.",
                    maximum?.count))
            }
            val count = draft.toLongOrNull()
            val valid = count != null && ClientNetworkEditor.representable(reviewed, field, NetworkTarget.Count(count)) == null
            OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(5) },
                label = { Text(tr("native_network_settings.new",
                    "New {networkFieldName} ({networkCountUnit})",
                    networkFieldName(field), networkCountUnit(field))) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { target = NetworkTarget.Count(requireNotNull(count)) }, enabled = valid,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_limit", "Review limit")) }
                if (field.canInherit) OutlinedButton(
                    enabled = ClientNetworkEditor.representable(reviewed, field, NetworkTarget.Inherit) == null, onClick = { target = NetworkTarget.Inherit },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(if (field == NetworkField.SEED_MINIMUM) tr("native_network_settings.review_using_normal_minimum",
                        "Review using normal minimum") else tr("native_network_settings.review_using_normal_limit",
                        "Review using normal limit")) }
                if (reviewed.unlimitedPeersExpressible && field != NetworkField.ATTEMPTS_PER_SECOND) OutlinedButton(onClick = { target = NetworkTarget.Unlimited },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_unlimited", "Review unlimited")) }
                OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
            }
        }
    } else {
        val value = when (chosen) {
            is NetworkTarget.Switch -> if (chosen.on) tr("native_network_settings.on", "on") else tr("common.off_2", "off")
            NetworkTarget.Inherit -> if (field == NetworkField.SEED_MINIMUM) tr("native_network_settings.use_the_normal_minimum",
                "use the normal minimum") else tr("native_network_settings.use_the_normal_limit",
                "use the normal limit")
            NetworkTarget.Unlimited -> tr("common.unlimited_2", "unlimited")
            is NetworkTarget.Count -> "${chosen.count} ${networkCountUnit(field)}"
        }
        val discovery = if (chosen is NetworkTarget.Switch && chosen.on &&
            field in setOf(NetworkField.DHT, NetworkField.PEX, NetworkField.LSD))
            tr("native_network_settings.the_client_will_find_and_announce_to",
                " The client will find and announce to more peers; clients still keep this off for private torrents.") else ""
        if (field.canInherit)
            Text(tr("native_network_settings.set_the_on_to_rtorrent_uses_it",
                "Set the {networkFieldName} on {label} to {value}? rTorrent uses it when loading complete jobs and may apply it at " +
                "download completion. Existing seeds can keep their current limits. Restarting the client may reset this setting.",
                networkFieldName(field), label, value))
        else if (field.globalCeiling) {
            val (up, down) = requireNotNull(reviewed.slotRatesKiB)
            Text(tr("native_network_settings.set_on_to_rtorrent_reapplies_both_rates",
                "Set {networkFieldName} on {label} to {value}? {globalSLOTS} rTorrent reapplies both rates ({up} KiB/s up, {down} " +
                "KiB/s down). Avoid simultaneous rate edits. Restart can reset this.",
                networkFieldName(field), label, value, GLOBAL_SLOTS, up, down))
        }
        else if (reviewed.transferDefaults && chosen is NetworkTarget.Count)
            Text(tr("native_network_settings.set_on_to",
                "Set {networkFieldName} on {label} to {value}? {defaultLIMITS}{restartNote}",
                networkFieldName(field), label, value, DEFAULT_LIMITS, restartNote?.let { " $it" }.orEmpty()))
        else Text(tr("native_network_settings.set_on_to_this_changes_the_client",
            "Set {networkFieldName} on {label} to {value}? This changes the client itself and applies to every transfer on it, not " +
            "only those added with Chunks.{discovery}{restartNote}",
            networkFieldName(field), label, value, discovery, restartNote?.let { " $it" }.orEmpty()))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_change",
                "Apply change")) }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}

private val GLOBAL_SLOTS: String get() = tr("native_network_settings.the_ceiling_applies_across_live_jobs_zero",
    "The ceiling applies across live jobs. Zero clears this ceiling. Bandwidth rules can still limit slots.")
private val DEFAULT_LIMITS: String get() = tr("native_network_settings.rtorrent_uses_these_defaults_when_loading_transfers",
    "rTorrent uses these defaults when loading transfers. Existing jobs can keep their own limits.")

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
    Text(if (plan.reversal) tr("native_network_settings.go_back_to_the_earlier_values_on",
        "Go back to the earlier values on {label}?",
        label) else tr("native_network_settings.use_on",
        "Use {planTitle} on {label}?",
        plan.title, label),
        style = MaterialTheme.typography.titleSmall)
    Text(plan.reason)
    plan.changes.forEach { (field, target) ->
        Text("${networkFieldTitle(field)} · ${limitText(ClientNetworkEditor.limitOf(reviewed, field))} → ${targetText(target)}")
    }
    Text((if (reviewed.transferDefaults) "$DEFAULT_LIMITS " else
        tr("native_network_settings.this_changes_the_client_itself_and_applies",
            "This changes the client itself and applies to every transfer on it, not only those added with Chunks. ")) +
        tr("native_network_settings.each_change_is_confirmed_by_the_client",
            "Each change is confirmed by the client before the next is sent; if one is not confirmed, the rest are not sent.") +
        restartNote?.let { " $it" }.orEmpty())
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onApply, modifier = Modifier.heightIn(min = 48.dp).testTag("$NETWORK_PRESET_TAG.apply")) {
            Text(if (plan.reversal) tr("common.go_back", "Go back") else tr("common.apply_preset", "Apply preset"))
        }
        OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
    }
}

private fun limitText(limit: NativeNetwork.Limit?) = when {
    limit == null -> tr("common.not_reported", "not reported")
    limit.limited -> limit.count.toString()
    else -> tr("common.unlimited_2", "unlimited")
}

private fun targetText(target: NetworkTarget) = when (target) {
    is NetworkTarget.Count -> target.count.toString()
    NetworkTarget.Inherit -> tr("native_network_settings.normal_limit", "normal limit")
    NetworkTarget.Unlimited -> tr("common.unlimited_2", "unlimited")
    is NetworkTarget.Switch -> if (target.on) tr("native_network_settings.on", "on") else tr("common.off_2", "off")
}

internal fun presetOutcomeText(
    plan: PresetPlan, applied: List<NetworkField>, stoppedAt: NetworkField?, outcome: SettingEditOutcome<NativeNetwork>
): String {
    val changed = applied.joinToString(", ") { networkFieldName(it) }
    if (stoppedAt == null) return when {
        applied.isEmpty() -> tr("native_network_settings.no_change_sent_the_client_already_reports",
            "No change sent: the client already reports these values.")
        plan.reversal -> tr("native_network_settings.back_to_the_earlier_values_the_client",
            "Back to the earlier values: the client confirmed the {changed}.",
            changed)
        else -> tr("native_network_settings.applied_the_client_confirmed_the",
            "{planTitle} applied: the client confirmed the {changed}.",
            plan.title, changed)
    }
    val before = if (applied.isEmpty()) tr("native_network_settings.nothing_was_changed_before_it", "Nothing was changed before it.") else tr("native_network_settings.already_confirmed_the",
        "Already confirmed: the {changed}.",
        changed)
    return tr("native_network_settings.stopped_at_the_the_remaining_changes_were",
        "Stopped at the {networkFieldName}. {networkOutcomeText} {before} The remaining changes were not sent.",
        networkFieldName(stoppedAt), networkOutcomeText(networkFieldName(stoppedAt), outcome), before)
}

/** F08.07: the client's peer port is not how Chunks reaches the client, and is not a reachability result. */
internal val PEER_PORT_DISTINCTION: String get() = tr("native_network_settings.the_client_reports_its_configured_bittorrent_peer",
    "The client reports its configured BitTorrent peer port. Its bound listener and whether peers can reach it are unverified. Chunks " +
    "connects through the management endpoint.")

internal fun networkLines(network: NativeNetwork): List<String> = buildList {
    network.listenPort?.let {
        add(tr("native_network_settings.configured_peer_port_read_only_here", "Configured peer port · {value} (read-only here)", it))
        add(PEER_PORT_DISTINCTION)
    }
    network.randomPortOnRestart?.let {
        add(if (it) tr("native_network_settings.choose_a_random_peer_port_on_restart", "Choose a random peer port on restart · on") else tr("native_network_settings.choose_a_random_peer_port_on_restart_2",
            "Choose a random peer port on restart · off"))
    }
    network.encryption?.let {
        add(tr("native_network_settings.encryption_read_only_here", "Encryption · {value} (read-only here)", when (it) {
            NativeNetwork.Encryption.REQUIRED -> tr("native_network_settings.required", "required")
            NativeNetwork.Encryption.PREFERRED -> tr("native_network_settings.preferred", "preferred")
            NativeNetwork.Encryption.ALLOWED -> tr("native_network_settings.allowed", "allowed")
            NativeNetwork.Encryption.DISABLED -> tr("common.off_2", "off")
            NativeNetwork.Encryption.UNKNOWN -> tr("native_network_settings.not_recognised", "not recognised")
        }))
    }
    if (network.transferDefaults) add(DEFAULT_LIMITS)
    if (network.slotRatesKiB != null) add(GLOBAL_SLOTS)
    network.seedPeerMinimum?.let {
        add(tr("native_network_settings.seed_peer_minimum",
            "Seed peer minimum · {detail}",
            if (network.seedInheritsMinimum) tr("native_network_settings.normal_minimum",
            "Normal minimum ({value})",
            it) else it.toString()))
    }
    network.seedPeerLimit?.let { add(tr("native_network_settings.seed_peer_default",
        "Seed peer default · {detail}",
        if (it == -1L) tr("common.normal_limit", "Normal limit") else it.toString())) }
    for (field in NetworkField.entries) {
        ClientNetworkEditor.switchOf(network, field)?.let { add("${networkFieldTitle(field)} · ${if (it) "on" else "off"}") }
        ClientNetworkEditor.limitOf(network, field)?.let {
            add("${networkFieldTitle(field)} · ${if (it.limited) it.count.toString() else tr("common.unlimited_2", "unlimited")}")
        }
    }
}

private fun networkFieldTitle(field: NetworkField) = when (field) {
    NetworkField.DHT -> "DHT"
    NetworkField.PEX -> tr("common.peer_exchange", "Peer exchange")
    NetworkField.LSD -> tr("native_network_settings.local_peer_discovery", "Local peer discovery")
    NetworkField.PORT_FORWARDING -> tr("native_network_settings.automatic_port_forwarding", "Automatic port forwarding")
    NetworkField.PEERS_GLOBAL -> tr("native_network_settings.peer_connections_all_transfers", "Peer connections, all transfers")
    NetworkField.PEERS_PER_TORRENT -> tr("native_network_settings.peer_connections_per_transfer", "Peer connections per transfer")
    NetworkField.ATTEMPTS_PER_SECOND -> tr("native_network_settings.outgoing_peer_connection_attempts_per_second",
        "Outgoing peer connection attempts per second")
    NetworkField.GLOBAL_UPLOAD_CEILING -> tr("native_network_settings.global_upload_slot_ceiling", "Global upload slot ceiling")
    NetworkField.GLOBAL_DOWNLOAD_CEILING -> tr("native_network_settings.global_download_slot_ceiling", "Global download slot ceiling")
    NetworkField.UPLOAD_SLOTS_GLOBAL -> tr("native_network_settings.upload_slots_all_transfers", "Upload slots, all transfers")
    NetworkField.UPLOAD_SLOTS_PER_TORRENT -> tr("native_network_settings.upload_slots_per_transfer", "Upload slots per transfer")
    NetworkField.NORMAL_MINIMUM -> tr("native_network_settings.minimum_peers_per_transfer", "Minimum peers per transfer")
    NetworkField.SEED_MINIMUM -> tr("native_network_settings.seed_peer_minimum_2", "Seed peer minimum")
    NetworkField.SEED_PEERS -> tr("native_network_settings.seed_peer_default_2", "Seed peer default")
    NetworkField.MIN_UPLOAD_SLOTS -> tr("native_network_settings.minimum_upload_slots_per_transfer", "Minimum upload slots per transfer")
    NetworkField.MIN_DOWNLOAD_SLOTS -> tr("native_network_settings.minimum_download_slots_per_transfer",
        "Minimum download slots per transfer")
    NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> tr("native_network_settings.download_slots_per_transfer", "Download slots per transfer")
}

private fun networkCountUnit(field: NetworkField) = ClientNetworkEditor.countUnit(field)

internal fun networkFieldName(field: NetworkField) = when (field) {
    NetworkField.DHT -> "DHT"
    NetworkField.PEX -> tr("common.peer_exchange_2", "peer exchange")
    NetworkField.LSD -> tr("native_network_settings.local_peer_discovery_2", "local peer discovery")
    NetworkField.PORT_FORWARDING -> tr("native_network_settings.automatic_port_forwarding_2", "automatic port forwarding")
    NetworkField.PEERS_GLOBAL -> tr("native_network_settings.overall_peer_limit", "overall peer limit")
    NetworkField.PEERS_PER_TORRENT -> tr("native_network_settings.per_transfer_peer_limit", "per-transfer peer limit")
    NetworkField.ATTEMPTS_PER_SECOND -> tr("native_network_settings.outgoing_peer_connection_attempts_per_second_2",
        "outgoing peer connection attempts per second")
    NetworkField.GLOBAL_UPLOAD_CEILING -> tr("native_network_settings.global_upload_slot_ceiling_2", "global upload slot ceiling")
    NetworkField.GLOBAL_DOWNLOAD_CEILING -> tr("native_network_settings.global_download_slot_ceiling_2", "global download slot ceiling")
    NetworkField.UPLOAD_SLOTS_GLOBAL -> tr("native_network_settings.overall_upload_slot_limit", "overall upload-slot limit")
    NetworkField.UPLOAD_SLOTS_PER_TORRENT -> tr("native_network_settings.per_transfer_upload_slot_limit", "per-transfer upload-slot limit")
    NetworkField.NORMAL_MINIMUM -> tr("native_network_settings.minimum_peers_per_transfer_2", "minimum peers per transfer")
    NetworkField.SEED_MINIMUM -> tr("native_network_settings.seed_peer_minimum_3", "seed peer minimum")
    NetworkField.SEED_PEERS -> tr("native_network_settings.seed_peer_default_3", "seed peer default")
    NetworkField.MIN_UPLOAD_SLOTS -> tr("native_network_settings.minimum_upload_slots_per_transfer", "Minimum upload slots per transfer")
    NetworkField.MIN_DOWNLOAD_SLOTS -> tr("native_network_settings.minimum_download_slots_per_transfer",
        "Minimum download slots per transfer")
    NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> tr("native_network_settings.per_transfer_download_slot_limit",
        "per-transfer download-slot limit")
}

private fun networkOutcomeText(name: String, outcome: SettingEditOutcome<NativeNetwork>): String = when (outcome) {
    is SettingEditOutcome.Verified -> tr("common.changed_the_client_now_reports_the_new_2",
        "Changed: the client now reports the new {name} setting.",
        name)
    is SettingEditOutcome.Unchanged -> tr("common.no_change_sent_the_client_already_reports_2",
        "No change sent: the client already reports that {name} setting.",
        name)
    is SettingEditOutcome.ChangedSinceReview ->
        tr("native_network_settings.no_change_sent_the_clients_network_settings",
            "No change sent: the client's network settings changed since you reviewed them. Check the current values.")
    is SettingEditOutcome.Refused -> tr("common.no_change_sent", "No change sent: {removeSuffix}.", outcome.reason.removeSuffix("."))
    is SettingEditOutcome.Pending ->
        tr("common.the_client_accepted_the_request_but_does_2",
            "The client accepted the request but does not yet report exactly the new {name} setting. Check before trying again.",
            name)
    is SettingEditOutcome.Uncertain ->
        tr("common.not_confirmed_the_client_may_have_changed_2",
            "Not confirmed: the client may have changed the {name} setting. Check the current values before trying again.",
            name)
}
