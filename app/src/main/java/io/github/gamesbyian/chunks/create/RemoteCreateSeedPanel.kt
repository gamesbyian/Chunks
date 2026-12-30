package io.github.gamesbyian.chunks.create

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolAdmission
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.RemotePathRule
import io.github.gamesbyian.chunks.RemotePathRuleStore
import io.github.gamesbyian.chunks.SftpReadRoutes
import io.github.gamesbyian.chunks.serverRouteLabel
import io.github.gamesbyian.chunks.isAccountRoute
import io.github.gamesbyian.chunks.serverSignedIn
import io.github.gamesbyian.chunks.WebDavReadRoutes
import io.github.gamesbyian.chunks.ServerRouteSignIn
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.ServerToLocalCopy
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientPeerCopy
import io.github.gamesbyian.chunks.rpc.FullIdentitySeedPort
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One connected client. [admitted] reads its saved transfer lock; [current] is the check that stays with every write. */
internal class RemoteSeedTarget(val clientId: String, val label: String, val admitted: () -> Boolean, val current: () -> Boolean,
                                val operations: () -> ClientOperations,
                                /** Where this client takes peers for one exact job, as the client itself reports it. */
                                val peer: suspend (TorrentMetainfoBuilder.Created) -> RemotePeerSource? = { null })

internal fun createSeedTargets(context: Context, server: MutableState<RTorrentRemote?>, aliasScope: String,
                               profiles: List<CombinedReadOnlyProtocolProfile>): List<RemoteSeedTarget> {
    val app = context.applicationContext
    fun admitted(scope: String) = { TransferPrivacyPolicyStore(app).loadInto(TransferPrivacyRuntime.session, scope) }
    fun visible(scope: String) = TransferPrivacyRuntime.session.mayView(scope)
    val remote = server.value
    val rtorrent = remote?.let {
        val id = EnvironmentSnapshots.serverIdOfAliasScope(aliasScope) ?: return@let null
        val scope = RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(aliasScope) ?: return@let null
        RemoteSeedTarget(id.value, "rTorrent", admitted(scope), { server.value === it && visible(scope) },
            { ClientOperations(RTorrentClientAdapter(it)) }) { created -> (created as? TorrentMetainfoBuilder.Result)?.let { made -> it.peerSource(made.infoHashV1) } }
    }
    val generation = RemoteCredentialLock.capture()
    val typed = profiles.mapNotNull { profile ->
        // BiglyBT adds, checks and starts one job through its Add client. aria2 cannot check files in place without starting.
        val operations = profile.operations ?: profile.addOnly?.takeIf { profile.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT }
            ?: return@mapNotNull null
        val scope = CombinedReadOnlyProtocolAdmission.privacyScope(profile) ?: return@mapNotNull null
        RemoteSeedTarget(profile.id, profile.label, admitted(scope), { RemoteCredentialLock.current(generation) && visible(scope) }, operations) { created ->
            profile.host?.let { host -> createdPeerSource(operations().client, created, profile.label, host) }
        }
    }.distinctBy { it.clientId }
    return listOfNotNull(rtorrent) + typed
}

/** A v2 or hybrid job is found by its complete identity, any other by its v1 hash. */
internal suspend fun createdPeerSource(client: TorrentClient, created: TorrentMetainfoBuilder.Created, label: String, host: String) =
    if (created.infoHashV2 == null) ClientPeerCopy.source(client, (created as TorrentMetainfoBuilder.Result).infoHashV1, label, host)
    else (client as? FullIdentitySeedPort)?.reportedPeerSource(TorrentMetainfoReader.inspectV2(created.torrent).identity, label, host)

/** One upload at a time. It outlives the screen, not the process: the engine service stays while it runs. */
internal object RemoteCreateSeedRuns {
    class Run(val created: TorrentMetainfoBuilder.Created, val target: RemoteSeedTarget, val account: String) {
        val label get() = target.label
        var step by mutableStateOf(RemoteCreateSeed.Step.UPLOADING)
        var count by mutableStateOf(0L)
        var outcome by mutableStateOf<RemoteCreateSeed.Outcome?>(null)
        @Volatile var stopped = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var latest by mutableStateOf<Run?>(null)
        private set

    val active: Int get() = if (latest.let { it != null && it.outcome == null }) 1 else 0

    /** Ends an upload. A torrent already handed to the client is left to finish its check. */
    fun stopUpload() { latest?.takeIf { it.outcome == null && it.step == RemoteCreateSeed.Step.UPLOADING }?.stopped = true }

    @Synchronized fun start(context: Context, request: TorrentMetainfoBuilder.Request, created: TorrentMetainfoBuilder.Created,
                            target: RemoteSeedTarget, rule: RemotePathRule): Boolean {
        if (latest.let { it != null && it.outcome == null }) return false
        val account = serverRouteLabel(rule.treeUri) ?: return false
        val store = RemotePathRuleStore(context)
        val run = Run(created, target, account)
        latest = run
        fun current() = !run.stopped && target.current() &&
            rule in (store.read(target.clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
        val name = "chunks-seed-" + UUID.randomUUID().toString().take(8)
        scope.launch {
            run.outcome = RemoteCreateSeed.run(request, created, rule.remoteRoot, name,
                connect = {
                    if (SftpReadRoutes.isSftp(rule.treeUri)) SftpReadRoutes.upload(rule.treeUri, name) { !run.stopped }
                    else WebDavReadRoutes.upload(rule.treeUri, name) { !run.stopped }
                }, operations = target.operations(),
                current = ::current) { step, count ->
                run.step = step
                run.count = count
            }
        }
        // Without the service the upload still runs while Chunks stays open.
        try { io.github.gamesbyian.chunks.LocalEngineService.start(context.applicationContext) } catch (_: Exception) { }
        return true
    }
}

internal fun describe(run: RemoteCreateSeedRuns.Run): String = when (val outcome = run.outcome) {
    null -> when (run.step) {
        RemoteCreateSeed.Step.UPLOADING -> "Uploading ${run.count} of ${run.created.totalBytes} bytes to ${run.account}. It continues when you leave this screen. " +
            "A dropped connection is tried again."
        RemoteCreateSeed.Step.ADDING -> "Adding the torrent to ${run.label}, stopped."
        RemoteCreateSeed.Step.CHECKING -> "${run.label} is checking every piece: ${run.count} of ${run.created.totalBytes} bytes."
        RemoteCreateSeed.Step.STARTING -> "Every piece matched. Starting on ${run.label}."
    }
    is RemoteCreateSeed.Outcome.Started -> "${run.label} matched every piece and " +
        (if (outcome.seeding) "reports it is seeding" else "queued it to seed") + " from ${outcome.folder}. " +
        "Peers reaching it has not been checked."
    is RemoteCreateSeed.Outcome.Refused -> outcome.reason.trimEnd('.') + ". The torrent was not added." +
        (outcome.leftover?.let { " Some uploaded files may remain in $it." } ?: "")
    is RemoteCreateSeed.Outcome.Review -> outcome.reason + " Check it in Transfers on ${run.label}. The files are in ${outcome.folder}."
}

@Composable
internal fun RemoteCreateSeedPanel(created: TorrentMetainfoBuilder.Created, request: TorrentMetainfoBuilder.Request,
                                   targets: List<RemoteSeedTarget>, current: () -> Boolean) {
    val run = RemoteCreateSeedRuns.latest?.takeIf { it.created === created || it.outcome == null }
    if (run == null && targets.isEmpty()) return
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    var open by remember(created) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (run != null) {
            Text(describe(run), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            val stoppable = run.outcome == null && run.step == RemoteCreateSeed.Step.UPLOADING
            if (stoppable) OutlinedButton(onClick = { run.stopped = true }, modifier = button) { Text("Stop the upload") }
        }
        if (run?.outcome is RemoteCreateSeed.Outcome.Started) key(run) { RemoteSeedCheck(run) }
        val finished = run == null || run.outcome is RemoteCreateSeed.Outcome.Refused
        if (finished && !open) OutlinedButton(onClick = { open = true }, modifier = button.testTag(CREATE_REMOTE_SEED_TAG)) {
            Text("Seed from a connected client…")
        }
        if (finished && open) RemoteSeedChoices(created, request, targets, current) { open = false }
    }
}

@Composable
private fun RemoteSeedChoices(created: TorrentMetainfoBuilder.Created, request: TorrentMetainfoBuilder.Request,
                              targets: List<RemoteSeedTarget>, current: () -> Boolean, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val refusal = remember(created) { RemoteCreateSeed.unsupported(request) }
    val choices by produceState<List<Pair<RemoteSeedTarget, RemotePathRule>>?>(null, targets) {
        value = withContext(Dispatchers.IO) {
            val store = RemotePathRuleStore(context)
            targets.filter { it.admitted() && it.current() && RemoteCreateSeed.accepts(created) { it.operations().client } }.flatMap { target ->
                (store.read(target.clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                    .filter { isAccountRoute(it.treeUri) }.map { target to it }
            }
        }
    }
    val rows = choices
    when {
        refusal != null -> Text(refusal)
        rows == null -> Text("Reading saved server folders…")
        rows.isEmpty() -> Text((if (created.infoHashV2 == null) "No connected client has an SFTP or WebDAV folder yet. "
            else "A v2 or hybrid torrent needs qBittorrent ${QBittorrentClient.FULL_IDENTITY_VERSIONS_TEXT} with an SFTP or WebDAV folder. ") + "Open one of its finished transfers, then " +
            "Files on this device, and set up SFTP or WebDAV. You can also do this in the client's settings, under File access.")
        else -> rows.forEach { (target, rule) ->
            key(target.clientId, rule.remoteRoot) {
                RemoteSeedChoice(created, target, rule) {
                    if (current() && target.current() && RemoteCreateSeedRuns.start(context, request, created, target, rule)) close()
                }
            }
        }
    }
    OutlinedButton(onClick = close, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Not now") }
}

@Composable
private fun RemoteSeedChoice(created: TorrentMetainfoBuilder.Created, target: RemoteSeedTarget, rule: RemotePathRule,
                             start: () -> Unit) {
    val account = serverRouteLabel(rule.treeUri) ?: return
    Text("${target.label} · ${rule.remoteRoot}", style = MaterialTheme.typography.titleSmall)
    ServerRouteSignIn(rule.treeUri, enabled = true)
    if (!serverSignedIn(rule.treeUri)) return
    Text("Chunks uploads ${created.totalBytes} bytes to a new folder there as $account. It adds the torrent stopped, " +
        "${target.label} checks every piece, and only a complete result starts seeding. Nothing already on the server is " +
        "replaced. Trackers and peers will see that client's address.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = start, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("Upload, verify and seed on ${target.label}")
    }
}

/** On request: whether the new seed answers this device as a peer. */
@Composable
private fun RemoteSeedCheck(run: RemoteCreateSeedRuns.Run) {
    val scope = rememberCoroutineScope()
    var busy by remember(run) { mutableStateOf(false) }
    var said by remember(run) { mutableStateOf<String?>(null) }
    OutlinedButton(onClick = {
        busy = true
        scope.launch {
            said = try { withContext(Dispatchers.IO) { askSeed(run.created, run.target) } }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { "${run.label} did not report where it takes peers." }
            busy = false
        }
    }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$CREATE_REMOTE_SEED_TAG.check")) {
        Text(if (busy) "Asking ${run.label}…" else "Check the seed from this device")
    }
    said?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

/** The same exact target that was seeded, at the address and port it reports now. */
internal suspend fun askSeed(created: TorrentMetainfoBuilder.Created, target: RemoteSeedTarget,
                             resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }): String {
    // A pure v2 swarm meets under the first 20 bytes of its hash (BEP 52).
    val hash = (created as? TorrentMetainfoBuilder.Result)?.infoHashV1 ?: requireNotNull(created.infoHashV2).take(40)
    if (!target.current()) return "This client changed. Open it in Transfers instead."
    val source = target.peer(created) ?: return "${target.label} did not report where it takes peers."
    if (!target.current()) return "This client changed. Open it in Transfers instead."
    if (source.isPrivate) return "This torrent is private, so only its tracker may introduce peers."
    if (!source.isActive) return "${target.label} is not running this torrent now."
    if (source.listenPort !in 1L..65_535L) return "${target.label} did not report where it takes peers."
    return when (val at = ServerToLocalCopy.peerAddress(source, resolve, null)) {
        is ServerToLocalCopy.PeerAddress.Refused ->
            if (at.addressProblem) "Chunks could not find an address for ${target.label}." else at.reason
        is ServerToLocalCopy.PeerAddress.At -> {
            val port = source.listenPort.toInt()
            if (!target.current()) return "This client changed. Open it in Transfers instead."
            val answer = SeedHandshake.ask(at.address, port, hash.lowercase(), created.pieceCount)
            if (!target.current()) return "This client changed. Open it in Transfers instead."
            SeedHandshake.describe(answer, target.label, "${at.literal}:$port")
        }
    }
}

internal const val CREATE_REMOTE_SEED_TAG = "chunks.create.remote_seed"
