package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteSmartConnect
import io.github.gamesbyian.chunks.rpc.RpcHttpStatusException
import io.github.gamesbyian.chunks.rpc.TransportFailure
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import io.github.gamesbyian.chunks.l10n.tr

/** When a failed read-only check of a remembered client is worth repeating without being asked, and how soon. */
internal object ReconnectPolicy {
    /** Before each try. After the last one Chunks waits for the person, the next return to the app or the next use. */
    val WAITS_MS = listOf(0L, 2_000L, 5_000L, 15_000L, 30_000L, 60_000L)
    /** However often screens change, tries at one client are at least this far apart. */
    const val APART_MS = 2_000L

    /**
     * Only a client that can't be reached, or whose gateway is failing for now. A refused login, a certificate problem, a
     * rate limit or an unexpected reply needs the person, and more tries could lock an account.
     */
    fun passing(failure: Throwable): Boolean = when (failure) {
        is RemoteSmartConnect.ConnectionFailed ->
            failure.category == RemoteSmartConnect.Category.NETWORK || failure.category == RemoteSmartConnect.Category.SERVICE
        is RpcHttpStatusException -> failure.status in 500..599
        is kotlinx.coroutines.TimeoutCancellationException -> true
        else -> when (TransportFailure.stageOf(failure)) {
            TransportFailure.Stage.DNS, TransportFailure.Stage.REFUSED, TransportFailure.Stage.TIMEOUT,
            TransportFailure.Stage.NO_ROUTE, TransportFailure.Stage.CONNECTION_LOST -> true
            else -> false
        }
    }

    /** Runs [attempt] until it returns false, with the waits above. True when every try was used. */
    suspend fun repeat(sinceLastMs: Long = Long.MAX_VALUE, attempt: suspend () -> Boolean): Boolean {
        for ((index, wait) in WAITS_MS.withIndex()) {
            delay(if (index == 0) APART_MS - sinceLastMs.coerceIn(0, APART_MS) else wait)
            if (!attempt()) return false
        }
        return true
    }
}

/**
 * How it goes with signing in again to the one remembered rTorrent account that is wanted now. Kept with the session through
 * Activity recreation, in memory only. It holds the account's exact scope, never its password, and starts nothing itself.
 */
internal class RememberedReconnect {
    enum class Phase {
        IDLE, CONNECTING,
        /** It couldn't be reached; the next try is on its way. */
        WAITING,
        /** It couldn't be reached and no further try is planned. */
        UNREACHED,
        /** The client answered, or the connection was refused, in a way that only the person can put right. */
        NEEDS_PERSON
    }

    var phase by mutableStateOf(Phase.IDLE)
        private set
    var scope by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    /** The login itself was refused. */
    var signInRefused by mutableStateOf(false)
        private set
    /** The person cancelled a check. Only their own next request starts another. */
    var held by mutableStateOf(false)
        private set
    /** Advances when the person asks. */
    var requests by mutableIntStateOf(0)
        private set
    private var lastTryNanos: Long? = null

    fun phaseFor(wanted: String?): Phase = if (wanted != null && wanted == scope) phase else Phase.IDLE

    fun sinceLastMs(wanted: String): Long =
        lastTryNanos?.takeIf { scope == wanted }?.let { (System.nanoTime() - it) / 1_000_000 } ?: Long.MAX_VALUE

    /** The person wants this account now, or wants another try. */
    fun ask() {
        held = false
        phase = Phase.IDLE
        message = null
        signInRefused = false
        requests++
    }

    fun hold() {
        held = true
        phase = Phase.IDLE
        message = null
    }

    fun connecting(wanted: String) {
        lastTryNanos = System.nanoTime()
        scope = wanted
        phase = Phase.CONNECTING
        message = null
        signInRefused = false
    }

    fun failed(wanted: String, failure: Exception, words: String) {
        if (scope != wanted) return
        signInRefused = (failure as? RemoteSmartConnect.ConnectionFailed)?.category == RemoteSmartConnect.Category.AUTH
        phase = if (ReconnectPolicy.passing(failure)) Phase.WAITING else Phase.NEEDS_PERSON
        message = words
    }

    /** Every planned try was used. */
    fun rest(wanted: String) { if (phaseFor(wanted) == Phase.WAITING) phase = Phase.UNREACHED }

    /** A session exists, whoever made it. */
    fun connected() {
        phase = Phase.IDLE
        message = null
        signInRefused = false
        held = false
    }

    /** A try that ended without an answer, as when the Activity was recreated. */
    fun interrupted(wanted: String) { if (phaseFor(wanted) == Phase.CONNECTING) phase = Phase.IDLE }
}

private fun mayRead(accountScope: String): Boolean {
    TransferPrivacyPolicyStore.revision
    TransferPrivacyRuntime.lifecycleRevision
    TransferPrivacyRuntime.visibilityRevision
    return RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(accountScope)?.let(TransferPrivacyRuntime.session::mayView) == true
}

/**
 * Signs in again to [wanted] while the app is in front, wherever the person is, without moving them. It uses the ordinary
 * authenticated read-only Connect ([connect]) and never sends an Add or any other change. [use] names what needs the client
 * now: a new use, a return to the app or the person's request starts a fresh short series of tries.
 */
@Composable
internal fun RememberedReconnectEffect(
    state: RememberedReconnect, wanted: RemoteCredentials?, allowed: Boolean, connected: Boolean, use: Any?,
    /** Starts one try, or joins the one already running, and returns when it has ended. */
    connect: suspend (RemoteCredentials) -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latest by rememberUpdatedState(connect)
    LaunchedEffect(connected) { if (connected) state.connected() }
    val scope = wanted?.let(RemoteVerifiedUiIdentity::aliasScopeOf)
    // A protected account is left alone until it is unlocked. Read here, so that locking doesn't recompose the whole app.
    val unlocked = scope != null && mayRead(scope)
    LaunchedEffect(scope, unlocked, allowed, connected, use, state.requests, state.held, lifecycle) {
        if (wanted == null || scope == null || !unlocked || !allowed || connected || state.held) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (state.phaseFor(scope) == RememberedReconnect.Phase.NEEDS_PERSON) return@repeatOnLifecycle
            val used = ReconnectPolicy.repeat(state.sinceLastMs(scope)) {
                latest(wanted)
                state.phaseFor(scope) == RememberedReconnect.Phase.WAITING
            }
            if (used) state.rest(scope)
        }
    }
}

/** Add while its chosen saved client is being connected to: the same place, with the choice of client and how it goes. */
@Composable
internal fun WaitingAdd(destinationPicker: @Composable () -> Unit, onBack: () -> Unit, notice: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(tr("common.add_a_transfer", "Add a transfer"), style = MaterialTheme.typography.titleLarge)
        destinationPicker()
        notice()
        UniversalAddBackAction(onBack)
    }
}

/** What Add shows in place of a client that isn't connected yet. The source, the chosen client and Start all stay as they were. */
@Composable
internal fun ReconnectNotice(client: String, state: RememberedReconnect, scope: String, onTry: () -> Unit, onSignIn: () -> Unit) {
    val phase = state.phaseFor(scope)
    val busy = phase == RememberedReconnect.Phase.CONNECTING || phase == RememberedReconnect.Phase.WAITING
    Column(Modifier.fillMaxWidth().testTag("add-reconnect"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(when (phase) {
                RememberedReconnect.Phase.CONNECTING -> tr("remembered_reconnect.connecting_to", "Connecting to {client}…", client)
                RememberedReconnect.Phase.WAITING -> tr("remembered_reconnect.cant_be_reached_trying_again",
                    "{client} can't be reached. Trying again…",
                    client)
                RememberedReconnect.Phase.UNREACHED -> tr("remembered_reconnect.cant_be_reached", "{client} can't be reached.", client)
                RememberedReconnect.Phase.NEEDS_PERSON -> if (state.signInRefused) tr("remembered_reconnect.refused_the_saved_login",
                    "{client} refused the saved login.",
                    client) else tr("remembered_reconnect.needs_attention",
                    "{client} needs attention.",
                    client)
                RememberedReconnect.Phase.IDLE -> tr("remembered_reconnect.isnt_connected", "{client} isn't connected.", client)
            }, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall)
        }
        if (!busy) state.message?.takeIf { phase != RememberedReconnect.Phase.IDLE && !state.signInRefused }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall) }
        Text(tr("remembered_reconnect.your_torrent_is_kept_nothing_is_added", "Your torrent is kept. Nothing is added until you tap Add."), style = MaterialTheme.typography.bodySmall)
        if (!busy) ResponsiveActionGroup(maxColumns = 2) { place ->
            if (!state.signInRefused) Button(onClick = onTry, modifier = place.testTag("add-reconnect-try")) { Text(tr("common.try_again",
                "Try again")) }
            OutlinedButton(onClick = onSignIn, modifier = place.testTag("add-reconnect-sign-in")) {
                Text(if (state.signInRefused) tr("remembered_reconnect.sign_in", "Sign in") else tr("remembered_reconnect.connection_settings", "Connection settings")) }
        }
    }
}

/** The same, in a few words, for the strip above the footer. A lasting problem is shown with the client itself. */
internal fun reconnectStripItem(client: String?, state: RememberedReconnect, scope: String?): StripItem? = when (state.phaseFor(scope)) {
    RememberedReconnect.Phase.CONNECTING -> StripItem("reconnect", tr("remembered_reconnect.connecting_to_2",
        "Connecting to {client}",
        client ?: tr("common.rtorrent", "rTorrent")), true)
    RememberedReconnect.Phase.WAITING -> StripItem("reconnect", tr("remembered_reconnect.cant_be_reached_trying_again_2",
        "{client} can't be reached. Trying again",
        client ?: tr("common.rtorrent", "rTorrent")), true)
    else -> null
}

/**
 * Add needs a list that was read just now. When the last read of the connected account failed or is old, as after hours in
 * another app, this reads it again while Add is shown for it, instead of leaving Add unavailable.
 */
@Composable
internal fun RevalidateForAdd(active: Boolean, session: Any?, stale: () -> Boolean, observedAt: () -> Long?, loading: () -> Boolean,
                              refused: () -> Boolean, refresh: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val read by rememberUpdatedState(refresh)
    LaunchedEffect(active, session, lifecycle) {
        if (!active || session == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            fun old() = observedAt().let { it == null || System.currentTimeMillis() - it !in 0..OLD_MS }
            if (!stale() && !old()) return@repeatOnLifecycle
            ReconnectPolicy.repeat {
                if (!loading()) read()
                androidx.compose.runtime.snapshotFlow { loading() }.collectUntilIdle()
                stale() && !refused()
            }
        }
    }
}

private suspend fun kotlinx.coroutines.flow.Flow<Boolean>.collectUntilIdle() { first { !it } }

private const val OLD_MS = 60_000L
