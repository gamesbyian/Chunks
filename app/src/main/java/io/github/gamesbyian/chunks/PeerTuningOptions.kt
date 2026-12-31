package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPeerTuning
import io.github.gamesbyian.chunks.engine.LocalSeedRotation
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal data class PeerTuningReview(
    val saved: LocalPeerTuning, val engine: LocalTorrentEngine?, val running: LocalPeerTuning?
)

internal data class PeerTuningDraft(
    val attempts: String, val connect: String, val idle: String, val balance: Boolean, val partial: Boolean,
    val rateBased: Boolean, val rotation: LocalSeedRotation,
    val strict: Boolean, val grouped: Boolean, val queue: String, val whole: String,
    val known: String, val paused: String,
    val incomingRequests: String,
    val outgoingRequests: String,
    val pieceSeconds: String,
    val requestSeconds: String,
    val handshakeSeconds: String,
    val inactiveSeconds: String,
    val unchokeSeconds: String,
    val optimisticSeconds: String,
    val minimumKiB: String,
    val maximumKiB: String,
    val bufferFactor: String,
    val reconnectSeconds: String,
    val failureLimit: String,
    val portFirst: String,
    val portLast: String,
    val dscp: String,
    val dhtBytes: String,
    val countOverhead: Boolean,
    val limitLan: Boolean
) {
    constructor(policy: LocalPeerTuning) : this(policy.attempts.toString(), policy.connectSeconds.toString(),
        policy.idleSeconds.toString(), policy.balance, policy.partialFirst, policy.rateBased, policy.rotation,
        policy.strictEndGame, policy.groupPieces, policy.queueSeconds.toString(), policy.wholeSeconds.toString(),
        policy.knownPeers.toString(), policy.pausedPeers.toString(),
        policy.incomingRequests.toString(),
        policy.outgoingRequests.toString(),
        policy.pieceSeconds.toString(),
        policy.requestSeconds.toString(),
        policy.handshakeSeconds.toString(),
        policy.inactiveSeconds.toString(),
        policy.unchokeSeconds.toString(),
        policy.optimisticSeconds.toString(),
        policy.minimumKiB.toString(),
        policy.maximumKiB.toString(),
        policy.bufferFactor.toString(), policy.reconnectSeconds.toString(), policy.failureLimit.toString(),
        policy.portFirst.toString(), policy.portLast.toString(), policy.dscp.toString(), policy.dhtBytes.toString(), policy.countOverhead, policy.limitLan)

    fun target(): LocalPeerTuning? {
        val runningLimit = known.validNativeNumber(LocalPeerTuning.knownRange) ?: return null
        val pausedLimit = paused.validNativeNumber(LocalPeerTuning.pausedRange) ?: return null
        if (pausedLimit > runningLimit) return null
        val low = minimumKiB.validNativeNumber(LocalPeerTuning.minimumKiBRange) ?: return null
        val high = maximumKiB.validNativeNumber(LocalPeerTuning.maximumKiBRange) ?: return null
        if (low > high) return null
        val first = portFirst.validNativeNumber(LocalPeerTuning.portRange) ?: return null
        val last = portLast.validNativeNumber(LocalPeerTuning.portRange) ?: return null
        if (!LocalPeerTuning.validPorts(first, last)) return null
        return LocalPeerTuning(attempts.validNativeNumber(1..100) ?: return null,
            connect.validNativeNumber(5..60) ?: return null, idle.validNativeNumber(60..600) ?: return null,
            balance, partial, rateBased, rotation, strict, grouped,
            queue.validNativeNumber(LocalPeerTuning.queueRange) ?: return null,
            whole.validNativeNumber(LocalPeerTuning.wholeRange) ?: return null, runningLimit, pausedLimit,
            incomingRequests.validNativeNumber(LocalPeerTuning.incomingRequestsRange) ?: return null,
            outgoingRequests.validNativeNumber(LocalPeerTuning.outgoingRequestsRange) ?: return null,
            pieceSeconds.validNativeNumber(LocalPeerTuning.pieceSecondsRange) ?: return null,
            requestSeconds.validNativeNumber(LocalPeerTuning.requestSecondsRange) ?: return null,
            handshakeSeconds.validNativeNumber(LocalPeerTuning.handshakeSecondsRange) ?: return null,
            inactiveSeconds.validNativeNumber(LocalPeerTuning.inactiveSecondsRange) ?: return null,
            unchokeSeconds.validNativeNumber(LocalPeerTuning.unchokeSecondsRange) ?: return null,
            optimisticSeconds.validNativeNumber(LocalPeerTuning.optimisticSecondsRange) ?: return null,
            low, high, bufferFactor.validNativeNumber(LocalPeerTuning.bufferFactorRange) ?: return null,
            reconnectSeconds.validNativeNumber(LocalPeerTuning.reconnectRange) ?: return null,
            failureLimit.validNativeNumber(LocalPeerTuning.failureRange) ?: return null,
            first, last, dscp.validNativeNumber(LocalPeerTuning.dscpRange) ?: return null,
            dhtBytes.validNativeNumber(LocalPeerTuning.dhtRange) ?: return null, countOverhead, limitLan)
    }
}

internal val LocalSeedRotation.label: String get() = when (this) {
    LocalSeedRotation.ROUND_ROBIN -> tr("peer_tuning_options.rotate_peers_in_turn", "Rotate peers in turn")
    LocalSeedRotation.FASTEST_UPLOAD -> tr("peer_tuning_options.prefer_faster_uploads", "Prefer faster uploads")
    LocalSeedRotation.ANTI_LEECH -> tr("peer_tuning_options.prefer_peers_starting_or_finishing", "Prefer peers starting or finishing")
}

private fun LocalPeerTuning.description() =
    tr("peer_tuning_options.attempts_s_connect_timeout_s_idle_timeout",
        "{attempts} attempts/s · connect timeout {connectSeconds} s · idle timeout {idleSeconds} s · {balance, select, yes {Balance " +
        "TCP and uTP} other {Prefer TCP}}{partialFirst, select, yes { · Prefer partial pieces} other { · Standard piece " +
        "selection}}{rateBased, select, yes { · Rate-based upload slots} other { · Fixed upload slots}} · " +
        "{rotationLabel}{strictEndGame, select, yes { · Strict end game} other { · Earlier duplicates}}{groupPieces, select, yes { · " +
        "Group nearby pieces} other { · Standard grouping}} · Request window {queueSeconds} s · Whole pieces {wholeSeconds} s · Known " +
        "peers {knownPeers} running / {pausedPeers} paused · Requests per peer {incomingRequests} upload / {outgoingRequests} " +
        "download · Piece stall {pieceSeconds} s · Block timeout cap {requestSeconds} s · Handshake {handshakeSeconds} s · Mutual " +
        "inactivity {inactiveSeconds} s · Slot review {unchokeSeconds} s · Optimistic rotation {optimisticSeconds} s · Upload buffer " +
        "target {minimumKiB}–{maximumKiB} KiB per peer · {bufferFactor}% of recent upload · Peer reconnect delay {reconnectSeconds} s " +
        "· Failure limit {failureLimit}{detail} · DSCP {dscp} · DHT {dhtBytes} bytes/s{countOverhead, select, yes { · Count TCP/IP " +
        "overhead} other { · Exclude TCP/IP overhead}}{limitLan, select, yes { · Global limits for LAN peers} other { · Default LAN " +
        "exemptions}}",
        attempts, connectSeconds, idleSeconds, balance, partialFirst, rateBased, rotation.label, strictEndGame, groupPieces, queueSeconds, wholeSeconds, knownPeers, pausedPeers, incomingRequests, outgoingRequests, pieceSeconds, requestSeconds, handshakeSeconds, inactiveSeconds, unchokeSeconds, optimisticSeconds, minimumKiB, maximumKiB, bufferFactor, reconnectSeconds, failureLimit, (if (portFirst == 0) tr("peer_tuning_options.automatic_outgoing_ports", " · Automatic outgoing ports") else tr("peer_tuning_options.outgoing_tcp",
            " · Outgoing TCP {portFirst}–{portLast}",
            portFirst, portLast)), dscp, dhtBytes, countOverhead, limitLan)

@Composable
internal fun PeerTuningOptions() {
    val touch = Modifier.heightIn(min = 48.dp)
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = !open }, touch) {
        Text(if (open) tr("peer_tuning_options.close_peer_tuning", "Close peer tuning") else tr("peer_tuning_options.peer_timeouts_bandwidth_upload_slots_and_piece",
            "Peer timeouts, bandwidth, upload slots and piece selection…"))
    }
    if (open) PeerTuningEditor()
}

@Composable
private fun PeerTuningEditor() {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val touch = Modifier.heightIn(min = 48.dp)
    var review by remember { mutableStateOf<PeerTuningReview?>(null) }
    var draft by remember { mutableStateOf(PeerTuningDraft(LocalPeerTuning())) }
    var pending by remember { mutableStateOf<LocalPeerTuning?>(null) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }

    suspend fun refresh(before: PeerTuningReview? = null, target: LocalPeerTuning? = null) {
        var saved = false
        val latest = withContext(Dispatchers.IO) {
            try {
                if (before != null && target != null) saved = LocalEngineHolder.savePeerTuning(app, before, target)
                LocalEngineHolder.peerTuningReview(app)
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { null }
        }
        review = latest
        latest?.let { draft = PeerTuningDraft(it.saved) }
        pending = null
        busy = false
        notice = when {
            target != null && saved && latest?.saved == target -> tr("peer_tuning_options.peer_settings_saved_for_the_next_engine",
                "Peer settings saved for the next engine start.")
            target != null -> tr("common.save_unconfirmed_refresh_and_review_again", "Save unconfirmed. Refresh and review again.")
            latest == null -> tr("peer_tuning_options.peer_settings_unavailable", "Peer settings unavailable.")
            else -> ""
        }
    }
    LaunchedEffect(app) { refresh() }
    Text(tr("peer_tuning_options.peer_tuning", "Peer tuning"), Modifier.semantics { heading() })
    review?.let { before ->
        Text(tr("peer_tuning_options.next_start", "Next start · {savedDescription}", before.saved.description()))
        Text(when {
            before.engine == null -> tr("common.engine_stopped", "Engine stopped.")
            before.running == null -> tr("common.running_settings_unavailable", "Running settings unavailable.")
            else -> tr("peer_tuning_options.running", "Running · {runningDescription}", before.running.description())
        })
        if (pending == null && before.running != null && before.running != before.saved) {
            Text(tr("common.changes_waiting_for_the_next_engine_start", "Changes waiting for the next engine start"), Modifier.semantics { heading() })
            before.running.changesTo(before.saved).forEach { Text(it) }
            OutlinedButton({ pending = before.running }, touch, enabled = !busy) {
                Text(tr("common.review_restoring_running_values", "Review restoring running values"))
            }
        }
        val proposed = pending
        if (proposed != null) {
            Text(tr("common.proposed_changes_to_saved_settings", "Proposed changes to saved settings"), Modifier.semantics { heading() })
            before.saved.changesTo(proposed).forEach { Text(it) }
            Text(tr("peer_tuning_options.applies_to_all_local_transfers_at_the",
                "Applies to all Local transfers at the next engine start. Transport permissions, connection limits and proxy settings " +
                "stay unchanged."))
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton({
                    if (!busy) {
                        busy = true
                        scope.launch { refresh(before, proposed) }
                    }
                }, place, enabled = !busy) { Text(tr("peer_tuning_options.save_peer_settings", "Save peer settings")) }
                OutlinedButton({ pending = null }, place, enabled = !busy) { Text(tr("peer_tuning_options.cancel_peer_settings",
                    "Cancel peer settings")) }
            }
        } else if (before.engine == null || before.running != null) {
            fun edit(next: PeerTuningDraft) { draft = next; notice = "" }
            Text(tr("peer_tuning_options.faster_dialing_can_increase_router_and_battery",
                "Faster dialing can increase router and battery load. Short timeouts can lose slow peers. Long timeouts can keep " +
                "slots busy."))
            NativeSettingNumber(SettingsRegistry.outgoingAttempts.label, draft.attempts, 1..100, !busy) { edit(draft.copy(attempts = it)) }
            NativeSettingNumber(SettingsRegistry.connectTimeout.label, draft.connect, 5..60, !busy) { edit(draft.copy(connect = it)) }
            PeerIntervals(draft, !busy, ::edit)
            PeerTrafficOptions(draft, !busy, ::edit)
            PeerRetryOptions(draft, !busy, ::edit)
            PeerBufferTargets(draft, !busy, ::edit)
            NativeSettingNumber(SettingsRegistry.idleTimeout.label, draft.idle, 60..600, !busy) { edit(draft.copy(idle = it)) }
            Text(tr("peer_tuning_options.with_both_transports_active_balancing_limits_tcp",
                "With both transports active, balancing limits TCP according to the mix of peers. Preferring TCP can slow uTP peers."))
            OutlinedButton({ edit(draft.copy(balance = !draft.balance)) }, touch, enabled = !busy) {
                Text(if (draft.balance) tr("peer_tuning_options.balanced_switch_to_prefer_tcp", "Balanced · Switch to prefer TCP") else tr("peer_tuning_options.prefer_tcp_switch_to_balanced",
                    "Prefer TCP · Switch to balanced"))
            }
            Text(tr("peer_tuning_options.finishing_partial_pieces_sooner_can_delay_rare",
                "Finishing partial pieces sooner can delay rare pieces. Standard selection also considers partial pieces when many " +
                "are open."))
            OutlinedButton({ edit(draft.copy(partial = !draft.partial)) }, touch, enabled = !busy) {
                Text(if (draft.partial) tr("peer_tuning_options.partial_pieces_first_use_standard_selection",
                    "Partial pieces first · Use standard selection") else tr("peer_tuning_options.standard_selection_prefer_partial_pieces",
                    "Standard selection · Prefer partial pieces"))
            }
            Text(tr("peer_tuning_options.known_peers_per_transfer", "Known peers per transfer"), Modifier.semantics { heading() })
            Text(tr("peer_tuning_options.the_list_includes_disconnected_peers_smaller_lists",
                "The list includes disconnected peers. Smaller lists can save memory but leave fewer peers to try. Keep the running " +
                "limit above your connection limit."))
            NativeSettingNumber(SettingsRegistry.runningPeers.label, draft.known, LocalPeerTuning.knownRange, !busy) { edit(draft.copy(known = it)) }
            NativeSettingNumber(SettingsRegistry.pausedPeers.label, draft.paused, LocalPeerTuning.pausedRange, !busy) { edit(draft.copy(paused = it)) }
            if ((draft.paused.toIntOrNull() ?: 0) > (draft.known.toIntOrNull() ?: Int.MAX_VALUE))
                Text(tr("peer_tuning_options.the_paused_list_cannot_exceed_the_running", "The paused list cannot exceed the running list."))
            RequestPreferences(draft, !busy, ::edit)
            Text(tr("peer_tuning_options.fixed_slots_use_the_connection_preset_rate",
                "Fixed slots use the connection preset. Rate-based slots follow achieved upload speeds and can exceed the preset. " +
                "Upload speed limits still apply."))
            OutlinedButton({ edit(draft.copy(rateBased = !draft.rateBased)) }, touch, enabled = !busy) {
                Text(if (draft.rateBased) tr("peer_tuning_options.rate_based_slots_use_fixed_slots", "Rate-based slots · Use fixed slots") else tr("peer_tuning_options.fixed_slots_use_rate_based_slots",
                    "Fixed slots · Use rate-based slots"))
            }
            Text(SettingsRegistry.seedRotation.label, Modifier.semantics { heading() })
            Text(tr("peer_tuning_options.rotation_shares_opportunities_faster_uploads_can_favour",
                "Rotation shares opportunities. Faster uploads can favour fast peers. Favouring new and nearly complete peers " +
                "encourages the others to exchange pieces."))
            for (rotation in LocalSeedRotation.entries) {
                val selected = draft.rotation == rotation
                OutlinedButton({ edit(draft.copy(rotation = rotation)) }, touch, enabled = !busy && !selected) {
                    Text(if (selected) tr("peer_tuning_options.selected", "Selected · {rotationLabel}", rotation.label) else rotation.label)
                }
            }
            OutlinedButton({ edit(PeerTuningDraft(LocalPeerTuning())) }, touch, enabled = !busy) { Text(tr("peer_tuning_options.use_peer_tuning_defaults",
                "Use peer tuning defaults")) }
            val target = draft.target()
            OutlinedButton({ pending = target }, touch, enabled = !busy && target != null && target != before.saved) {
                Text(tr("peer_tuning_options.review_peer_settings", "Review peer settings"))
            }
        }
    }
    if (pending == null) OutlinedButton({
        busy = true
        scope.launch { refresh() }
    }, touch, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("peer_tuning_options.refresh_peer_settings",
        "Refresh peer settings")) }
    if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun RequestPreferences(draft: PeerTuningDraft, enabled: Boolean, edit: (PeerTuningDraft) -> Unit) {
    val touch = Modifier.heightIn(min = 48.dp)
    Text(tr("peer_tuning_options.block_requests", "Block requests"), Modifier.semantics { heading() })
    Text(tr("peer_tuning_options.the_request_window_targets_how_many_seconds",
        "The request window targets how many seconds of data to ask each peer for. A longer window can help on slow connections but " +
        "leave more requests outstanding."))
    NativeSettingNumber(SettingsRegistry.requestWindow.label, draft.queue, LocalPeerTuning.queueRange, enabled) {
        edit(draft.copy(queue = it))
    }
    Text(tr("peer_tuning_options.larger_queues_can_help_fast_peers_on",
        "Larger queues can help fast peers on long links but tie up more memory. The download limit bounds the initial request " +
        "window. A peer advertising its own queue size can replace this limit."))
    NativeSettingNumber(SettingsRegistry.incomingRequests.label, draft.incomingRequests, LocalPeerTuning.incomingRequestsRange, enabled) {
        edit(draft.copy(incomingRequests = it))
    }
    NativeSettingNumber(SettingsRegistry.outgoingRequests.label, draft.outgoingRequests, LocalPeerTuning.outgoingRequestsRange, enabled) {
        edit(draft.copy(outgoingRequests = it))
    }
    Text(tr("peer_tuning_options.the_stall_timeout_checks_for_a_lack",
        "The stall timeout checks for a lack of piece data. Individual block timeouts adapt to response times up to the cap. Short " +
        "waits can cause duplicate downloads."))
    NativeSettingNumber(SettingsRegistry.pieceSeconds.label, draft.pieceSeconds, LocalPeerTuning.pieceSecondsRange, enabled) {
        edit(draft.copy(pieceSeconds = it))
    }
    NativeSettingNumber(SettingsRegistry.requestSeconds.label, draft.requestSeconds, LocalPeerTuning.requestSecondsRange, enabled) {
        edit(draft.copy(requestSeconds = it))
    }
    Text(tr("peer_tuning_options.prefer_whole_pieces_when_a_peer_can",
        "Prefer whole pieces when a peer can deliver them within this time. Zero disables this preference. Urgent preview requests " +
        "can override it."))
    NativeSettingNumber(SettingsRegistry.wholePiece.label, draft.whole, LocalPeerTuning.wholeRange, enabled) {
        edit(draft.copy(whole = it))
    }
    Text(tr("peer_tuning_options.grouping_nearby_pieces_in_4_mib_regions",
        "Grouping nearby pieces in 4 MiB regions can reduce scattered disk access. Rare pieces may wait longer."))
    OutlinedButton({ edit(draft.copy(grouped = !draft.grouped)) }, touch, enabled = enabled) {
        Text(if (draft.grouped) tr("peer_tuning_options.grouped_use_standard_grouping", "Grouped · Use standard grouping") else tr("peer_tuning_options.standard_group_nearby_pieces",
            "Standard · Group nearby pieces"))
    }
    Text(tr("peer_tuning_options.strict_end_game_delays_duplicate_block_requests",
        "Strict end game delays duplicate block requests until all remaining pieces have requests. Earlier duplicates can keep idle " +
        "peers busy but use extra data."))
    OutlinedButton({ edit(draft.copy(strict = !draft.strict)) }, touch, enabled = enabled) {
        Text(if (draft.strict) tr("peer_tuning_options.strict_end_game_allow_earlier_duplicates",
            "Strict end game · Allow earlier duplicates") else tr("peer_tuning_options.earlier_duplicates_use_strict_end_game",
            "Earlier duplicates · Use strict end game"))
    }
}


@Composable
private fun PeerIntervals(draft: PeerTuningDraft, enabled: Boolean, edit: (PeerTuningDraft) -> Unit) {
    Text(tr("peer_tuning_options.the_handshake_timeout_limits_the_wait_for",
        "The handshake timeout limits the wait for a peer to respond after connecting. Near connection limits, the engine can drop " +
        "peers when neither side wants data."))
    NativeSettingNumber(SettingsRegistry.handshakeSeconds.label, draft.handshakeSeconds, LocalPeerTuning.handshakeSecondsRange, enabled) {
        edit(draft.copy(handshakeSeconds = it))
    }
    NativeSettingNumber(SettingsRegistry.inactiveSeconds.label, draft.inactiveSeconds, LocalPeerTuning.inactiveSecondsRange, enabled) {
        edit(draft.copy(inactiveSeconds = it))
    }
    Text(tr("peer_tuning_options.slot_reviews_decide_who_can_download_from",
        "Slot reviews decide who can download from you. Optimistic unchokes give other peers a turn. Short intervals can interrupt " +
        "peers before they reach full speed."))
    NativeSettingNumber(SettingsRegistry.unchokeSeconds.label, draft.unchokeSeconds, LocalPeerTuning.unchokeSecondsRange, enabled) {
        edit(draft.copy(unchokeSeconds = it))
    }
    NativeSettingNumber(SettingsRegistry.optimisticSeconds.label, draft.optimisticSeconds, LocalPeerTuning.optimisticSecondsRange, enabled) {
        edit(draft.copy(optimisticSeconds = it))
    }
}


@Composable
private fun PeerTrafficOptions(draft: PeerTuningDraft, enabled: Boolean, edit: (PeerTuningDraft) -> Unit) {
    Text(tr("peer_tuning_options.outgoing_tcp_source_ports_leave_both_at",
        "Outgoing TCP source ports · Leave both at 0 for automatic selection. For router rules, choose at least 16 ports from 1024 to " +
        "65535. A narrow range can prevent reconnection. Proxies can use different ports."))
    NativeSettingNumber(SettingsRegistry.portFirst.label, draft.portFirst, LocalPeerTuning.portRange, enabled) {
        edit(draft.copy(portFirst = it))
    }
    NativeSettingNumber(SettingsRegistry.portLast.label, draft.portLast, LocalPeerTuning.portRange, enabled) {
        edit(draft.copy(portLast = it))
    }
    val first = draft.portFirst.toIntOrNull()
    val last = draft.portLast.toIntOrNull()
    if (first != null && last != null && !LocalPeerTuning.validPorts(first, last))
        Text(tr("peer_tuning_options.use_two_zeros_or_a_range_of", "Use two zeros or a range of at least 16 unprivileged ports."))
    Text(tr("peer_tuning_options.peer_traffic_marking_includes_web_seeds_0",
        "Peer traffic marking includes web seeds. 0 clears the marking and 1 requests Lower Effort. Networks can ignore or rewrite " +
        "it."))
    NativeSettingNumber(SettingsRegistry.dscp.label, draft.dscp, LocalPeerTuning.dscpRange, enabled) {
        edit(draft.copy(dscp = it))
    }
    Text(tr("peer_tuning_options.the_dht_limit_controls_average_outgoing_discovery",
        "The DHT limit controls average outgoing discovery traffic. Excess requests can be dropped. Changing this leaves discovery " +
        "permissions unchanged."))
    NativeSettingNumber(SettingsRegistry.dhtBytes.label, draft.dhtBytes, LocalPeerTuning.dhtRange, enabled) {
        edit(draft.copy(dhtBytes = it))
    }
    Text(tr("peer_tuning_options.by_default_private_network_and_loopback_peers",
        "By default, private network and loopback peers can bypass speed and upload slot limits. Applying global limits also removes " +
        "their extra connection allowance. This leaves peer discovery and blocked addresses unchanged."))
    OutlinedButton({ edit(draft.copy(limitLan = !draft.limitLan)) }, Modifier.heightIn(min = 48.dp), enabled = enabled) {
        Text(SettingsRegistry.limitLan.label + if (draft.limitLan) tr("peer_tuning_options.on", " · On") else tr("peer_tuning_options.off", " · Off"))
    }
    Text(tr("peer_tuning_options.counting_estimated_tcp_ip_overhead_leaves_less",
        "Counting estimated TCP/IP overhead leaves less room for payload under a speed limit."))
    OutlinedButton({ edit(draft.copy(countOverhead = !draft.countOverhead)) }, Modifier.heightIn(min = 48.dp), enabled = enabled) {
        Text(SettingsRegistry.countOverhead.label + if (draft.countOverhead) tr("peer_tuning_options.on", " · On") else tr("peer_tuning_options.off", " · Off"))
    }
}

@Composable
private fun PeerRetryOptions(draft: PeerTuningDraft, enabled: Boolean, edit: (PeerTuningDraft) -> Unit) {
    Text(tr("peer_tuning_options.the_wait_before_reconnecting_grows_by_one",
        "The wait before reconnecting grows by one delay for each failure. At the limit, Chunks stops trying that peer until its " +
        "failure count falls. Rediscovering the peer can lower the count."))
    NativeSettingNumber(SettingsRegistry.reconnectSeconds.label, draft.reconnectSeconds, LocalPeerTuning.reconnectRange, enabled) {
        edit(draft.copy(reconnectSeconds = it))
    }
    NativeSettingNumber(SettingsRegistry.failureLimit.label, draft.failureLimit, LocalPeerTuning.failureRange, enabled) {
        edit(draft.copy(failureLimit = it))
    }
}

@Composable
private fun PeerBufferTargets(draft: PeerTuningDraft, enabled: Boolean, edit: (PeerTuningDraft) -> Unit) {
    Text(tr("peer_tuning_options.for_each_peer_the_engine_reads_ahead",
        "For each peer, the engine reads ahead a percentage of the bytes uploaded in the last second, within these targets. Larger " +
        "targets can keep fast uploads busy and use more memory. A block can exceed the target."))
    NativeSettingNumber(SettingsRegistry.minimumKiB.label, draft.minimumKiB, LocalPeerTuning.minimumKiBRange, enabled) {
        edit(draft.copy(minimumKiB = it))
    }
    NativeSettingNumber(SettingsRegistry.maximumKiB.label, draft.maximumKiB, LocalPeerTuning.maximumKiBRange, enabled) {
        edit(draft.copy(maximumKiB = it))
    }
    NativeSettingNumber(SettingsRegistry.bufferFactor.label, draft.bufferFactor, LocalPeerTuning.bufferFactorRange, enabled) {
        edit(draft.copy(bufferFactor = it))
    }
    val low = draft.minimumKiB.toIntOrNull()
    val high = draft.maximumKiB.toIntOrNull()
    if (low != null && high != null && low > high) Text(tr("peer_tuning_options.the_minimum_upload_target_must_not_exceed",
        "The minimum upload target must not exceed the maximum."))
}
