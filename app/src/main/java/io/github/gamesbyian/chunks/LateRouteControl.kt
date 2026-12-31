package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.discovery.SwitchRow
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.SmartRoutingConditionInput
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LateRouteControl(hash: String, target: ProtocolMoveTarget, reviewed: LocalJobRegistration, pending: Boolean?, enabled: Boolean,
                              owner: () -> Boolean, send: ((LateRoute) -> Unit)?,
                              savedClient: (Context, String) -> TimedSwitchTarget? = ::savedGrantClient) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val store = remember { SmartRoutingPolicyStore(app) }
    var policy by remember { mutableStateOf<SmartRoutingPolicyStore.Read.Ready?>(null) }
    var draft by remember { mutableStateOf<LateRoute?>(null) }
    var loading by remember { mutableStateOf(false) }
    var armed by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    val dispatch by rememberUpdatedState(send)
    LaunchedEffect(store) {
        policy = withContext(Dispatchers.IO) { store.read() as? SmartRoutingPolicyStore.Read.Ready }
    }
    LateRouteGrantStatus(hash, target)
    if (standingMagnetStatus(hash, target)) return
    val snapshot = policy ?: return
    val choices = remember(snapshot, target.id) { LateRoute.eligible(snapshot, target.id) }
    if (choices.isEmpty()) return
    var selected by remember(choices) { mutableIntStateOf(0) }
    val rule = choices[selected]
    val proposed = draft
    if (problem) Text(tr("late_route_control.automatic_copy_stopped_check_the_rule_local",
        "Automatic copy stopped. Check the rule, Local job and destination again."))
    if (proposed == null) {
        if (pending == true && choices.size > 1) {
            Text(tr("late_route_control.choose_one_rule_to_review_earlier_matching",
                "Choose one rule to review. Earlier matching rules still take priority."))
            var open by remember { mutableStateOf(false) }
            androidx.compose.foundation.layout.Box {
                OutlinedButton({ open = true }, enabled = enabled && !loading) {
                    Text(tr("late_route_control.rule",
                        "Rule {indexOf} · {requireNotNull}",
                        snapshot.policy.rules.indexOf(rule) + 1, SmartRoutingAddSuggestion.kindLabel(requireNotNull(rule.kind))))
                }
                androidx.compose.material3.DropdownMenu(open, { open = false }) {
                    choices.forEachIndexed { index, choice ->
                        androidx.compose.material3.DropdownMenuItem(text = {
                            Text(tr("late_route_control.rule",
                                "Rule {indexOf} · {requireNotNull}",
                                snapshot.policy.rules.indexOf(choice) + 1, SmartRoutingAddSuggestion.kindLabel(requireNotNull(choice.kind))))
                        }, onClick = { if (!loading && draft == null) selected = index; open = false })
                    }
                }
            }
        }
        if (pending == true) OutlinedButton(onClick = {
            if (loading || !enabled || !owner() || draft != null || choices[selected] != rule) return@OutlinedButton
            loading = true
            problem = false
            scope.launch {
                try {
                    val engine = LocalEngineHolder.current() ?: return@launch
                    val visibility = TransferPrivacyRuntime.visibilityRevision
                    val status = withContext(Dispatchers.IO) { engine.status(hash, readAvailability = false, readTrackers = false) } ?: return@launch
                    if (reviewed.token != status.nativeReviewToken || reviewed.place != status.savePath ||
                        status.metadataKnown || status.nativeReviewToken.isBlank() || status.savePath.isBlank() ||
                        status.infoHash != hash || !owner()) return@launch
                    val session = readRoutingTarget { target.createOperations().session(refresh = true) }
                        ?: return@launch
                    val directory = session.defaultDownloadDirectory ?: return@launch
                    val candidate = SmartRoutingAddSuggestion.candidateFor(target.id, target.label, session, false, false)
                    if (!candidate.placeKnown || !candidate.acceptsAdd || ClientCapability.ADD_TO_DIRECTORY !in session.capabilities ||
                        !owner() || visibility != TransferPrivacyRuntime.visibilityRevision) return@launch
                    val expires = SystemClock.elapsedRealtime() + LateRoute.GRANT_MILLIS
                    val registration = LocalJobRegistration(status.nativeReviewToken, status.savePath)
                    if (choices[selected] != rule) return@launch
                    draft = LateRoute(hash, registration, target.id, directory, snapshot, rule.id, prepareLookup = {
                        withContext(Dispatchers.IO) {
                            owner() && visibility == TransferPrivacyRuntime.visibilityRevision &&
                                io.github.gamesbyian.chunks.media.ChunksMedia.get(app).controller.prepareLateCopy(hash, target.id)
                        }
                    }) {
                        owner() && visibility == TransferPrivacyRuntime.visibilityRevision &&
                            SystemClock.elapsedRealtime() < expires && LocalEngineHolder.current() === engine &&
                            store.read() == snapshot
                    }
                } finally {
                    loading = false
                    problem = draft == null
                }
            }
        }, enabled = enabled && !loading, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (send == null) tr("late_route_control.copy_this_job_to_when_its_details",
                "Copy this job to {targetLabel} when its details arrive…",
                target.label) else tr("late_route_control.review_automatic_job_copy_after_metadata",
                "Review automatic job copy after metadata…"))
        }
        return
    }
    LaunchedEffect(proposed, armed, pending, enabled) {
        while (proposed.current() && enabled && pending != null) {
            if (pending == false) {
                if (armed && draft === proposed) {
                    draft = null
                    armed = false
                    dispatch?.invoke(proposed)
                    return@LaunchedEffect
                }
                break
            }
            delay(1000)
        }
        problem = true
        draft = null
        armed = false
    }
    Text(tr("late_route_control.rule_must_match_first_no_fallback_will",
        "Rule {indexOf} must match first. No fallback will run.",
        snapshot.policy.rules.indexOf(rule) + 1))
    for (condition in rule.conditions) {
        SmartRoutingConditionInput.from(condition)?.let { (type, value) -> Text("${type.label} · $value") }
    }
    Text(tr("late_route_control.when_metadata_arrives_copy_this_job_once",
        "When metadata arrives, copy this job once to {targetLabel} in {directory} if the saved {requireNotNull} rule matches at " +
        "{maxOf}% classification confidence or higher. Every file must be wanted and match that category; subtitles and release notes " +
        "may come with them. The client receives the names, folders and sizes of its files and its piece hashes. Priorities are not " +
        "copied. {send, select, yes {Only a stopped public job qualifies. If it turns out to be a hybrid (v1 and v2) torrent, the " +
        "client must be able to take it by its full identity, and a link with only a v1 infohash may never prove that identity: " +
        "nothing is then sent. } other {Only a stopped public v1 job qualifies. }}Trackers are omitted. The client may check existing " +
        "files. No Start or payload copy. A Local automatic artwork and metadata opt-out will also apply at the destination, even if " +
        "Add is unconfirmed. The Local job stays unless you separately allow or confirm its removal.{detail}",
        target.label, proposed.directory, SmartRoutingAddSuggestion.kindLabel(requireNotNull(rule.kind)), maxOf(90, rule.minimumConfidence), send == null, (if (send == null) "" else
            tr("late_route_control.if_you_allow_it_here_only_keep",
                " If you allow it here only, keep this view open; that permission ends after {grantMILLIS} minutes.",
                LateRoute.GRANT_MILLIS / 60_000))))
    if (!armed && send != null) OutlinedButton(onClick = {
        if (loading || !enabled || draft !== proposed || !proposed.current() || pending != true)
            return@OutlinedButton
        loading = true
        scope.launch {
            try {
                val row = withContext(Dispatchers.IO) { LocalEngineHolder.current()?.status(hash, readAvailability = false, readTrackers = false) }
                if (draft === proposed && proposed.current() && row != null && row.infoHash == hash &&
                    !row.metadataKnown && row.nativeReviewToken == reviewed.token && row.savePath == reviewed.place) {
                    armed = true
                } else { draft = null; problem = true }
            } finally { loading = false }
        }
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("late_route_control.allow_one_stopped_copy_to",
        "Allow one stopped copy to {targetLabel}",
        target.label)) }
    if (!armed) LateRouteGrantOffer(proposed, target, enabled && !loading, pending, savedClient) { saved ->
        draft = null
        problem = !saved
    }
    if (armed) Text(tr("late_route_control.waiting_for_metadata_on_this_device", "Waiting for metadata on this device…"))
    OutlinedButton(onClick = { draft = null; armed = false }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("late_route_control.cancel_automatic_copy", "Cancel automatic copy"))
    }
}

/**
 * O153 right after Add: the same review for each saved client a rule names. Only the saved permission is offered here,
 * because leaving Add would end one that needs the view open. [row] is the job this Add registered, as observed now.
 */
@Composable
internal fun LateRouteAfterAdd(row: LocalTransferStatus, targets: List<ProtocolMoveTarget>, enabled: Boolean,
                               savedClient: (Context, String) -> TimedSwitchTarget? = ::savedGrantClient) {
    val app = LocalContext.current.applicationContext
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val scope = rememberCoroutineScope()
    val credentials = remember { RemoteCredentialLock.capture() }
    val registration = remember(row.nativeReviewToken, row.savePath) { LocalJobRegistration(row.nativeReviewToken, row.savePath) }
    targets.forEach { target ->
        key(target.id, target.connectionWitness, registration) {
            val saved by produceState(false, target.id) {
                value = withContext(Dispatchers.IO) { savedClient(app, target.id) != null }
            }
            if (saved) LateRouteControl(row.infoHash, target, registration, !row.metadataKnown, enabled, owner = {
                scope.isActive && target.ownerCurrent() && RemoteCredentialLock.current(credentials) &&
                    visibility == TransferPrivacyRuntime.visibilityRevision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
            }, send = null, savedClient = savedClient)
        }
    }
}

/** The saved client a permission can find again later. */
internal fun savedGrantClient(app: Context, id: String): TimedSwitchTarget? = runCatching {
    // rTorrent copies need its live connection.
    TimedSwitchTarget.saved(app, id) ?: RTorrentStallClient.saved(app, id) ?: AriaStallClient.saved(app, id)
}.getOrNull()

/** The saved permission for this magnet and client, with its state, Cancel and Clear. */
@Composable
private fun LateRouteGrantStatus(hash: String, target: ProtocolMoveTarget) {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { LateRouteGrantStore(app) }
    val revision by LateRouteGrantStore.revision.collectAsState()
    var grant by remember(hash, target.id) { mutableStateOf<LateRouteGrant?>(null) }
    LaunchedEffect(hash, target.id, revision) {
        grant = withContext(Dispatchers.IO) { store.read() }?.lastOrNull { it.hash == hash && it.targetId == target.id }
    }
    grant?.let { LateRouteGrantRow(it, target.label, store) }
}

@Composable
internal fun LateRouteGrantRow(grant: LateRouteGrant, clientLabel: String, store: LateRouteGrantStore) {
    val scope = rememberCoroutineScope()
    var busy by remember(grant) { mutableStateOf(false) }
    var failed by remember(grant) { mutableStateOf(false) }
    val waiting = grant.state == LateRouteGrant.State.WAITING
    Text(tr("late_route_control.automatic_job_copy_to_its_speed_and",
        "Automatic job copy to {clientLabel}: {stateText}.{waiting, select, yes { Its speed and seeding rules go with it.} other " +
        "{}}{waiting2, select, yes { The job here is then removed; files stay.} other {}}{detail}",
        clientLabel, grant.state.text, waiting && grant.carryRules, waiting && grant.removeHere, if (waiting) tr("late_route_control.allowed_until_works_while_chunks_is_open",
            " Allowed until {outcomeTime}. Works while Chunks is open and connected to that client.",
            outcomeTime(grant.expiresAt)) else ""))
    if (failed) Text(tr("common.the_change_could_not_be_saved", "The change could not be saved."))
    OutlinedButton(onClick = {
        if (!busy) {
            busy = true
            scope.launch {
                failed = !withContext(Dispatchers.IO) { store.remove(grant.id) }
                busy = false
            }
        }
    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (waiting) tr("late_route_control.cancel_automatic_copy_to", "Cancel automatic copy to {clientLabel}", clientLabel) else tr("common.clear_this_result", "Clear this result"))
    }
}

/** Offered only for a saved client: the permission has to find the same server and account later. */
@Composable
private fun LateRouteGrantOffer(proposed: LateRoute, target: ProtocolMoveTarget, enabled: Boolean, pending: Boolean?,
                                savedClient: (Context, String) -> TimedSwitchTarget?, onResult: (saved: Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var binding by remember(target.id) { mutableStateOf<String?>(null) }
    var saving by remember(proposed) { mutableStateOf(false) }
    var removeHere by remember(proposed) { mutableStateOf(false) }
    var always by remember(proposed) { mutableStateOf(false) }
    var carryRules by remember(proposed) { mutableStateOf(CarryJobRules.chosen(app)) }
    LaunchedEffect(target.id) {
        binding = withContext(Dispatchers.IO) { savedClient(app, target.id) }?.binding
    }
    val saved = binding ?: return
    Text(tr("late_route_control.you_can_also_leave_this_view_chunks",
        "You can also leave this view. Chunks then copies the job once when metadata arrives in the next 7 days, from any screen " +
        "while it is open and connected to {targetLabel}, or in a background check if you allowed automation there. Changing Smart " +
        "Routing rules ends it.",
        target.label))
    SwitchRow(tr("late_route_control.then_also_remove_the_job_here", "Then also remove the job here"), removeHere) { if (!saving) removeHere = it }
    if (removeHere) Text(tr("late_route_control.once_shows_the_stopped_copy_chunks_removes",
        "Once {targetLabel} shows the stopped copy, Chunks removes the job from this device, one time. Files are never deleted. If " +
        "the removal cannot be confirmed, both jobs stay and Chunks says so.",
        target.label))
    SwitchRow(tr("common.carry_speed_and_seeding_rules", "Carry speed and seeding rules"), carryRules) { if (!saving) carryRules = it }
    if (carryRules) Text(tr("late_route_control.the_copy_gets_this_jobs_own_speed",
        "The copy gets this job's own speed limits and seeding rule as they are then. If {targetLabel} cannot hold one exactly, it is " +
        "left out, Chunks says so and the job here is kept.",
        target.label))
    SwitchRow(tr("late_route_control.also_do_this_for_later_magnets", "Also do this for later magnets"), always) { if (!saving) always = it }
    if (always) Text(tr("late_route_control.each_magnet_you_later_add_stopped_on",
        "Each magnet you later add stopped on this device is copied once to {targetLabel} in {directory} without asking again, if a " +
        "rule for that client is the first to match its details within 7 days. The same limits apply. You can keep a single job here, " +
        "or end this in Options, Smart Routing. A change to the rules pauses it.",
        target.label, proposed.directory))
    OutlinedButton(onClick = {
        if (saving || !enabled || pending != true || !proposed.current()) return@OutlinedButton
        saving = true
        scope.launch {
            var ok = false
            try {
                ok = withContext(Dispatchers.IO) {
                    val row = LocalEngineHolder.current()?.status(proposed.hash, readAvailability = false, readTrackers = false)
                    val added = row?.addedAtEpochMillis
                    row != null && added != null && added > 0 && proposed.current() && row.infoHash == proposed.hash &&
                        !row.metadataKnown && row.nativeReviewToken == proposed.registration.token &&
                        row.savePath == proposed.registration.place && LateRouteGrantStore(app).add(LateRouteGrants.grant(
                            proposed.hash, row.savePath, added, target.id, saved, proposed.directory,
                            proposed.policy.revision, proposed.rule.id, removeHere = removeHere, carryRules = carryRules)) &&
                        // This magnet now has its own permission; no other one may judge it later.
                        StandingRouteStore(app).drop(proposed.hash) &&
                        (!always || StandingRouteStore(app).allow(StandingRoute(target.id, saved, proposed.directory,
                            proposed.policy.revision, removeHere, carryRules = carryRules)))
                }
            } finally {
                saving = false
                onResult(ok)
            }
        }
    }, enabled = enabled && !saving, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("late_route_control.allow_for_7_days_and_leave_this", "Allow for 7 days and leave this view"))
    }
}

/** Every saved automatic job copy, waiting or finished, by magnet identifier only. */
@Composable
internal fun LateRouteGrantList(labels: Map<String, String>) {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { LateRouteGrantStore(app) }
    val revision by LateRouteGrantStore.revision.collectAsState()
    var grants by remember { mutableStateOf<List<LateRouteGrant>>(emptyList()) }
    LaunchedEffect(revision) { grants = withContext(Dispatchers.IO) { store.read() }.orEmpty() }
    if (grants.isEmpty()) return
    Text(tr("late_route_control.automatic_job_copies_after_metadata", "Automatic job copies after metadata"), style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
    grants.asReversed().forEach { grant ->
        key(grant.id) {
            Text(tr("late_route_control.magnet", "Magnet {hash}…", grant.hash.take(8)), style = androidx.compose.material3.MaterialTheme.typography.titleSmall)
            LateRouteGrantRow(grant, labels[grant.targetId] ?: tr("common.a_removed_client", "a removed client"), store)
        }
    }
}
