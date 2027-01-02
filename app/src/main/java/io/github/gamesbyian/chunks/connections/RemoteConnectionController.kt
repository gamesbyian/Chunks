package io.github.gamesbyian.chunks.connections

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.gamesbyian.chunks.BiglyAccount
import io.github.gamesbyian.chunks.ConnectionDiagnostics
import io.github.gamesbyian.chunks.RememberedReconnect
import io.github.gamesbyian.chunks.RememberedReconnectEffect
import io.github.gamesbyian.chunks.RememberedRemoteProfileRoster
import io.github.gamesbyian.chunks.RememberedRemoteProtocolProfiles
import io.github.gamesbyian.chunks.RemoteCredentialActionQueue
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.RemoteProtocolCombinedProfiles
import io.github.gamesbyian.chunks.RemoteProtocolConnect
import io.github.gamesbyian.chunks.RemoteProtocolLabels
import io.github.gamesbyian.chunks.RemoteSessionOwner
import io.github.gamesbyian.chunks.RemoteVerifiedUiIdentity
import io.github.gamesbyian.chunks.RevalidateForAdd
import io.github.gamesbyian.chunks.SavedAddProfileReconnect
import io.github.gamesbyian.chunks.SavedRemoteProfiles
import io.github.gamesbyian.chunks.Section
import io.github.gamesbyian.chunks.TypedConnectStageWitness
import io.github.gamesbyian.chunks.UniversalAddRouteTarget
import io.github.gamesbyian.chunks.VerifiedConnectionNotice
import io.github.gamesbyian.chunks.add.AddWorkflow
import io.github.gamesbyian.chunks.isLoginRefused
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.readableFailure
import io.github.gamesbyian.chunks.remote.RemoteListViewState
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.ScopedTransmissionHeaders
import io.github.gamesbyian.chunks.rpc.RemoteSmartConnect
import io.github.gamesbyian.chunks.rpc.connectVerifiedRTorrent
import io.github.gamesbyian.chunks.shell.AppNavigation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Composition lifetime only. Never saved or retained across Activity recreation. */
internal class ConnectionUiState(val addLogin: SavedAddProfileReconnect) {
    var delugeDaemonHostId by mutableStateOf("")
    var readOnlyBackendError by mutableStateOf<String?>(null)
    var readOnlyConnectJob by mutableStateOf<Job?>(null)
    var verifiedConnectionNotice by mutableStateOf<VerifiedConnectionNotice?>(null)
    // The current refresh error is an observed login refusal (HTTP 401/403).
    // Derived per message, so any later error or success clears it.
    var loginRefusedError by mutableStateOf<String?>(null)
    var connectDiagnostics by mutableStateOf(ConnectionDiagnostics())
    var connectJob by mutableStateOf<Job?>(null)
}

/**
 * Signing in to clients and signing out again: the Connections form's actions, the one rTorrent session,
 * the other client types, the saved logins and the list's read-only refresh. It sends only sign-ins and
 * list reads; commands to a client stay with the screens that confirm them.
 */
internal class RemoteConnectionController(
    val form: ConnectionForm,
    private val session: RemoteSessionOwner,
    private val profiles: SavedRemoteProfiles,
    private val credentialChanges: RemoteCredentialActionQueue,
    private val ui: ConnectionUiState,
    private val navigation: AppNavigation,
    private val add: AddWorkflow,
    private val view: RemoteListViewState,
    private val scope: CoroutineScope
) {
    /** Screens delegate to the state itself: one stable object for their remembered lambdas to capture. */
    val loadingState = mutableStateOf(false)
    var loading by loadingState
        private set
    val errorState = mutableStateOf<String?>(null)
    var error by errorState
        private set

    private var endpoint by form::endpoint
    private var rpcPath by form::rpcPath
    private var username by form::username
    private var connectionName by form::name
    private var connectionDraftEdited by form::edited
    private var chosenBackend by form::backend
    private var explicitDisconnectSuppressed by form::signedOut
    private val secret get() = form.secret
    private var section by navigation::section
    private val server by session.server
    private var stale by session.stale
    private val aliasScope by session.aliasScope
    private var verifiedReadOnlyProfileId by session.verifiedProtocolProfileId
    private var transientReadOnlyProfile by session.transientProtocolProfile
    private val reconnect get() = session.reconnect
    private val vault get() = profiles.vault
    private val savedProfiles get() = profiles.rTorrent.value
    private val rememberLogin get() = profiles.remembering.value
    private var credentialNotice by profiles.notice

    // Profile switches and Disconnect retire the same session and view state.
    // Their sign-out and pending Connect choices are separate user actions.
    private fun detach(cancelConnect: Boolean = true) {
        session.detach()
        if (cancelConnect) ui.connectJob?.cancel()
        view.forgetSession()
        loading = false
        error = null
    }

    // The latest readback request a refresh() of THIS composition has covered:
    // a call while loading queues one more read with a fresh ticket.
    private val servedReadback = longArrayOf(-1L)
    fun refresh() {
        servedReadback[0] = session.readbackRequests.longValue
        val remote = server
        if (remote != null) {
            if (loading) {
                // A mutation might settle during a manual refresh. Queue one
                // additional read rather than silently dropping its readback.
                session.remoteFence.queueRefresh()
            } else {
                loading = true
                scope.launch {
                    session.readInventory(remote,
                        onReadStarted = { error = null },
                        onAccepted = view::closeInspection,
                        onFailure = { failure ->
                            error = readableFailure(failure)
                            ui.loginRefusedError = if (isLoginRefused(failure)) error else null
                        })
                    if (server === remote) loading = false
                }
            }
        }
    }

    /** Disconnect does not forget credentials, transfer bytes or Add draft. */
    fun disconnect(restoreSavedLogin: Boolean = true) {
        // Retire pending automatic restoration BEFORE server becomes null.
        // No Compose effect may turn a deliberate Disconnect into reconnect.
        // Making room for a new connection is not a wish to stay signed out.
        if (restoreSavedLogin) {
            explicitDisconnectSuppressed = true
            vault.setSignedOut(true)
        }
        detach(cancelConnect = false)
        ui.verifiedConnectionNotice = null
        connectionName = ""
        section = Section.SERVER
        if (!restoreSavedLogin) return
        val oldEndpoint = endpoint
        val oldUsername = username
        val oldPassword = secret.use()
        val credentialRevision = credentialChanges.snapshotRevision()
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try { vault.load() } catch (_: Exception) { null }
            }
            // A stale vault read must never replace a new connection, Forget,
            // updated login draft or a newer authenticated principal.
            if (server == null && !loading && section == Section.SERVER &&
                rememberLogin && saved != null &&
                credentialChanges.isLatest(credentialRevision) &&
                endpoint == oldEndpoint && username == oldUsername && secret.use() == oldPassword) {
                endpoint = saved.endpoint
                username = saved.username
                secret.useSaved(saved.password)
            }
        }
    }

    private fun fillForm(profile: RememberedRemoteProfileRoster.Profile) {
        // Explicitly choosing another saved account abandons an
        // older Add-return promise. Re-selecting the same account
        // while editing its login leaves that draft intact.
        ui.addLogin.abandonIfDifferent(
            RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials))
        chosenBackend = RemoteBackendKind.RTORRENT
        ui.delugeDaemonHostId = ""
        ui.readOnlyBackendError = null
        verifiedReadOnlyProfileId = null
        endpoint = profile.credentials.endpoint
        rpcPath = ""
        username = profile.credentials.username
        secret.useSaved(profile.credentials.password)
        connectionName = profile.label
        connectionDraftEdited = true
        error = null
    }

    /** The one read-only rTorrent sign-in: for the form, or for the [saved] login of an account that was verified before. */
    fun connect(saved: RemoteCredentials? = null) {
        // An advanced RPC path makes this one exact address: no discovery.
        val target = if (saved != null) saved.endpoint else try { RemoteSmartConnect.withExactPath(endpoint, rpcPath) }
            catch (invalid: IllegalArgumentException) {
                error = invalid.message
                ui.connectDiagnostics = ConnectionDiagnostics()
                null
            }
        if (!loading && target != null && server == null) {
            loading = true
            error = null
            val ticket = session.remoteFence.begin("main")
            // Invalidate every earlier pending Connect's right to
            // remember credentials, before any network suspension.
            RemoteCredentialLock.invalidate()
            // Freeze credentials for this one connection attempt.
            // A later edit or lifecycle reset cannot redirect it.
            val settings = saved ?: RemoteCredentials(target, username, secret.use())
            val savedScope = saved?.let(RemoteVerifiedUiIdentity::aliasScopeOf)
            if (savedScope != null) reconnect.connecting(savedScope)
            val preferredConnectionName = connectionName.trim()
                .takeIf { it.isNotEmpty() && saved == null }
            ui.connectDiagnostics = ConnectionDiagnostics()
            ui.connectJob = scope.launch {
                try {
                    // A previously requested OFF→ON/Forget must
                    // commit in tap order before this Connect
                    // claims fresh credential-saving authority.
                    credentialChanges.awaitSettled()
                    if (!session.remoteFence.current(ticket)) return@launch
                    // Human Forget/Remember taps occurring during the
                    // ensuing RPC or saved-profile IO must own the
                    // notice and profile UI, even on a successful Connect.
                    val connectedUiRevision = credentialChanges.snapshotRevision()
                    val saveThisLogin = rememberLogin
                    val credentialTicket = RemoteCredentialLock.beginConnection()
                    val discovered = RemoteSmartConnect.connect(
                        settings.endpoint, settings.username, settings.password,
                        onAttempt = { index, total, candidate ->
                            if (session.remoteFence.current(ticket)) ui.connectDiagnostics =
                                ConnectionDiagnostics(ConnectionDiagnostics.progress(index, total, candidate))
                        }
                    ) { credentials -> connectVerifiedRTorrent(credentials, ticket.view) }
                    val (candidate, v, list) = discovered.response
                    // The verified RPC endpoint may differ from
                    // the pasted browser URL or a hostname with a
                    // single candidate. Never scope a verified
                    // principal to an unverified draft address.
                    val verifiedSettings = discovered.credentials
                    if (session.attachVerified(ticket, candidate,
                            RemoteVerifiedUiIdentity.aliasScopeOf(verifiedSettings), v, list)) {
                        // A local-prepared magnet may have waited through login.
                        // Apply its source-mode selection once to this exact account.
                        add.remoteSessions.forAccount(aliasScope)
                        // A form that is being filled in for another client is left alone.
                        if (saved == null || (!connectionDraftEdited && chosenBackend == RemoteBackendKind.RTORRENT)) {
                            endpoint = verifiedSettings.endpoint
                            // The fields stay aligned with the authenticated
                            // probe even if edited while Connect was running.
                            // Otherwise Disconnect could offer a reconnect
                            // to an unverified different account.
                            username = verifiedSettings.username
                            // The full address now carries the path.
                            rpcPath = ""
                        }
                        // Only an authenticated, positively verified
                        // manual/new session clears deliberate Disconnect.
                        // A failed login cannot re-enable auto retry.
                        explicitDisconnectSuppressed = false
                        vault.setSignedOut(false)
                        // A local-origin .torrent can be prepared before a
                        // remote login. Keep its reviewed Add draft visible
                        // after connecting, without submitting any RPC.
                        when {
                            // Signed in again without leaving Add: the waiting source goes to the chosen client.
                            section == Section.ADD_CHOOSE -> {
                                ui.addLogin.abandon()
                                if (add.destination == UniversalAddRouteTarget.RTorrent(aliasScope)) add.chooseSignedInClient()
                            }
                            ui.addLogin.consumeAuthenticated(aliasScope) && saved == null &&
                                section == Section.SERVER ->
                                add.chooseSignedInClient()
                            saved == null -> {
                                section = Section.SERVER
                                val verifiedId = io.github.gamesbyian.chunks.model
                                    .EnvironmentSnapshots.serverIdOfAliasScope(aliasScope)?.value
                                ui.verifiedConnectionNotice = VerifiedConnectionNotice(
                                    preferredConnectionName
                                        ?: savedProfiles.firstOrNull { it.id == verifiedId }?.label
                                        ?: RememberedRemoteProfileRoster.addressOf(verifiedSettings.endpoint),
                                    saved = null // persistence has not been observed yet
                                )
                            }
                            // Signing in again never moves the current screen.
                        }
                        val settlement = profiles.settleVerifiedRTorrent(
                            verifiedSettings, credentialTicket, preferredConnectionName, saveThisLogin, connectedUiRevision
                        ) { session.remoteFence.current(ticket) && server === candidate }
                        if (settlement != null) {
                            if (saved == null || !connectionDraftEdited)
                                connectionDraftEdited = !(settlement.persisted && saveThisLogin)
                            // Do not retain another copy in the screen field.
                            if (saved == null || !connectionDraftEdited) secret.clear()
                            ui.verifiedConnectionNotice?.let { existing ->
                                ui.verifiedConnectionNotice = existing.copy(
                                    label = settlement.savedLabel ?: existing.label,
                                    saved = settlement.persisted && saveThisLogin && settlement.savedLabel != null
                                )
                            }
                        }
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    savedScope?.let(reconnect::interrupted)
                    throw cancel
                } catch (failure: Exception) {
                    if (session.remoteFence.current(ticket) && server == null) {
                        error = readableFailure(failure)
                        if (savedScope != null) reconnect.failed(savedScope, failure, error.orEmpty())
                        ui.connectDiagnostics = if (failure is RemoteSmartConnect.ConnectionFailed)
                            ConnectionDiagnostics(attempts = failure.attempts,
                                advice = RemoteSmartConnect.repairAdvice(failure, settings.endpoint))
                        else ConnectionDiagnostics()
                    }
                } finally {
                    if (session.remoteFence.current(ticket)) loading = false
                }
            }
        }
    }

    /** The person chose this saved account for Add. Its saved login is checked here, and a different account that is
     *  connected now makes way for it. Nothing is sent but that check. */
    fun connectSavedForAdd(profile: RememberedRemoteProfileRoster.Profile) {
        detach()
        explicitDisconnectSuppressed = false
        vault.setSignedOut(false)
        connectionDraftEdited = false
        add.destination = UniversalAddRouteTarget.RTorrent(RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials))
        section = Section.ADD_CHOOSE
        reconnect.ask()
    }

    /** To the form with this saved account filled in, for what only the person can put right. Add's source is kept. */
    fun openSavedLogin(profile: RememberedRemoteProfileRoster.Profile) {
        detach()
        ui.addLogin.requestAuthentication(RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials))
        fillForm(profile)
        credentialNotice = tr("main_activity.sign_in_to_to_go_on_with",
            "Sign in to {profileLabel} to go on with your Add. Your torrent is kept.",
            profile.label)
        section = Section.SERVER
    }

    /** Retire only the UI session; saved profiles and server jobs stay. A new profile is not refilled from the old one. */
    fun startNewConnection() {
        // Retire only the UI session; saved profiles and server jobs remain intact.
        // Suppress the ordinary Disconnect credential refill for a NEW profile.
        ui.addLogin.abandon()
        disconnect(restoreSavedLogin = false)
        endpoint = ""
        rpcPath = ""
        username = ""
        secret.clear()
        connectionName = ""
        connectionDraftEdited = true
        credentialNotice = null
        ui.connectDiagnostics = ConnectionDiagnostics()
        ui.readOnlyConnectJob?.cancel()
        ui.readOnlyConnectJob = null
        ui.readOnlyBackendError = null
        ui.delugeDaemonHostId = ""
        chosenBackend = RemoteBackendKind.RTORRENT
        verifiedReadOnlyProfileId = null
        transientReadOnlyProfile = null
    }

    fun cancelConnect() {
        // A cancelled explicit Add-target login cannot route a
        // future unrelated successful Connect back into Add.
        ui.addLogin.abandon()
        // Discovery is read-only, so abandoning it changes nothing.
        ui.connectJob?.cancel()
        ui.readOnlyConnectJob?.cancel()
        reconnect.hold()
        session.remoteFence.invalidate()
        RemoteCredentialLock.invalidate()
        loading = false
        ui.connectDiagnostics = ConnectionDiagnostics()
        error = tr("main_activity.connection_check_cancelled_nothing_was_changed_on",
            "Connection check cancelled. Nothing was changed on the remote client.")
        ui.readOnlyBackendError = tr("main_activity.connection_check_cancelled_nothing_was_changed",
            "Connection check cancelled. Nothing was changed.")
    }

    fun chooseBackend(kind: RemoteBackendKind) {
        if (!loading && kind != chosenBackend) {
            // Switching type abandons any in-flight check and its
            // right to save; a typed password never crosses types.
            ui.readOnlyConnectJob?.cancel()
            RemoteCredentialLock.invalidate()
            ui.addLogin.abandon()
            chosenBackend = kind
            secret.clear()
            ui.delugeDaemonHostId = ""
            ui.readOnlyBackendError = null
        }
    }

    fun connectChosenClient(
        context: Context, showDaemons: (List<String>) -> Unit, transmissionHeaders: ScopedTransmissionHeaders? = null,
        openInventory: (BiglyAccount) -> Unit
    ) {
        val connectWitness = TypedConnectStageWitness.begin(context)
        if (!loading && server == null && chosenBackend != RemoteBackendKind.RTORRENT) {
            connectWitness?.mark(TypedConnectStageWitness.Phase.ACCEPTED)
            // Freeze the exact type, address, account, secret, daemon,
            // label and remember choice before any suspension.
            val kind = chosenBackend
            val draftEndpoint = endpoint
            val draftUser = username
            val draftPassword = secret.use()
            val draftDaemon = ui.delugeDaemonHostId
            val saveThisLogin = rememberLogin
            val label = connectionName.trim()
                .takeIf { RememberedRemoteProtocolProfiles.validLabel(it) }
            loading = true
            ui.readOnlyBackendError = null
            credentialNotice = null
            RemoteCredentialLock.invalidate()
            ui.readOnlyConnectJob?.cancel()
            var job: kotlinx.coroutines.Job? = null
            job = scope.launch {
                try {
                    credentialChanges.awaitSettled()
                    connectWitness?.mark(TypedConnectStageWitness.Phase.QUEUE_SETTLED)
                    val uiRevision = credentialChanges.snapshotRevision()
                    val credentialTicket = RemoteCredentialLock.beginConnection()
                    if (kind == RemoteBackendKind.BIGLYBT) {
                        if (!credentialChanges.isLatest(uiRevision) || ui.readOnlyConnectJob !== job) {
                            connectWitness?.mark(TypedConnectStageWitness.Phase.SUPERSEDED)
                            return@launch
                        }
                        val address = RemoteProtocolConnect.normalizeEndpoint(kind, draftEndpoint)
                        openInventory(BiglyAccount(RemoteCredentials(address, draftUser, draftPassword),
                            label, credentialTicket.takeIf { saveThisLogin }))
                        secret.clear()
                        connectWitness?.mark(TypedConnectStageWitness.Phase.INVENTORY_HANDOFF)
                        return@launch
                    }
                    connectWitness?.mark(TypedConnectStageWitness.Phase.VERIFYING)
                    val verified = withContext(Dispatchers.IO) {
                        kotlinx.coroutines.withTimeout(60_000) {
                            RemoteProtocolConnect.connect(kind, draftEndpoint, draftUser,
                                draftPassword, draftDaemon, transmissionHeaders = transmissionHeaders)
                        }
                    }
                    if (ui.readOnlyConnectJob !== job || !credentialChanges.isLatest(uiRevision)) {
                        connectWitness?.mark(TypedConnectStageWitness.Phase.SUPERSEDED)
                        return@launch
                    }
                    connectWitness?.mark(TypedConnectStageWitness.Phase.VERIFIED)
                    val config = verified.configuration
                    val roster = if (saveThisLogin) {
                        connectWitness?.mark(TypedConnectStageWitness.Phase.SAVING)
                        profiles.rememberProtocol(verified, credentialTicket, label)
                    } else null
                    connectWitness?.mark(when {
                        roster != null -> TypedConnectStageWitness.Phase.SAVE_ACCEPTED
                        saveThisLogin -> TypedConnectStageWitness.Phase.SAVE_REFUSED
                        else -> TypedConnectStageWitness.Phase.SAVE_NOT_REQUESTED
                    })
                    // A Forget/remember change or newer Connect during IO
                    // owns the UI; a late result cannot resurrect anything.
                    if (ui.readOnlyConnectJob !== job || !credentialChanges.isLatest(uiRevision)) {
                        connectWitness?.mark(TypedConnectStageWitness.Phase.SUPERSEDED)
                        return@launch
                    }
                    val id = verified.read.environment.value
                    if (roster != null) {
                        profiles.publishVerifiedProtocols(roster)
                        transientReadOnlyProfile = null
                        connectWitness?.mark(TypedConnectStageWitness.Phase.SAVED_PUBLISHED)
                    } else {
                        transientReadOnlyProfile = RemoteProtocolCombinedProfiles.transient(
                            config, verified.read,
                            label ?: (RemoteProtocolLabels.kind(kind) + " @ " +
                                (runCatching { java.net.URI(config.credentials.endpoint).host }
                                    .getOrNull() ?: tr("common.remote_client_2", "remote client"))).take(100))
                        connectWitness?.mark(TypedConnectStageWitness.Phase.TRANSIENT_PUBLISHED)
                    }
                    verifiedReadOnlyProfileId = id
                    endpoint = config.credentials.endpoint
                    secret.clear()
                    ui.delugeDaemonHostId = config.delugeDaemonHostId.orEmpty()
                    credentialNotice = when {
                        roster != null -> null
                        saveThisLogin -> tr("main_activity.connected_but_this_login_could_not_be",
                            "Connected, but this login could not be saved. It stays available until you close Chunks.")
                        else -> tr("main_activity.connected_without_remembering_credentials",
                            "Connected without remembering credentials.")
                    }
                    navigation.showClientFromConnections(id)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    connectWitness?.mark(if (cancel is kotlinx.coroutines.TimeoutCancellationException)
                        TypedConnectStageWitness.Phase.TIMEOUT else TypedConnectStageWitness.Phase.CANCELLED)
                    if (cancel is kotlinx.coroutines.TimeoutCancellationException &&
                        ui.readOnlyConnectJob === job) {
                        ui.readOnlyBackendError = tr("main_activity.the_client_did_not_answer_in_time",
                            "The client did not answer in time. Nothing was changed.")
                    } else throw cancel
                } catch (failure: Exception) {
                    connectWitness?.mark(TypedConnectStageWitness.Phase.FAILED)
                    if (ui.readOnlyConnectJob === job) {
                        ui.readOnlyBackendError = RemoteProtocolConnect.explain(failure)
                        if (failure is RemoteProtocolConnect.DaemonChoice) showDaemons(failure.ids)
                    }
                } finally {
                    if (ui.readOnlyConnectJob === job) loading = false
                }
            }
            ui.readOnlyConnectJob = job
        } else {
            connectWitness?.mark(TypedConnectStageWitness.Phase.CALLBACK_REFUSED)
        }
    }

    fun forgetClient(profile: RememberedRemoteProtocolProfiles.Profile) {
        profiles.forgetProtocol(scope, profile)
        if (transientReadOnlyProfile?.id == profile.id) transientReadOnlyProfile = null
        if (verifiedReadOnlyProfileId == profile.id) verifiedReadOnlyProfileId = null
    }

    /** Puts a saved account in the form. Nothing is sent until the person connects. */
    fun selectSavedProfile(profile: RememberedRemoteProfileRoster.Profile) {
        fillForm(profile)
        credentialNotice = tr("main_activity.selected_saved_profile_connect_to_authenticate",
            "Selected saved profile. Connect to authenticate.")
    }

    fun forgetProfile(profile: RememberedRemoteProfileRoster.Profile) {
        if (!loading) {
            ui.addLogin.abandon()
            profiles.forgetRTorrent(scope, profile) {
                if (endpoint == profile.credentials.endpoint && username == profile.credentials.username)
                    secret.clear()
            }
        }
    }

    fun forgetEveryLogin() {
        ui.addLogin.abandon()
        profiles.forgetAll(scope) { cleared ->
            if (cleared) {
                secret.clear()
                credentialNotice = tr("main_activity.every_saved_login_erased_this_sessions_password",
                    "Every saved login erased. This session's password field was cleared.")
            } else credentialNotice = tr("main_activity.could_not_erase_every_saved_login_retry",
                "Could not erase every saved login. Retry before leaving the app.")
        }
    }

    fun forgetEveryLoginKeepingConnection() {
        secret.clear()
        profiles.forgetAll(scope) { cleared ->
            credentialNotice = if (cleared)
                tr("main_activity.every_saved_login_erased_current_connection_remains",
                    "Every saved login erased. Current connection remains active.")
            else tr("main_activity.could_not_erase_every_saved_login", "Could not erase every saved login.")
        }
    }

    /** One write at a time, and only against the live session it was confirmed for. */
    fun beginMutation(remote: RTorrentRemote): Boolean {
        if (server !== remote || loading || stale || !session.mutationGate.tryStart()) return false
        stale = true
        return true
    }

    fun settledMutation(remote: RTorrentRemote) {
        if (server !== remote) return
        session.mutationGate.settled()
        session.requestReadback()
        stale = true
        refresh()
    }

    /** Leaving Connections drops an unused sign-in promise; an untouched or saved form is no longer a draft. */
    fun leftConnections() {
        ui.addLogin.abandon()
        // A form left empty, or as it was filled in from a saved login, isn't a draft that anything has to wait for.
        if (server == null && ((endpoint.isBlank() && secret.isEmpty) || savedProfiles.any {
                it.credentials == RemoteCredentials(endpoint, username, secret.use()) })) connectionDraftEdited = false
    }

    /** A write settled that no refresh of this composition has covered yet. */
    fun owesRead(requested: Long): Boolean = stale && requested > servedReadback[0]
}


/**
 * What keeps the signed-in session honest while the app is composed: the read owed after a write or a
 * recreation, signing in again to the account that is wanted now, and dropping an unused sign-in promise
 * on leaving Connections.
 */
@Composable
internal fun RemoteConnectionEffects(
    connection: RemoteConnectionController,
    session: RemoteSessionOwner,
    profiles: SavedRemoteProfiles,
    ui: ConnectionUiState,
    navigation: AppNavigation,
    addDestination: UniversalAddRouteTarget
) {
    val section = navigation.section
    val server by session.server
    val aliasScope by session.aliasScope
    val savedProfiles by profiles.rTorrent
    val remembered by profiles.remembered
    val rememberLogin by profiles.remembering
    val reconnect = session.reconnect
    val form = connection.form
    LaunchedEffect(section) { if (section != Section.SERVER) connection.leftConnections() }

    // A2611-02: a composition attaching to a retained stale session, or a
    // mutation settled through a disposed composition's refresh (whose
    // coroutine scope is gone), still gets a fresh read. A request already
    // covered by this composition's refresh() is not read twice; one arriving
    // during a read in flight is queued behind it (that read's ticket predates
    // the settle and cannot release the latch).
    // Observed inside the effect so a settle does not recompose the whole shell.
    // Also reads when a view switch was interrupted by recreation.
    val latest by rememberUpdatedState(connection)
    LaunchedEffect(server) {
        if (server == null) return@LaunchedEffect
        var attaching = true
        snapshotFlow { session.readbackRequests.longValue }.collect { requested ->
            val interruptedViewSwitch = attaching && session.currentView.value != session.requestedView.value
            attaching = false
            if (latest.owesRead(requested) || interruptedViewSwitch) latest.refresh()
        }
    }

    val wanted = WantedAccount(addDestination, savedProfiles, remembered)
    RememberedReconnectEffect(reconnect, wanted.login,
        allowed = rememberLogin && !form.signedOut && !form.edited,
        connected = server != null, use = section == Section.ADD_CHOOSE,
        connect = { login ->
            // Another check, such as adding a second client, goes first.
            snapshotFlow { connection.loading }.first { !it }
            // The check that was running may have settled it. A refused login is never sent twice.
            if (session.server.value != null ||
                reconnect.phaseFor(wanted.scope) == RememberedReconnect.Phase.NEEDS_PERSON) return@RememberedReconnectEffect
            connection.connect(login)
            ui.connectJob?.join()
        })
    LaunchedEffect(form.edited) {
        // Someone filling in another client must not find themselves signed in to this one.
        if (form.edited && reconnect.phase == RememberedReconnect.Phase.CONNECTING) ui.connectJob?.cancel()
    }
    RevalidateForAdd(section == Section.ADD_CHOOSE && addDestination == UniversalAddRouteTarget.RTorrent(aliasScope), server,
        stale = { session.stale.value }, observedAt = { session.transfersObservedAt.value },
        loading = { connection.loading }, refused = { ui.loginRefusedError != null }, refresh = { latest.refresh() })
}

@Composable
internal fun rememberRemoteConnection(
    profiles: SavedRemoteProfiles,
    credentialChanges: RemoteCredentialActionQueue,
    session: RemoteSessionOwner,
    ui: ConnectionUiState,
    navigation: AppNavigation,
    add: AddWorkflow,
    view: RemoteListViewState
): RemoteConnectionController {
    val scope = rememberCoroutineScope()
    val form = rememberConnectionForm(profiles)
    return remember(profiles, session, ui, form, navigation, add, view) {
        RemoteConnectionController(form, session, profiles, credentialChanges, ui, navigation, add, view, scope)
    }
}
