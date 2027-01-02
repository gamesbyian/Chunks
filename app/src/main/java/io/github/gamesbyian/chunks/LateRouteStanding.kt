package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.ConfirmedPreferenceEdits
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.LateRoute
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O153, "Automatically move job": the person's standing permission to give each later magnet they add stopped on this device
 * one [LateRouteGrant] for ONE exact saved client, when a rule for that client is the first to match its details. It names the
 * rule set's revision, so it rests after any rule edit until allowed again. It sends nothing itself: every copy still goes
 * through its own grant, which is claimed once and checked again in full.
 */
internal data class StandingRoute(val targetId: String, val targetBinding: String, val directory: String,
                                  val policyRevision: Long, val removeHere: Boolean,
                                  /** Covers only magnets added from here on. */
                                  val allowedAt: Long = System.currentTimeMillis(), val carryRules: Boolean = false) {
    init { require(targetId.isNotBlank() && targetBinding.isNotBlank() && directory.isNotBlank() && policyRevision >= 0 && allowedAt > 0) }
    fun covers(magnet: StandingMagnet) = magnet.at >= allowedAt

    fun authorizes(grant: LateRouteGrant): Boolean = grant.standing && grant.targetId == targetId &&
        grant.targetBinding == targetBinding && grant.directory == directory && grant.policyRevision == policyRevision &&
        grant.removeHere == removeHere && grant.carryRules == carryRules && grant.grantedAt >= allowedAt
}

/** One magnet that Add registered on this device while a standing permission applied. */
internal data class StandingMagnet(val hash: String, val place: String, val addedAt: Long, val at: Long) {
    init { require(hash.isNotBlank() && place.isNotBlank() && addedAt > 0 && at > 0) }
    fun live(now: Long) = now >= at - 60 * 60_000L && now < at + LateRouteGrant.LIFETIME_MS
}

internal class StandingRouteStore(context: Context) {
    private val grants = LateRouteGrantStore(context)
    data class State(val routes: List<StandingRoute>, val magnets: List<StandingMagnet>)

    private val prefs = context.applicationContext.getSharedPreferences("chunks_standing_routes_v1", Context.MODE_PRIVATE)

    /** Null when it cannot be read: then nothing is allowed. */
    fun read(): State? = persistence.read(prefs, ::decode)

    private fun decode(prefs: SharedPreferences): State? {
        return try {
            val saved = JSONObject(prefs.getString(K_STATE, null) ?: return State(emptyList(), emptyList()))
            State(saved.getJSONArray("routes").let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
                StandingRoute(o.getString("target"), o.getString("binding"), o.getString("directory"), o.getLong("policy"), o.getBoolean("removeHere"),
                    o.getLong("allowed"), o.optBoolean("rules"))
            } } }, saved.getJSONArray("magnets").let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
                StandingMagnet(o.getString("hash"), o.getString("place"), o.getLong("added"), o.getLong("at"))
            } } })
        } catch (_: Exception) { null }
    }

    fun allow(route: StandingRoute) = change { it.copy(routes = it.routes.filterNot { r -> r.targetId == route.targetId } + route) }

    /** Also withdraws every unused grant this permission gave. A copy that was already sent is not undone. */
    fun forbid(targetId: String): Boolean = synchronized(persistence) {
        change {
            val routes = it.routes.filterNot { r -> r.targetId == targetId }
            State(routes, it.magnets.filter { m -> routes.any { r -> r.covers(m) } })
        } && grants.withdrawStanding { it.targetId == targetId }
    }

    /** The person keeps this job only here, whether or not it already has its grant. */
    fun keep(hash: String): Boolean = synchronized(persistence) { drop(hash) && grants.withdrawStanding { it.hash == hash } }

    /** Gives [magnet] its grant only while both it and [route] are still saved, so it cannot cross [keep] or [forbid]. */
    fun give(magnet: StandingMagnet, route: StandingRoute, grant: LateRouteGrant): Boolean = synchronized(persistence) {
        val state = read() ?: return@synchronized false
        magnet in state.magnets && route in state.routes && route.covers(magnet) && route.authorizes(grant) &&
            grant.hash == magnet.hash && grant.place == magnet.place && grant.addedAt == magnet.addedAt && grants.add(grant)
    }

    /** Hold the same permission owner used by forbid while claiming the exact waiting grant. */
    fun claim(grant: LateRouteGrant, store: LateRouteGrantStore, now: Long): Boolean = synchronized(persistence) {
        val state = read() ?: return false
        if (state.routes.none { it.authorizes(grant) }) {
            store.settle(grant, LateRouteGrant.State.ENDED, now)
            return false
        }
        store.claim(grant)
    }

    fun wait(magnet: StandingMagnet) = change {
        val rest = it.magnets.filter { m -> m.hash != magnet.hash && m.live(magnet.at) }
        if (rest.size >= MAX) null else it.copy(magnets = rest + magnet)
    }

    fun drop(hash: String) = change { it.copy(magnets = it.magnets.filterNot { m -> m.hash == hash }) }

    /** A permission that cannot be read is cleared only when the person asks. */
    fun reset(): Boolean = synchronized(persistence) {
        persistence.reset(prefs, ::decode).also { if (it) revision.value++ }
    }

    private fun change(edit: (State) -> State?): Boolean = synchronized(persistence) {
        val before = read() ?: return false
        val result = persistence.edit(prefs, { before }, edit) { _, next ->
            putString(K_STATE, JSONObject()
                .put("routes", JSONArray().apply { next.routes.forEach { put(JSONObject().put("target", it.targetId)
                    .put("binding", it.targetBinding).put("directory", it.directory).put("policy", it.policyRevision)
                    .put("removeHere", it.removeHere).put("allowed", it.allowedAt).put("rules", it.carryRules)) } })
                .put("magnets", JSONArray().apply { next.magnets.forEach { put(JSONObject().put("hash", it.hash)
                    .put("place", it.place).put("added", it.addedAt).put("at", it.at)) } }).toString())
        }
        if (result.saved && before != result.snapshot) revision.value++
        result.saved
    }

    companion object {
        private val persistence = ConfirmedPreferenceEdits<State>()
        private const val K_STATE = "state"
        const val MAX = 64
        val revision = MutableStateFlow(0L)
    }
}

internal object StandingRoutes {
    /** Whether [route] may act under these exact rules. */
    fun applies(route: StandingRoute, policy: SmartRoutingPolicyStore.Read?) = policy is SmartRoutingPolicyStore.Read.Ready &&
        route.policyRevision == policy.revision && LateRoute.eligible(policy, route.targetId).isNotEmpty()

    /** Called once by Add for a magnet it registered to stay stopped here. Other ways to add a job are never enrolled. */
    fun enroll(context: Context, row: LocalTransferStatus, now: Long = System.currentTimeMillis()) {
        val store = StandingRouteStore(context)
        val routes = store.read()?.routes.orEmpty()
        val added = row.addedAtEpochMillis ?: return
        if (routes.isEmpty() || added <= 0 || row.savePath.isBlank()) return
        val policy = SmartRoutingPolicyStore(context).read()
        if (routes.any { applies(it, policy) }) store.wait(StandingMagnet(row.infoHash, row.savePath, added, now))
    }

    /** True when [targetId] has something to do: a waiting permission, or a waiting magnet it may cover. */
    fun pending(context: Context, targetId: String): Boolean =
        LateRouteGrantStore(context).read().orEmpty().any { it.targetId == targetId && it.state == LateRouteGrant.State.WAITING } ||
            StandingRouteStore(context).read()?.let { s -> s.routes.any { r -> r.targetId == targetId && s.magnets.any(r::covers) } } == true

    /**
     * Gives each waiting magnet whose details are here its one grant, if the first matching rule names [targetId]. A magnet no
     * permission covers any more is forgotten, so nothing is judged twice. Reads only this device.
     */
    fun arrivals(context: Context, targetId: String, binding: String, engine: LocalTorrentEngine, policies: SmartRoutingPolicyStore,
                 grants: LateRouteGrantStore, now: Long) {
        val store = StandingRouteStore(context)
        val state = store.read() ?: return
        val route = state.routes.singleOrNull { it.targetId == targetId && it.targetBinding == binding } ?: return
        val policy = policies.read() as? SmartRoutingPolicyStore.Read.Ready ?: return
        if (!applies(route, policy)) return
        // An earlier rule for a different client must still take precedence in this preflight.
        val configuredTargets = policy.policy.rules.map { it.targetEnvironmentId }.distinct().map {
            SmartRoutingPreview.Destination(it, live = true, acceptsAdd = true, placeKnown = true)
        }
        for (magnet in state.magnets) {
            // An unreadable list could hide a copy that was already sent.
            val earlier = grants.read() ?: return
            if (!magnet.live(now) || earlier.any { it.hash == magnet.hash && it.grantedAt >= magnet.at }) { store.drop(magnet.hash); continue }
            // Still loading after a restart, or removed: a removed one simply runs out.
            val row = engine.status(magnet.hash, readAvailability = false, readTrackers = false) ?: continue
            if (row.savePath != magnet.place || row.addedAtEpochMillis != magnet.addedAt || row.payloadDownloadedBytes > 0) {
                store.drop(magnet.hash)
                continue
            }
            if (!row.metadataKnown || row.identityUnresolved || !row.stopped || row.stopsAfterCheck) continue
            val identity = row.verifiedV2Identity ?: TorrentIdentity(row.infoHash, null)
            val owner = LocalFolderOwner(identity, row.nativeReviewToken, row.savePath)
            val files = engine.readFileGeometry(identity, TorrentMetainfoReader.MAX_FILES, owner)
                ?.takeIf { it.isNotEmpty() } ?: continue
            val first = SmartRoutingAddSuggestion.moveSuggestion(policy.policy, row.name, false, "local", configuredTargets,
                files.map { it.path }, files.sumOf { it.sizeBytes },
                // Preparing the copy refuses a private one, whichever rule was chosen here.
                privateTorrent = false)
            if (first == null || state.routes.none { it.targetId == first.environmentId && applies(it, policy) && it.covers(magnet) }) {
                store.drop(magnet.hash)
                continue
            }
            if (first.environmentId != targetId) continue
            val rule = LateRoute.eligible(policy, targetId).firstOrNull { it.id == first.ruleId }
            if (rule != null && first.confidence >= 90) store.give(magnet, route, LateRouteGrants.grant(magnet.hash, magnet.place, magnet.addedAt,
                targetId, binding, route.directory, policy.revision, rule.id, now, route.removeHere, standing = true, carryRules = route.carryRules))
            store.drop(magnet.hash)
        }
    }
}

/** This magnet waits under a standing permission for [target]. Returns false, showing nothing, when it does not. */
@Composable
internal fun standingMagnetStatus(hash: String, target: ProtocolMoveTarget): Boolean {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { StandingRouteStore(app) }
    val revision by StandingRouteStore.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var route by remember(hash, target.id) { mutableStateOf<StandingRoute?>(null) }
    LaunchedEffect(hash, target.id, revision) {
        route = withContext(Dispatchers.IO) {
            val state = store.read()
            state?.routes?.singleOrNull { it.targetId == target.id }?.takeIf { found ->
                state.magnets.any { it.hash == hash && it.live(System.currentTimeMillis()) && found.covers(it) } &&
                    StandingRoutes.applies(found, SmartRoutingPolicyStore(app).read())
            }
        }
    }
    val waiting = route ?: return false
    Text(tr("late_route_standing.once_its_details_are_here_chunks_copies",
        "Once its details are here, Chunks copies this job once to {targetLabel} if a rule for it matches first{carryRules, select, " +
        "yes {, with its speed and seeding rules} other {}}{removeHere, select, yes {, then removes the job here. Files stay.} other " +
        "{. The job here stays.}}",
        target.label, waiting.carryRules, waiting.removeHere))
    OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { store.keep(hash) } }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("late_route_standing.keep_this_job_only_here", "Keep this job only here"))
    }
    return true
}

/** Every standing permission, with whether it still applies, and a way to end it. */
@Composable
internal fun StandingRouteList(labels: Map<String, String>, policyRevision: Long) {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { StandingRouteStore(app) }
    val revision by StandingRouteStore.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<Pair<StandingRouteStore.State?, Set<String>>?>(null) }
    LaunchedEffect(revision, policyRevision) {
        state = withContext(Dispatchers.IO) {
            val saved = store.read()
            val policy = SmartRoutingPolicyStore(app).read()
            saved to saved?.routes.orEmpty().filter { StandingRoutes.applies(it, policy) }.map { it.targetId }.toSet()
        }
    }
    val (saved, applying) = state ?: return
    fun change(block: () -> Unit) { scope.launch(Dispatchers.IO) { block() } }
    if (saved == null) {
        Text(tr("late_route_standing.saved_permissions_for_later_magnets_could_not",
            "Saved permissions for later magnets could not be read, so none is used."))
        OutlinedButton({ change { store.reset() } }, Modifier.heightIn(min = 48.dp)) { Text(tr("late_route_standing.clear_permissions_for_later_magnets",
            "Clear permissions for later magnets")) }
        return
    }
    if (saved.routes.isEmpty()) return
    Text(tr("late_route_standing.later_magnets", "Later magnets"), style = MaterialTheme.typography.titleMedium)
    saved.routes.forEach { route ->
        key(route.targetId) {
            val label = labels[route.targetId] ?: tr("common.a_removed_client", "a removed client")
            Text(tr("late_route_standing.magnets_you_add_stopped_on_this_device",
                "Magnets you add stopped on this device are copied once to {label} in {directory} when a rule for it matches " +
                "first{carryRules, select, yes {, with their speed and seeding rules} other {}}{removeHere, select, yes {, and the " +
                "job here is then removed. Files stay.} other {. The job here stays.}}",
                label, route.directory, route.carryRules, route.removeHere))
            if (route.targetId !in applying) {
                Text(tr("late_route_standing.paused_the_rules_changed_since_you_allowed",
                    "Paused: the rules changed since you allowed this, or none for this client can be used."))
                OutlinedButton({ change {
                    val policy = SmartRoutingPolicyStore(app).read() as? SmartRoutingPolicyStore.Read.Ready
                    // Only for the rules on screen.
                    if (policy?.revision == policyRevision) store.allow(route.copy(policyRevision = policyRevision,
                        allowedAt = System.currentTimeMillis()))
                } }, Modifier.heightIn(min = 48.dp)) { Text(tr("late_route_standing.allow_with_the_current_rules",
                    "Allow {label} with the current rules",
                    label)) }
            }
            OutlinedButton({ change { store.forbid(route.targetId) } }, Modifier.heightIn(min = 48.dp)) { Text(tr("late_route_standing.stop_copying_later_magnets_to",
                "Stop copying later magnets to {label}",
                label)) }
        }
    }
    saved.magnets.filter { m -> m.live(System.currentTimeMillis()) && saved.routes.any { it.targetId in applying && it.covers(m) } }.forEach { magnet ->
        key(magnet.hash) {
            Text(tr("late_route_standing.magnet_may_still_be_copied_when_its",
                "Magnet {hash}… may still be copied when its details and the client are available.",
                magnet.hash.take(8)))
            OutlinedButton({ change { store.keep(magnet.hash) } }, Modifier.heightIn(min = 48.dp)) {
                Text(tr("late_route_standing.keep_only_here", "Keep {hash}… only here", magnet.hash.take(8)))
            }
        }
    }
}
