package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferCatalog
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.model.CollectionMembershipFilter
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.model.ManualCollectionPager
import io.github.gamesbyian.chunks.model.TransferFilter
import io.github.gamesbyian.chunks.model.TransferOrder
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.PublicTrackerHandoff
import io.github.gamesbyian.chunks.engine.FinishInOrderRunner
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.organize.Classifier
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteReadAuthEvidence
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.ScopedTransmissionHeaders
import io.github.gamesbyian.chunks.rpc.RemoteSmartConnect
import io.github.gamesbyian.chunks.rpc.verifiedSavedProfileMainInventory
import io.github.gamesbyian.chunks.rpc.RemoteProviderCatalog
import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteQueueActivityContext
import io.github.gamesbyian.chunks.snapshots.SnapshotInventoryExportScreen
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities
import io.github.gamesbyian.chunks.snapshots.SnapshotSettingsCapture
import io.github.gamesbyian.chunks.snapshots.SnapshotRemotePriorityComparison
import io.github.gamesbyian.chunks.snapshots.AndroidSnapshotRestoreJournalStore
import io.github.gamesbyian.chunks.snapshots.SnapshotRemoteDefinitionRestore
import io.github.gamesbyian.chunks.snapshots.SnapshotRemoteBatchStoppedRestore
import io.github.gamesbyian.chunks.snapshots.SnapshotRemotePriorityApply
import io.github.gamesbyian.chunks.snapshots.applyRemoteSnapshotAlias
import io.github.gamesbyian.chunks.snapshots.SnapshotDocumentInspectScreen
import io.github.gamesbyian.chunks.snapshots.SnapshotRestorePreviewPanel
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreTarget
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.LocalTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

// A2611-02: the connection form and the classic rTorrent screens, moved unchanged out of MainActivity.kt.
/** One Options action may open settings only for the client it identified at the tap. */
internal sealed interface NativeClientSettingsTarget {
    data class Protocol(val profileId: String) : NativeClientSettingsTarget
    data class RTorrent(val remote: RTorrentRemote) : NativeClientSettingsTarget
    /** One saved connection chosen by its immutable ID: its settings open only if it is the verified connection. */
    data class Saved(val profileId: String) : NativeClientSettingsTarget

    companion object {
        fun capture(protocolId: String?, remote: RTorrentRemote?, verified: Boolean): NativeClientSettingsTarget? =
            protocolId?.let(::Protocol) ?: remote?.takeIf {
                verified && it.readAuthenticationEvidence() == RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED
            }?.let(::RTorrent)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ConnectionScreen(
    endpoint: String, username: String, secret: SecretDraft, error: String?, loading: Boolean,
    rpcPath: String = "", onRpcPath: (String) -> Unit = {},
    diagnostics: ConnectionDiagnostics = ConnectionDiagnostics(),
    onCancelConnect: () -> Unit = {},
    rememberLogin: Boolean, savedLoginPresent: Boolean,
    savedProfiles: List<RememberedRemoteProfileRoster.Profile>, credentialNotice: String?,
    onRememberLogin: (Boolean) -> Unit, onForgetLogin: () -> Unit,
    onSelectProfile: (RememberedRemoteProfileRoster.Profile) -> Unit,
    /** Optional canonical browser deep link; login selection remains explicit. */
    onOpenProfileTransfers: ((RememberedRemoteProfileRoster.Profile) -> Unit)? = null,
    onRenameProfile: suspend (RememberedRemoteProfileRoster.Profile, String) -> Boolean,
    onForgetProfile: (RememberedRemoteProfileRoster.Profile) -> Unit,
    onLocalZipReview: () -> Unit,
    onInspectSnapshot: () -> Unit,
    onLocalEngine: () -> Unit,
    onCreateTorrent: () -> Unit = {},
    onEndpoint: (String) -> Unit, onUsername: (String) -> Unit,
    onSecret: () -> Unit = {}, onConnect: () -> Unit,
    addLogin: SavedAddProfileReconnect? = null,
    connectedSessionName: String? = null,
    connectedProfileId: String? = null,
    connectedSessionVerified: Boolean = true,
    connectedVersion: String = "",
    remoteForDefaultFolder: RTorrentRemote? = null,
    savedDefaultFolder: String? = null,
    onSaveDefaultFolder: (String?) -> Boolean = { false },
    connectedRequestedView: String = "main",
    onSelectConnectedView: (String) -> Unit = {},
    onLoadConnectedView: () -> Unit = {},
    onConnectedSeedingRules: () -> Unit = {},
    onViewConnectedTransfers: () -> Unit = {},
    onDisconnectCurrent: () -> Unit = {},
    connectionName: String = "",
    onConnectionName: (String) -> Unit = {},
    onAddConnection: () -> Unit = {},
    /** Optional, existing-form expansion. Only the caller can enable and implement it. */
    enableAdditionalProtocols: Boolean = false,
    chosenBackend: RemoteBackendKind = RemoteBackendKind.RTORRENT,
    onChosenBackend: (RemoteBackendKind) -> Unit = {},
    delugeDaemonHostId: String = "",
    onDelugeDaemonHostId: (String) -> Unit = {},
    onConnectReadOnlyBackend: ((List<String>) -> Unit) -> Unit = {},
    onConnectTransmission: ((ScopedTransmissionHeaders?) -> Unit)? = null,
    readOnlyBackendError: String? = null,
    readOnlySavedProfiles: List<RememberedRemoteProtocolProfiles.Profile> = emptyList(),
    connectedTransientProtocolProfile: CombinedReadOnlyProtocolProfile? = null,
    readOnlyConnectedProfileId: String? = null,
    onViewReadOnlyProfile: (RememberedRemoteProtocolProfiles.Profile, BiglyAccount.Panel) -> Unit = { _, _ -> },
    onRenameReadOnlyProfile: suspend (RememberedRemoteProtocolProfiles.Profile, String) -> Boolean = { _, _ -> false },
    onForgetReadOnlyProfile: (RememberedRemoteProtocolProfiles.Profile) -> Unit = {},
    /** Sign-ins from a recovery file were saved; read the saved lists again. */
    onRestoredConnections: suspend () -> Unit = {},
    /** One-shot request from Options search: open the connected client's settings directly. */
    setupImport: SetupImportReview? = null,
    /** Checks one sign-in of a settings file and saves it beside the other connections. */
    setupSignIn: SetupSignIn? = null,
    savedClients: List<SavedClientName> = emptyList(),
    openClientSettings: NativeClientSettingsTarget? = null,
    onClientSettingsOpened: () -> Unit = {},
    /** Back to the screen that asked for one client's settings, which never showed this list. */
    onLeaveClientSettings: () -> Unit = {}
) {
    // Submitting the form closes the keyboard, as forms conventionally do,
    // so the next screen's persistent footer is not waiting on an IME hide.
    val connectKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val connectFocus = androidx.compose.ui.platform.LocalFocusManager.current
    val validName = connectionName.isBlank() ||
        RememberedRemoteProfileRoster.validFriendlyName(connectionName)
    val isRTorrentForm = !enableAdditionalProtocols || chosenBackend == RemoteBackendKind.RTORRENT
    val needsDaemonId = !isRTorrentForm && chosenBackend == RemoteBackendKind.DELUGE
    // A blank Deluge daemon ID is allowed: Connect adopts the Web UI's daemon
    // only when exactly one is registered, and otherwise asks for the ID.
    val canSubmitConnection = endpoint.isNotBlank() && (isRTorrentForm || !secret.isEmpty) &&
        (isRTorrentForm || chosenBackend != RemoteBackendKind.BIGLYBT || username.isNotBlank())
    val daemonChoices = remember(chosenBackend, endpoint, secret.typed, secret.saved, delugeDaemonHostId,
        io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision,
        io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision) {
        mutableStateOf(emptyList<String>())
    }
    var editingTransmissionProxy by remember { mutableStateOf<RememberedRemoteProtocolProfiles.Profile?>(null) }
    val exactTransmissionEndpoint = if (chosenBackend == RemoteBackendKind.TRANSMISSION)
        RemoteProtocolConnect.normalizeEndpoint(chosenBackend, endpoint) else ""
    var transmissionHeaders by remember(endpoint, username, chosenBackend, editingTransmissionProxy) {
        val saved = editingTransmissionProxy?.credentials?.takeIf {
            it.endpoint == exactTransmissionEndpoint && it.username == username
        }
        mutableStateOf(saved?.transmissionHeaders)
    }
    val submitConnect: () -> Unit = {
        connectKeyboard?.hide()
        connectFocus.clearFocus()
        if (!loading && validName && connectedSessionName == null && canSubmitConnection) {
            daemonChoices.value = emptyList()
            if (isRTorrentForm) onConnect()
            else if (chosenBackend == RemoteBackendKind.TRANSMISSION && onConnectTransmission != null)
                onConnectTransmission(transmissionHeaders)
            else onConnectReadOnlyBackend { ids ->
                if (needsDaemonId) daemonChoices.value = ids
            }
        }
    }
    val setupContext = LocalContext.current
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { SetupCompletion.load(setupContext) } }
    var pendingForget by remember { mutableStateOf<String?>(null) }
    var tool by rememberSaveable { mutableStateOf<ConnectionTool?>(null) }
    var editingRemoteDefault by remember(remoteForDefaultFolder) { mutableStateOf(false) }
    var remoteDefaultNotice by remember(remoteForDefaultFolder) { mutableStateOf<String?>(null) }
    if (editingRemoteDefault && remoteForDefaultFolder != null) {
        RemoteFolderPicker(
            remote = remoteForDefaultFolder,
            connectionName = connectedSessionName ?: "rTorrent",
            initialFolder = savedDefaultFolder,
            onChoose = { selected ->
                if (onSaveDefaultFolder(selected)) {
                    editingRemoteDefault = false
                    remoteDefaultNotice = tr("remote_screens.default_download_folder_saved_for_this_remote",
                        "Default download folder saved for this remote client.")
                } else remoteDefaultNotice = tr("remote_screens.could_not_save_the_remote_clients_default",
                    "Could not save the remote client's default folder.")
            },
            onDismiss = { editingRemoteDefault = false },
            savedDefaultMode = true
        )
    }
    var renameProfileId by remember { mutableStateOf<String?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var renameBusy by remember { mutableStateOf(false) }
    var renameNotice by remember { mutableStateOf<String?>(null) }
    val renameScope = rememberCoroutineScope()
    var accountQuery by remember { mutableStateOf("") }
    val connectionList = rememberLazyListState()
    val loginRequested = addLogin?.awaitingAuthentication == true
    var showNewConnectionForm by rememberSaveable { mutableStateOf(loginRequested) }
    LaunchedEffect(loginRequested) { if (loginRequested) showNewConnectionForm = true }
    var addingNewConnection by rememberSaveable { mutableStateOf(false) }
    var offerFileAccessFor by rememberSaveable { mutableStateOf<String?>(null) }
    var setupFileAccessOpen by rememberSaveable(offerFileAccessFor) { mutableStateOf(false) }
    var managedProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    val activeCardId = connectedProfileId ?: "transient-verified-session"
    val managingConnected = managedProfileId == activeCardId && connectedSessionName != null
    val rosterVisible = managedProfileId == null && !showNewConnectionForm && tool == null
    // The one open subject of the client being managed.
    var openSection by rememberSaveable(managedProfileId) { mutableStateOf<String?>(null) }
    val toggleSection: (String) -> Unit = { openSection = if (openSection == it) null else it }
    val openNewConnection = {
        editingTransmissionProxy = null
        transmissionHeaders = null
        onAddConnection()
        addingNewConnection = true
        offerFileAccessFor = null
        managedProfileId = null
        tool = null
        showNewConnectionForm = true
    }
    // Only a prefilled, unsaved form: the person signs in and connects themselves.
    val prefillForm: (PortableSetup.Entry, PortableSignIn?) -> Unit = { entry, signIn ->
        openNewConnection()
        onChosenBackend(entry.client)
        onEndpoint(entry.address)
        onConnectionName(entry.label)
        signIn?.username?.let(onUsername)
        signIn?.secret?.let(secret::useSupplied)
    }
    fun returnToRoster() {
        editingTransmissionProxy = null
        transmissionHeaders = null
        tool = null
        addLogin?.abandon()
        managedProfileId = null
        showNewConnectionForm = false
        addingNewConnection = false
        pendingForget = null
    }
    var openedDirectly by rememberSaveable { mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler(!rosterVisible) {
        val direct = managedProfileId != null && managedProfileId == openedDirectly
        returnToRoster()
        if (direct) onLeaveClientSettings()
    }
    LaunchedEffect(rosterVisible) { if (rosterVisible) openedDirectly = null }
    if (showNewConnectionForm && needsDaemonId && !loading && daemonChoices.value.isNotEmpty()) {
        DelugeDaemonChoice(daemonChoices.value, { daemonChoices.value = emptyList() }) { selected ->
            if (selected in daemonChoices.value) {
                daemonChoices.value = emptyList()
                onDelugeDaemonHostId(selected)
            }
        }
    }
    LaunchedEffect(connectedSessionName, readOnlyConnectedProfileId) {
        if (!loginRequested && (connectedSessionName != null || readOnlyConnectedProfileId != null)) {
            if (addingNewConnection && connectedSessionName != null && connectedSessionVerified)
                offerFileAccessFor = connectedProfileId
            addingNewConnection = false
            showNewConnectionForm = false
            editingTransmissionProxy = null
            transmissionHeaders = null
        }
    }
    LaunchedEffect(showNewConnectionForm, managedProfileId, tool) { connectionList.scrollToItem(0) }
    // Only a verified connected client has readable settings; otherwise the roster is shown as before.
    // Navigation only: no read or write is sent until the settings section itself loads.
    val transientProtocol = connectedTransientProtocolProfile?.takeIf { profile ->
        profile.id == readOnlyConnectedProfileId && readOnlySavedProfiles.none { it.id == profile.id }
    }
    val managedProtocolIds = readOnlySavedProfiles.map { it.id } + listOfNotNull(transientProtocol?.id)
    var settingsOpenFor by remember { mutableStateOf<NativeClientSettingsTarget?>(null) }
    LaunchedEffect(readOnlyConnectedProfileId, managedProtocolIds, managedProfileId, activeCardId,
        connectedSessionName, savedProfiles) {
        val managed = managedProfileId
        if (managed == null) {
            settingsOpenFor = null
            return@LaunchedEffect
        }
        val target = (settingsOpenFor as? NativeClientSettingsTarget.Protocol)?.profileId
        val currentConnection = managed == activeCardId && connectedSessionName != null
        val savedConnection = savedProfiles.count { it.id == managed } == 1
        val typedConnection = managedProtocolIds.count { it == managed } == 1
        if ((!currentConnection && !savedConnection && !typedConnection) ||
            (target == managed && target != readOnlyConnectedProfileId)) {
            managedProfileId = null
            settingsOpenFor = null
        }
    }
    LaunchedEffect(openClientSettings) {
        val request = openClientSettings ?: return@LaunchedEffect
        val target = when (request) {
            is NativeClientSettingsTarget.Protocol -> readOnlyConnectedProfileId?.takeIf { id ->
                id == request.profileId && managedProtocolIds.count { it == id } == 1
            }
            is NativeClientSettingsTarget.RTorrent -> activeCardId.takeIf {
                readOnlyConnectedProfileId == null && connectedSessionName != null &&
                    connectedSessionVerified && remoteForDefaultFolder === request.remote &&
                    request.remote.readAuthenticationEvidence() == RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED
            }
            is NativeClientSettingsTarget.Saved -> request.profileId.takeIf { id ->
                managedProtocolIds.count { it == id } + savedProfiles.count { it.id == id } == 1
            }
        }
        if (target != null) {
            showNewConnectionForm = false
            tool = null
            pendingForget = null
            managedProfileId = target
            openedDirectly = target
            // A disconnected typed account opens only its gated manual reconnect prompt.
            // A Saved request never stands in for a verified Protocol connection.
            settingsOpenFor = when (request) {
                is NativeClientSettingsTarget.Saved -> when {
                    readOnlyConnectedProfileId == target -> NativeClientSettingsTarget.Protocol(target)
                    target in managedProtocolIds -> request
                    readOnlyConnectedProfileId == null && activeCardId == target && connectedSessionName != null &&
                        connectedSessionVerified && remoteForDefaultFolder?.readAuthenticationEvidence() ==
                        RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED ->
                        remoteForDefaultFolder?.let { NativeClientSettingsTarget.RTorrent(it) }
                    else -> null
                }
                else -> request
            }
        }
        onClientSettingsOpened()
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = connectionList,
        // No room above the first entry: the list would show there, past the pinned Add button.
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (rosterVisible) tr("common.connections", "Connections") else if (showNewConnectionForm) tr("remote_screens.connect_client", "Connect client") else tool?.title ?: tr("common.client_settings",
                    "Client settings"),
                    style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (!rosterVisible) OutlinedButton(onClick = ::returnToRoster, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.connections",
                    "Connections")) }
            }
        }
        if (rosterVisible) {
            if (savedProfiles.isEmpty() && readOnlySavedProfiles.isEmpty() &&
                readOnlyConnectedProfileId == null && connectedSessionName == null) item {
                    Card(colors = CardDefaults.cardColors(containerColor = Lilac)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("common.connect_to_a_remote_client", "Connect to a remote client"), modifier = Modifier.semantics { heading() },
                                style = MaterialTheme.typography.titleMedium,
                                color = ChunksColors.Background)
                            Text(tr("remote_screens.manage_torrents_in_a_remote_client_on",
                                "Manage torrents in a remote client on another computer."), color = ChunksColors.Background)
                            Button(onClick = openNewConnection, enabled = !loading,
                                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                    ChunksColors.Background, ChunksColors.Text),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(ChunksSemantics.CONNECTION_ADD)) {
                                Text(tr("remote_screens.add_connection", "+ Add connection"))
                            }
                        }
                    }
            } else stickyHeader(key = "add-connection") {
                Surface(color = ChunksColors.Background) {
                Button(onClick = openNewConnection, enabled = !loading,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).heightIn(min = 48.dp)
                        .testTag(ChunksSemantics.CONNECTION_ADD)) {
                    Text(tr("remote_screens.add_connection", "+ Add connection"))
                }
                }
            }
            if (enableAdditionalProtocols) item(key = "lan-client-discovery") {
                LanClientDiscoveryEntry(!loading, readOnlySavedProfiles, openNewConnection) { candidate ->
                    openNewConnection()
                    onChosenBackend(candidate.kind)
                    onEndpoint(candidate.endpoint.toString())
                    onConnectionName(candidate.name)
                }
            }
            val setupProfile = savedProfiles.singleOrNull { profile ->
                profile.id == offerFileAccessFor && profile.id == connectedProfileId && connectedSessionVerified &&
                    SeedboxFileAccess.provider(profile.credentials.endpoint)?.id in SeedboxFileAccess.autoHttpsProviders
            }
            if (setupProfile != null) item(key = "new-connection-file-access") {
                FileAccessSection(setupProfile.id, setupFileAccessOpen, { setupFileAccessOpen = !setupFileAccessOpen })
            }
            val roster = unifiedConnectionRoster(savedProfiles, connectedProfileId, connectedSessionName, connectedSessionVerified,
                attentionProfileId = savedProfiles.firstOrNull { error != null &&
                    it.credentials.endpoint == endpoint && it.credentials.username == username }?.id)
            val visible = roster.filter { matchesAccountSearch(accountQuery, it.name, "rTorrent", it.id) }
            val protocols = readOnlySavedProfiles.filter {
                matchesAccountSearch(accountQuery, it.label, RemoteProtocolLabels.kind(it.backend), it.id)
            }
            val total = roster.size + readOnlySavedProfiles.size
            if (total > 1 || accountQuery.isNotEmpty()) item(key = "find-account") {
                Column {
                    ClearableTransferSearchField(accountQuery, { accountQuery = it.take(120) },
                        tr("remote_screens.find_name_client_or_account", "Find name, client or account"), semanticTag = "connections.find")
                    if (accountQuery.isNotBlank()) {
                        val shown = visible.size + protocols.size
                        Text(if (shown == 0) tr("remote_screens.no_matching_connections", "No matching connections.") else tr("remote_screens.showing_of_connections",
                            "Showing {shown} of {total} connections",
                            shown, total),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (total > 0) item(key = "torrent-clients") { ConnectionHeading(tr("remote_screens.torrent_clients", "Torrent clients")) }
            items(visible, key = { it.id }) { entry ->
                ConnectionRosterCard(entry, loading = loading,
                    onPrimary = {
                        if (entry.connected) onViewConnectedTransfers()
                        else entry.profile?.let { profile ->
                            // Retire any different verified UI session before preparing this exact login.
                            onAddConnection()
                            onSelectProfile(profile)
                            showNewConnectionForm = true
                        }
                    },
                    onSettings = { managedProfileId = entry.id })
            }
            items(protocols, key = { "readonly-profile-" + it.id }) { profile ->
                val verified = readOnlyConnectedProfileId == profile.id
                ConnectionCard(profile.label, listOfNotNull(RemoteProtocolLabels.kind(profile.backend),
                        protocolAccountReference(profile.id)?.let { tr("common.account", "Account {value}", it) }).joinToString(" · "),
                    status = if (verified) tr("remote_screens.recently_verified", "Recently verified") else tr("common.not_connected", "Not connected"),
                    tone = if (verified) ChunksTone.COMPLETE else ChunksTone.INACTIVE) { cell ->
                    Button(onClick = { onViewReadOnlyProfile(profile, BiglyAccount.Panel.INVENTORY) },
                        enabled = !loading, contentPadding = CompactButtonPadding, modifier = cell
                            .testTag("protocol-profile-view-" + profile.id)
                            .semantics { contentDescription = tr("remote_screens.view_transfers_on",
                                "View transfers on {profileLabel}",
                                profile.label) }) {
                        GlyphLabel(R.drawable.chunks_glyph_transfers, tr("common.transfers", "Transfers"))
                    }
                    OutlinedButton(onClick = { managedProfileId = profile.id }, contentPadding = CompactButtonPadding,
                        modifier = cell.testTag("protocol-profile-manage-" + profile.id)
                            .semantics { contentDescription = tr("remote_screens.settings_for",
                                "Settings for {profileLabel}",
                                profile.label) }) {
                        GlyphLabel(R.drawable.chunks_glyph_settings, tr("common.settings", "Settings"))
                    }
                }
            }
            if (error != null) item { Notice(tr("remote_screens.connection_needs_attention", "Connection needs attention"), error) }
        }
        if (managingConnected) item {
            SettingsCard(raised = true) {
                    Text((if (connectedSessionVerified) tr("remote_screens.connected", "Connected · ") else tr("remote_screens.connection_unverified",
                        "Connection unverified · ")) + connectedSessionName,
                        style = MaterialTheme.typography.titleMedium)
                    if (!connectedSessionVerified) Text(tr("remote_screens.last_connection_is_unverified_inventory_may_be",
                        "Last connection is unverified. Inventory may be out of date."),
                        style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onViewConnectedTransfers,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                .semantics { contentDescription = tr("remote_screens.view_transfers_on_current_verified_remote_client",
                                    "View transfers on current verified remote client") }) {
                            Text(tr("remote_screens.view_transfers", "View transfers"))
                        }
                        OutlinedButton(onClick = { onDisconnectCurrent(); managedProfileId = null }, enabled = !loading,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Text(tr("remote_screens.disconnect", "Disconnect"))
                        }
                    }
            }
        }
        if (managedProfileId != null &&
            (savedProfiles.isNotEmpty() || readOnlySavedProfiles.isNotEmpty())) {
            /* Secondary profile settings, available independently of remembered-login preference. */
            items(savedProfiles.filter { it.id == managedProfileId }, key = { "manage-profile-" + it.id }) { profile ->
                SettingsCard {
                    Text(if (managingConnected) tr("remote_screens.connection_and_login", "Connection and login") else profile.label, style = MaterialTheme.typography.titleMedium)
                    protocolAccountReference(profile.id)?.let { Text(tr("common.account_4", "Account · {value}", it), style = MaterialTheme.typography.bodySmall) }
                    Text(profile.address, style = MaterialTheme.typography.bodySmall)
                    if (pendingForget != profile.id) ConnectionOriginCopy(profile.id, profile.credentials.endpoint) {
                        managedProfileId == profile.id && pendingForget != profile.id && !showNewConnectionForm &&
                            savedProfiles.any { it.id == profile.id && it.credentials.endpoint == profile.credentials.endpoint }
                    }
                    if (!managingConnected) Text(tr("remote_screens.not_connected_connect_to_change_settings_on",
                        "Not connected. Connect to change settings on the client itself."),
                        style = MaterialTheme.typography.bodySmall)
                    val confirmSensitive = rememberSensitiveActionGate(
                        io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope.fromAccount(profile.credentials.endpoint, profile.credentials.username))
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(onClick = { confirmSensitive(tr("remote_screens.change_this_saved_login", "Change this saved login")) {
                            onAddConnection()
                            onSelectProfile(profile)
                            managedProfileId = null
                            showNewConnectionForm = true
                        } }, enabled = !loading, modifier = place) {
                            Text(tr("remote_screens.edit_connection_login", "Edit connection / login"))
                        }
                        if (!managingConnected && onOpenProfileTransfers != null) OutlinedButton(
                            onClick = { onOpenProfileTransfers(profile) }, enabled = !loading,
                            modifier = place) {
                            Text(tr("remote_screens.view_available_inventory_read_only", "View available inventory (read only)"))
                        }
                        if (pendingForget != profile.id) {
                            OutlinedButton(onClick = {
                                renameProfileId = profile.id
                                renameDraft = profile.label
                                renameNotice = null
                                pendingForget = null
                            }, enabled = !loading && !renameBusy, modifier = place.semantics {
                                contentDescription = tr("remote_screens.rename_saved_on",
                                    "Rename saved {profileLabel} on {address}",
                                    profile.label, profile.address)
                            }) { GlyphLabel(R.drawable.chunks_glyph_rename, tr("common.rename", "Rename")) }
                            OutlinedButton(onClick = {
                                pendingForget = profile.id
                                renameProfileId = null
                            }, enabled = !loading && !renameBusy, modifier = place.semantics {
                                contentDescription = tr("remote_screens.forget_saved_on",
                                    "Forget saved {profileLabel} on {address}",
                                    profile.label, profile.address)
                            }) { Text(tr("remote_screens.forget", "Forget {profileLabel}", profile.label)) }
                        }
                    }
                    if (pendingForget == profile.id) {
                        Text(tr("remote_screens.forget_saved_credentials_for_this_account_torrents",
                            "Forget saved credentials for this account? Torrents are unchanged."),
                            style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { confirmSensitive(tr("remote_screens.forget_this_saved_login",
                                "Forget this saved login")) {
                                pendingForget = null
                                onForgetProfile(profile)
                            } }, enabled = !loading, modifier = Modifier.weight(1f)
                                .heightIn(min = 48.dp)) { Text(tr("remote_screens.forget_profile", "Forget profile")) }
                            OutlinedButton(onClick = { pendingForget = null },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text(tr("common.cancel", "Cancel"))
                            }
                        }
                    }
                    if (renameProfileId == profile.id) {
                        OutlinedTextField(
                            value = renameDraft, onValueChange = { renameDraft = it },
                            label = { Text(tr("remote_screens.friendly_name_for_this_connection", "Friendly name for this connection")) },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        Text(tr("remote_screens.only_the_name_shown_in_chunks_changes",
                            "Only the name shown in Chunks changes. The remote client, login, torrents and files stay unchanged."),
                            style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                if (!renameBusy) {
                                    renameBusy = true
                                    val targetName = renameDraft
                                    renameScope.launch {
                                        val ok = try { onRenameProfile(profile, targetName) }
                                            catch (_: Exception) { false }
                                        renameNotice = if (ok) tr("remote_screens.friendly_name_saved", "Friendly name saved.") else
                                            tr("remote_screens.could_not_save_this_name_existing_profile",
                                                "Could not save this name. Existing profile preserved.")
                                        if (ok) renameProfileId = null
                                        renameBusy = false
                                    }
                                }
                            }, enabled = !loading && !renameBusy &&
                                RememberedRemoteProfileRoster.validFriendlyName(renameDraft),
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text(if (renameBusy) tr("common.saving", "Saving…") else tr("common.save_name", "Save name"))
                            }
                            OutlinedButton(onClick = { renameProfileId = null },
                                enabled = !renameBusy,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text(tr("common.cancel", "Cancel"))
                            }
                        }
                    }
                }
            }
        }
        if (managingConnected && remoteForDefaultFolder != null) item(key = "manage-on-client") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (connectedSessionVerified && connectedSessionName != null)
                    RTorrentBandwidthSettingsEntry(connectedSessionName, connectedProfileId, remoteForDefaultFolder,
                        initiallyOpen = (settingsOpenFor as? NativeClientSettingsTarget.RTorrent)?.remote === remoteForDefaultFolder)
                ClientSettingsSection(tr("remote_screens.download_folder", "Download folder"), savedDefaultFolder ?: tr("remote_screens.rtorrent_default_folder",
                    "rTorrent default folder"), openSection == "folder",
                    { toggleSection("folder") }) {
                    OutlinedButton(onClick = {
                        editingRemoteDefault = true
                        remoteDefaultNotice = null
                    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        GlyphLabel(R.drawable.chunks_glyph_folder, tr("remote_screens.choose_default_download_folder",
                            "Choose default download folder"))
                    }
                    if (savedDefaultFolder != null) TextButton(onClick = {
                        remoteDefaultNotice = if (onSaveDefaultFolder(null)) tr("remote_screens.this_remote_client_will_use_its_rtorrent",
                            "This remote client will use its rTorrent default again.")
                            else tr("remote_screens.could_not_clear_the_saved_default_folder", "Could not clear the saved default folder.")
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("remote_screens.use_rtorrent_default", "Use rTorrent default")) }
                    remoteDefaultNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        items(savedProfiles.filter { it.id == managedProfileId }, key = { "manage-more-" + it.id }) { profile ->
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FileAccessSection(profile.id, openSection == "files", { toggleSection("files") })
                ClientAutomationSections(profile.id, openSection, toggleSection)
                if (pendingForget != profile.id && !loading) ClientWakeSection(profile.id, profile.credentials.endpoint,
                    openSection == "wake", { toggleSection("wake") }, connect = {
                        if (managingConnected) onViewConnectedTransfers()
                        else {
                            onSelectProfile(profile)
                            managedProfileId = null
                            showNewConnectionForm = true
                        }
                    })
                SettingsCard {
                    // Saved profile colour belongs with the exact connection, not
                    // in the Transfers catalog. The immutable profile ID is authority.
                    EnvironmentColourPreference(
                        id = io.github.gamesbyian.chunks.model.EnvironmentId(profile.id),
                        label = profile.label,
                        accessibilityLabel = tr("remote_screens.on", "{profileLabel} on {address}", profile.label, profile.address))
                }
            }
        }
        if (managingConnected) item(key = "manage-client-tools") {
            ClientSettingsSection(tr("remote_screens.client_tools", "Client tools"), tr("remote_screens.server_status_other_views_and_seeding_rules",
                "Server status, other views and seeding rules"), openSection == "tools",
                { toggleSection("tools") }) {
                if (connectedSessionVerified && connectedProfileId != null)
                    ServerToolsEntry(connectedProfileId, connectedSessionName.orEmpty())
                Text(tr("remote_screens.rtorrent_selected_view",
                    "rTorrent {connectedVersion} · selected view {connectedRequestedView}",
                    connectedVersion, connectedRequestedView),
                    style = MaterialTheme.typography.bodySmall)
                Text(tr("remote_screens.a_filtered_rtorrent_view_is_not_proof",
                    "A filtered rTorrent view is not proof of a complete account inventory."),
                    style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("main", "default", "started", "stopped").forEach { view ->
                        FilterChip(selected = connectedRequestedView == view,
                            onClick = { onSelectConnectedView(view) }, label = { Text(view) },
                            modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = onLoadConnectedView, enabled = !loading, modifier = place) {
                        Text(if (loading) tr("common.refreshing", "Refreshing…") else tr("remote_screens.load_view", "Load view"))
                    }
                    OutlinedButton(onClick = onConnectedSeedingRules, modifier = place) { Text(tr("common.seeding_rules_2", "Seeding rules")) }
                }
            }
        }
        if (transientProtocol != null && managedProfileId == transientProtocol.id) {
            item(key = "manage-transient-protocol-${transientProtocol.id}") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(transientProtocol.label, style = MaterialTheme.typography.titleMedium)
                    Text(tr("remote_screens.connected_without_saving_this_login", "Connected without saving this login."), style = MaterialTheme.typography.bodySmall)
                    ServerToolsEntry(transientProtocol.id, transientProtocol.label)
                    ProtocolBandwidthSettingsEntry(transientProtocol,
                        initiallyOpen = (settingsOpenFor as? NativeClientSettingsTarget.Protocol)?.profileId == transientProtocol.id)
                }
            }
        }
        if (managedProfileId != null) {
            items(readOnlySavedProfiles.filter { it.id == managedProfileId },
                key = { "manage-readonly-profile-" + it.id }) { profile ->
                val inventoryOnly = profile.backend == RemoteBackendKind.BIGLYBT
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsCard {
                    Text(profile.label, style = MaterialTheme.typography.titleMedium)
                    protocolAccountReference(profile.id)?.let { Text(tr("common.account_4", "Account · {value}", it), style = MaterialTheme.typography.bodySmall) }
                    if (pendingForget != profile.id) ConnectionOriginCopy(profile.id, profile.credentials.endpoint) {
                        managedProfileId == profile.id && pendingForget != profile.id && !showNewConnectionForm &&
                            readOnlySavedProfiles.any { it.id == profile.id && it.credentials.endpoint == profile.credentials.endpoint }
                    }
                    AboutToggle(RemoteProtocolLabels.kind(profile.backend), openSection == "about") { toggleSection("about") }
                    if (openSection == "about") Text(if (profile.backend == RemoteBackendKind.ARIA2)
                        tr("remote_screens.add_a_paused_v1_torrent_in_the",
                            "Add a paused v1 .torrent in the default folder or a folder you enter. Details offers eligible Start, " +
                            "Stop, file choices, limits and removal while keeping files. Client settings include defaults for new " +
                            "transfers.")
                        else if (inventoryOnly) tr("remote_screens.read_inventory_to_review_queue_order_and",
                            "Read inventory to review queue order and limits. Open Transfers for eligible actions or enable stopped " +
                            "Add for a public v1 .torrent.")
                        else tr("remote_screens.open_a_transfers_details_to_start_stop",
                            "Open a transfer's Details to start, stop, recheck, set file priorities or remove it on this client."),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { onViewReadOnlyProfile(profile, BiglyAccount.Panel.INVENTORY) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(if (profile.backend == RemoteBackendKind.BIGLYBT) tr("common.read_inventory", "Read inventory") else tr("remote_screens.view_transfers",
                            "View transfers"))
                    }
                    if (profile.backend == RemoteBackendKind.TRANSMISSION && onConnectTransmission != null && pendingForget != profile.id) {
                        OutlinedButton(onClick = {
                            openNewConnection()
                            onChosenBackend(RemoteBackendKind.TRANSMISSION)
                            onEndpoint(profile.credentials.endpoint)
                            onUsername(profile.credentials.username)
                            onConnectionName(profile.label)
                            secret.useSaved(profile.credentials.password)
                            editingTransmissionProxy = profile
                        }, enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("transmission_proxy_sign_in.edit", "Edit proxy sign-in headers"))
                        }
                    }
                    if (pendingForget == profile.id) {
                        Text(tr("remote_screens.forget_this_connections_saved_login_torrents_are",
                            "Forget this connection's saved login? Torrents are unchanged."),
                            style = MaterialTheme.typography.bodySmall)
                        val confirmSensitive = rememberSensitiveActionGate(
                            CombinedReadOnlyProtocolAdmission.accountPrivacyScope(profile.backend, profile.id))
                        ResponsiveActionGroup(maxColumns = 2) { cell ->
                            OutlinedButton(onClick = { confirmSensitive(tr("remote_screens.forget_this_saved_login",
                                "Forget this saved login")) {
                                pendingForget = null
                                managedProfileId = null
                                onForgetReadOnlyProfile(profile)
                            } }, enabled = !loading, modifier = cell.heightIn(min = 48.dp)) {
                                Text(tr("remote_screens.forget_connection", "Forget connection"))
                            }
                            OutlinedButton(onClick = { pendingForget = null },
                                modifier = cell.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                        }
                    } else {
                        ResponsiveActionGroup(maxColumns = 2) { cell ->
                            OutlinedButton(onClick = {
                                renameProfileId = profile.id
                                renameDraft = profile.label
                                renameNotice = null
                            }, enabled = !loading && !renameBusy,
                                modifier = cell.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_rename, tr("common.rename",
                                    "Rename")) }
                            OutlinedButton(onClick = { pendingForget = profile.id },
                                enabled = !loading && !renameBusy,
                                modifier = cell.heightIn(min = 48.dp)) { Text(tr("common.forget", "Forget")) }
                        }
                    }
                    if (renameProfileId == profile.id) {
                        OutlinedTextField(value = renameDraft, onValueChange = { renameDraft = it },
                            label = { Text(tr("remote_screens.connection_name", "Connection name")) }, singleLine = true,
                            modifier = Modifier.fillMaxWidth())
                        ResponsiveActionGroup(maxColumns = 2) { cell ->
                            OutlinedButton(onClick = {
                                if (!renameBusy) {
                                    renameBusy = true
                                    val name = renameDraft
                                    renameScope.launch {
                                        val saved = try { onRenameReadOnlyProfile(profile, name) }
                                            catch (_: Exception) { false }
                                        if (saved) renameProfileId = null
                                        renameNotice = if (saved) tr("remote_screens.name_saved", "Name saved.") else tr("remote_screens.could_not_save_the_name",
                                            "Could not save the name.")
                                        renameBusy = false
                                    }
                                }
                            }, enabled = !loading && !renameBusy &&
                                RememberedRemoteProtocolProfiles.validLabel(renameDraft.trim()),
                                modifier = cell.heightIn(min = 48.dp)) { Text(tr("common.save", "Save")) }
                            OutlinedButton(onClick = { renameProfileId = null },
                                enabled = !renameBusy,
                                modifier = cell.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                        }
                    }
                }
                if (inventoryOnly && pendingForget != profile.id) SettingsCard {
                    BiglyManageActions(!loading) { panel -> onViewReadOnlyProfile(profile, panel) }
                    BiglyReportImport(profile, !loading) { panel -> onViewReadOnlyProfile(profile, panel) }
                    io.github.gamesbyian.chunks.snapshots.BiglySnapshotImport(profile, !loading) { panel -> onViewReadOnlyProfile(profile, panel) }
                }
                if (!inventoryOnly && pendingForget != profile.id && !loading)
                    ProtocolBandwidthSettingsEntry(profile,
                        initiallyOpen = (settingsOpenFor as? NativeClientSettingsTarget.Protocol)?.profileId == profile.id ||
                            (readOnlyConnectedProfileId != profile.id &&
                                (settingsOpenFor as? NativeClientSettingsTarget.Saved)?.profileId == profile.id),
                        reconnect = readOnlyConnectedProfileId != profile.id)
                FileAccessSection(profile.id, openSection == "files", { toggleSection("files") })
                ClientAutomationSections(profile.id, openSection, toggleSection)
                if (pendingForget != profile.id && !loading) ClientWakeSection(profile.id, profile.credentials.endpoint,
                    openSection == "wake", { toggleSection("wake") },
                    connect = { onViewReadOnlyProfile(profile, BiglyAccount.Panel.INVENTORY) })
                SettingsCard {
                    EnvironmentColourPreference(
                        id = io.github.gamesbyian.chunks.model.EnvironmentId(profile.id),
                        label = profile.label,
                        accessibilityLabel = tr("remote_screens.connection", "{profileLabel} connection", profile.label))
                }
                if (profile.id == readOnlyConnectedProfileId && pendingForget != profile.id)
                    ServerToolsEntry(profile.id, profile.label)
                }
            }
        }
        if (renameNotice != null) item {
            Text(renameNotice.orEmpty(), style = MaterialTheme.typography.bodySmall)
        }
        if (showNewConnectionForm) {
        if (connectedSessionName == null) {
        if (enableAdditionalProtocols) item {
            Text(tr("remote_screens.client_type", "Client type"), style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RemoteBackendKind.entries.forEach { backend ->
                    FilterChip(
                        selected = chosenBackend == backend,
                        onClick = { if (!loading) onChosenBackend(backend) },
                        enabled = !loading,
                        label = { Text(RemoteProtocolLabels.kind(backend)) },
                        modifier = Modifier.heightIn(min = 48.dp)
                            .testTag("connection-backend-" + backend.name.lowercase())
                    )
                }
            }
            Text(tr("remote_screens.all_clients_use_this_same_connections_screen",
                "All clients use this same Connections screen. Connecting only checks the login and reads the transfer list."),
                style = MaterialTheme.typography.bodySmall)
        }
        item {
            OutlinedTextField(
                value = connectionName, onValueChange = onConnectionName,
                label = { Text(tr("remote_screens.connection_name_optional", "Connection name (optional)")) },
                supportingText = { Text(if (validName) tr("remote_screens.leave_blank_to_use_the_account_and",
                    "Leave blank to use the account and host name.")
                    else tr("remote_screens.use_up_to_100_characters_without_control",
                        "Use up to 100 characters without control characters.")) },
                isError = !validName, enabled = !loading, singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Next),
                modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.CONNECTION_NAME)
            )
        }
        item {
            OutlinedTextField(
                value = endpoint, onValueChange = onEndpoint,
                label = { Text(when {
                    isRTorrentForm -> tr("remote_screens.seedbox_hostname_rutorrent_url_or_rpc_address",
                        "Seedbox hostname, ruTorrent URL or RPC address")
                    chosenBackend == RemoteBackendKind.BIGLYBT -> tr("remote_screens.biglybt_xmwebui_rpc_url", "BiglyBT XMWebUI RPC URL")
                    chosenBackend == RemoteBackendKind.TRANSMISSION -> tr("remote_screens.transmission_rpc_url", "Transmission RPC URL")
                    chosenBackend == RemoteBackendKind.QBITTORRENT -> tr("remote_screens.qbittorrent_webui_root_url",
                        "qBittorrent WebUI root URL")
                    chosenBackend == RemoteBackendKind.ARIA2 -> tr("remote_screens.aria2_json_rpc_url", "aria2 JSON-RPC URL")
                    else -> tr("remote_screens.deluge_web_json_url", "Deluge Web JSON URL")
                }) },
                placeholder = { Text(when {
                    isRTorrentForm -> tr("remote_screens.server_example_or_https_server_example_rutorrent",
                        "server.example or https://server.example/rutorrent/")
                    chosenBackend == RemoteBackendKind.TRANSMISSION || chosenBackend == RemoteBackendKind.BIGLYBT -> tr("remote_screens.https_server_example_transmission_rpc",
                        "https://server.example/transmission/rpc")
                    chosenBackend == RemoteBackendKind.QBITTORRENT -> tr("remote_screens.https_server_example_qbittorrent",
                        "https://server.example/qbittorrent/")
                    chosenBackend == RemoteBackendKind.ARIA2 -> tr("remote_screens.https_server_example_jsonrpc",
                        "https://server.example/jsonrpc")
                    else -> tr("remote_screens.https_server_example_deluge_json", "https://server.example/deluge/json")
                }) },
                // Next moves to the following field; no autocorrect on an address.
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Next),
                singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth()
            )
            val providerHint = if (isRTorrentForm) remember(endpoint) {
                RemoteProviderCatalog.hint(endpoint)
            } else null
            if (providerHint != null) Text(providerHint, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (isRTorrentForm) item {
            var advancedOpen by rememberSaveable { mutableStateOf(rpcPath.isNotBlank()) }
            TextButton(onClick = { advancedOpen = !advancedOpen },
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (advancedOpen) tr("remote_screens.hide_advanced_connection_settings", "Hide advanced connection settings") else tr("remote_screens.advanced_connection_settings",
                    "Advanced connection settings"))
            }
            if (advancedOpen) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    value = rpcPath, onValueChange = onRpcPath,
                    label = { Text(tr("remote_screens.exact_rpc_path_optional", "Exact RPC path (optional)")) },
                    placeholder = { Text("/RPC2") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Next),
                    singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth()
                )
                Text(tr("remote_screens.for_a_host_your_provider_documents_with",
                    "For a host your provider documents with a specific XML-RPC path. Enter only the hostname above; Chunks then " +
                    "tests just this one address, read-only, instead of checking known paths."), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!isRTorrentForm && chosenBackend == RemoteBackendKind.BIGLYBT) item {
            Text(tr("remote_screens.use_biglybt_4_2_0_0_with",
                "Use BiglyBT 4.2.0.0 with XMWebUI 1.3.3. Read inventory, files and pieces or review queue limits. Open Transfers for " +
                "a verified public v1 list. Review eligible Start, Stop and file priorities in Details. To register a stopped public " +
                "v1 document, offer Add when opening Transfers."),
                style = MaterialTheme.typography.bodySmall)
        }
        if (!isRTorrentForm && chosenBackend == RemoteBackendKind.ARIA2) item {
            Text(tr("remote_screens.enter_the_aria2_rpc_secret_as_the",
                "Enter the aria2 RPC secret as the password. Requires aria2 1.37.0 with BitTorrent and authentication. Transfers " +
                "shows torrents only. Use Add for a paused v1 document or magnet. Use Details for eligible Start, Stop, file choices " +
                "and removal without deleting data."),
                style = MaterialTheme.typography.bodySmall)
        } else if (!needsDaemonId) item {
            OutlinedTextField(
                value = username, onValueChange = onUsername,
                label = { Text(if (!isRTorrentForm && chosenBackend == RemoteBackendKind.BIGLYBT) tr("remote_screens.biglybt_webui_username",
                    "BiglyBT WebUI username") else tr("remote_screens.username_if_required",
                    "Username, if required")) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Next),
                singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            SecretInput(secret, onChange = onSecret,
                enabled = !loading,
                modifier = Modifier.fillMaxWidth(),
                // Go runs the same read-only Connect as the button, under its rules.
                onGo = { if (!loading && canSubmitConnection) submitConnect() }
            )
        }
        if (!isRTorrentForm && chosenBackend == RemoteBackendKind.TRANSMISSION && onConnectTransmission != null) {
            item(key = "transmission-proxy-sign-in") {
                TransmissionProxySignIn(exactTransmissionEndpoint, username, transmissionHeaders,
                    editingTransmissionProxy != null, !loading) { transmissionHeaders = it }
            }
        }
        if (needsDaemonId) item {
            OutlinedTextField(
                value = delugeDaemonHostId, onValueChange = onDelugeDaemonHostId,
                label = { Text(tr("remote_screens.deluge_daemon_id_optional", "Deluge daemon ID (optional)")) },
                supportingText = { Text(tr("remote_screens.leave_empty_to_use_the_web_uis",
                    "Leave empty to use the Web UI's only daemon. Needed only when it has several.")) },
                singleLine = true, enabled = !loading,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            // Deluge and aria2 sign in without an account name, so their connections carry none.
            val account = if (needsDaemonId || !isRTorrentForm && chosenBackend == RemoteBackendKind.ARIA2) "" else username
            PrivateCertificateSection(endpoint, account, enabled = !loading)
            ClientProxySection(endpoint, account, enabled = !loading)
            ConnectionStepsSection(if (isRTorrentForm && rpcPath.isNotBlank()) endpoint.trim().trimEnd('/') + "/" + rpcPath.trim().trimStart('/')
                else endpoint, account, enabled = !loading)
        }
        } // No mutable login inputs while an authenticated session is active.
        item {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = rememberLogin, enabled = !loading, role = Role.Checkbox,
                    onValueChange = onRememberLogin
                ), verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox("RemoteScreens.1", checked = rememberLogin, onCheckedChange = null)
                Text(tr("remote_screens.remember_this_connection_and_login_on_this", "Remember this connection and login on this device"),
                    modifier = Modifier.padding(start = 8.dp))
            }
            Text(tr("remote_screens.on_by_default_password_encrypted_with_android",
                "On by default. Password encrypted with Android Keystore. Uncheck to use this connection without saving credentials."),
                style = MaterialTheme.typography.bodySmall)
        }
        if (savedLoginPresent) item {
            val confirmSensitive = rememberSensitiveActionGate()
            OutlinedButton(onClick = { confirmSensitive(tr("remote_screens.forget_all_saved_logins", "Forget all saved logins"), onForgetLogin) }, enabled = !loading,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("remote_screens.forget_all_saved_logins", "Forget all saved logins"))
            }
        }
        if (credentialNotice != null) item {
            Text(credentialNotice, style = MaterialTheme.typography.bodySmall)
        }
        if (connectedSessionName == null) item {
            // A greyed-out Connect must say what is missing; the username label alone reads as if
            // a client without authentication could be connected with both fields empty.
            if (!loading && endpoint.isNotBlank() && !canSubmitConnection) Text(
                if (chosenBackend == RemoteBackendKind.BIGLYBT && !isRTorrentForm)
                    tr("remote_screens.enter_the_webui_username_and_password_to", "Enter the WebUI username and password to connect.")
                else tr("remote_screens.enter_the_clients_password_to_connect", "Enter the client's password to connect."),
                style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = submitConnect,
                enabled = !loading && canSubmitConnection && validName,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .testTag(ChunksSemantics.CONNECTION_CONNECT)
            ) { Text(when {
                loading && isRTorrentForm -> tr("remote_screens.finding_secure_rtorrent", "Finding secure rTorrent…")
                loading -> tr("remote_screens.checking_connection", "Checking connection…")
                else -> tr("remote_screens.connect_to",
                    "Connect to {detail}",
                    RemoteProtocolLabels.kind(if (isRTorrentForm) RemoteBackendKind.RTORRENT else chosenBackend))
            }) }
        }
        if (connectedSessionName == null) {
            if (isRTorrentForm) item {
                ConnectionDiagnosticsPanel(diagnostics, loading, onCancelConnect)
            }
            if (isRTorrentForm && error != null) item { Column {
                Notice(tr("remote_screens.connection_unsuccessful", "Connection unsuccessful"), error)
                AskAboutConnection(RemoteBackendKind.RTORRENT)
            } }
            if (!isRTorrentForm && loading) item {
                OutlinedButton(onClick = onCancelConnect,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("common.cancel_connection_check", "Cancel connection check"))
                }
            }
            if (!isRTorrentForm && readOnlyBackendError != null) item {
                Column {
                    Notice(tr("remote_screens.connection_unsuccessful", "Connection unsuccessful"), readOnlyBackendError)
                    AskAboutConnection(chosenBackend)
                }
            }
        }
        item {
            Text(tr("remote_screens.protected_https_is_required_for_remote_clients",
                "Protected HTTPS is required for remote clients. Login is encrypted and stored only on this device unless you opt " +
                "out. No torrents or files are changed by connecting."),
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        }
        } // Explicit Add/Edit connection form.
        if (showNewConnectionForm && android.os.Build.VERSION.SDK_INT >= 37 || tool == ConnectionTool.NETWORK)
            item(key = "connection-network-access") { ConnectionNetworkAccess() }
        if (rosterVisible) {
            item(key = "connection-tools-heading") { ConnectionHeading(tr("remote_screens.services_and_tools", "Services and tools")) }
            item(key = "connection-tools") { ConnectionToolList(ConnectionTool.available(enableAdditionalProtocols)) { tool = it } }
            item(key = "remote-background-monitor") { RemoteBackgroundMonitorSection() }
        }
        if (tool == ConnectionTool.SETUP && setupSignIn != null) item(key = "complete-setup") {
            SetupCompletionScreen(setupSignIn, enabled = !loading, saved = savedClients, openForm = prefillForm, close = { returnToRoster() })
        }
        if (tool == ConnectionTool.MANAGERS) item(key = "media-managers") { MediaManagerConnectionPanel() }
        if (tool == ConnectionTool.OTHER_CLIENTS) item(key = "additional-client-inspection") { AdditionalClientInspection() }
        // Offline tools need no connection: they are reachable with no saved client at all.
        if (tool == ConnectionTool.OFFLINE) item(key = "offline-tools") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionTile(tr("remote_screens.inspect_a_local_zip_without_connecting", "Inspect a local ZIP without connecting"), ChunksColors.Yellow,
                    onClick = onLocalZipReview, modifier = Modifier.fillMaxWidth(),
                    icon = R.drawable.chunks_glyph_archive, stacked = false)
                ActionTile(tr("remote_screens.inspect_chunksnap_backup_offline", "Inspect .chunksnap backup (offline)"), ChunksColors.Pink,
                    onClick = onInspectSnapshot, modifier = Modifier.fillMaxWidth(),
                    icon = R.drawable.chunks_glyph_file, stacked = false)
                ActionTile(tr("remote_screens.create_a_torrent_from_the_local_device", "Create a torrent from the local device files"), ChunksColors.Green,
                    onClick = onCreateTorrent, modifier = Modifier.fillMaxWidth(),
                    icon = R.drawable.chunks_glyph_add_torrent, stacked = false)
                // Secrets stay behind PortableSignIns, which gives them only to a reviewed file.
                val signIns = remember(savedProfiles, readOnlySavedProfiles) { PortableSignIns { id ->
                    savedProfiles.firstOrNull { it.id == id }?.credentials ?: readOnlySavedProfiles.firstOrNull { it.id == id }?.credentials } }
                val portable = remember(savedProfiles, readOnlySavedProfiles) {
                    savedProfiles.mapNotNull { p -> PortableSetup.address(p.credentials.endpoint)
                        ?.let { p.id to PortableSetup.Entry(RemoteBackendKind.RTORRENT, p.label, it) } } +
                        readOnlySavedProfiles.mapNotNull { p -> PortableSetup.address(p.credentials.endpoint)
                            ?.let { p.id to PortableSetup.Entry(p.backend, p.label, it) } }
                }
                androidx.compose.runtime.CompositionLocalProvider(LocalSetupSignIn provides setupSignIn) {
                PortableSetupPanel(portable.map { it.second }, enableAdditionalProtocols, setupImport,
                    canUse = !loading, savedIds = portable.map { it.first }, onComplete = { tool = ConnectionTool.SETUP }.takeIf { setupSignIn != null }, signIns = signIns, onUse = prefillForm)
                }
                RecoveryPanel(enabled = !loading, onRestored = onRestoredConnections)
            }
        }
    }
}

@Composable
internal fun TransfersScreen(
    listState: androidx.compose.foundation.lazy.LazyListState,
    remote: RTorrentRemote, onLifecycleSettled: () -> Unit,
    onMutationStarted: () -> Boolean,
    aliasStore: TransferAliasStore, aliasScope: String,
    aliasSessions: MutableMap<String, TransferAliasEditSession>,
    aliasRevision: Int, onAliasSaved: () -> Unit,
    list: List<RemoteTransfer>, view: String, loading: Boolean, stale: Boolean,
    environmentLabel: String,
    snapshotRevision: Long,
    progressObservedAt: Long?,
    query: String, onQuery: (String) -> Unit, filter: TransferFilter,
    onCombined: () -> Unit,
    onFilter: (TransferFilter) -> Unit, onClearView: () -> Unit, order: TransferOrder,
    direction: UnifiedSortDirection,
    onSort: (TransferOrder, UnifiedSortDirection) -> Unit, onRefresh: () -> Unit, onAdd: () -> Unit,
    onReviewNames: () -> Unit, onExportSnapshot: () -> Unit,
    onInspectSnapshot: () -> Unit,
    onPrepareLocal: (RemoteTransfer) -> Unit,
    onCopyToLocal: (String) -> Unit,
    selectedHash: String?, files: List<RemoteFile>?, filesError: String?,
    filesLoading: Boolean, onInspect: (RemoteTransfer) -> Unit,
    /** Latest verified Add on this exact account; explains a result the view hides. */
    addedRecord: RemoteAddedRecord? = null,
    lifecycleActivity: ((StripItem?) -> Unit)? = null,
    copyActivity: ((StripItem?) -> Unit)? = null
) {
    val knownDownloadingHashes = remember(list) {
        RemoteQueueActivityContext.hashesReportingDownloadTraffic(list)
    }
    // Confirmed media titles are searchable too ("Babylon 5" finds B5.S02E07…), per exact account.
    val mediaTitles = io.github.gamesbyian.chunks.media.rememberMediaSearchTitles().value
    val serverEnvironment = remember(aliasScope) {
        io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(aliasScope)?.value
    }
    val searched = rememberTransferInventorySearch(query, list.size,
        list, filter, order, direction, aliasRevision, aliasScope, mediaTitles) { checkActive ->
        TransferCatalog.visible(list, query, filter, order, direction, checkActive,
            displayName = { transfer -> aliasStore.get(aliasScope, transfer.hash) ?: transfer.name },
            mediaTitle = { transfer -> remoteTransferKey(serverEnvironment, transfer.hash)
                ?.let { mediaTitles[io.github.gamesbyian.chunks.media.MediaTransferKey.of(it)] } })
    }
    val visible = searched.orEmpty()
    val addedHidden = searched != null && remember(addedRecord, aliasScope, query, filter, list, visible) {
        addedRecord?.hiddenIn(aliasScope, addedTransferViewKey(query, filter.name),
            list, visible) { it.hash } == true
    }
    val topControlScope = rememberCoroutineScope()
    val context = LocalContext.current
    var serverMoveMessage by remember { mutableStateOf<String?>(null) }
    val moveStore = remember(context) { TransferMoveStore(context) }
    val serverDigest = remember(aliasScope) { TransferMoveStore.scopeDigest(aliasScope) }
    val moveRecords = if (view == "main") rememberMoveJournal(
        moveStore, TransferMove.Direction.SERVER_TO_LOCAL, serverDigest
    ) else emptyList()
    val moveSources = remember(list, moveRecords.isEmpty()) {
        if (moveRecords.isEmpty()) emptyList() else list.map { it.hash }
    }
    val membershipStore = remember(context) { TransferCollectionStore(context) }
    // Selection is scoped to authenticated account + rTorrent view. A newly
    // accepted queue revision clears it: never apply an old batch to new rows.
    var selecting by remember(aliasScope, view) { mutableStateOf(false) }
    var toolsOpen by remember(aliasScope) { mutableStateOf(false) }
    // The app-wide Options tab no longer toggles the old remote-only panel.
    // Keep the existing authenticated batch tools reachable through an
    // explicit local disclosure without creating another mutation executor.
    var advancedToolsOpen by rememberSaveable(aliasScope, view) { mutableStateOf(false) }
    // Exact server/view scoped presentation state only; no operation lease is stored here.
    var listControlsOpen by rememberSaveable(aliasScope, view) { mutableStateOf(false) }
    var batchHashes by remember(aliasScope, view) { mutableStateOf<Set<String>>(emptySet()) }
    var batchName by remember(aliasScope, view) { mutableStateOf("") }
    var batchConfirm by remember(aliasScope, view) { mutableStateOf(false) }
    var batchBusy by remember(aliasScope, view) { mutableStateOf(false) }
    var batchMessage by remember(aliasScope, view) { mutableStateOf<String?>(null) }
    LaunchedEffect(snapshotRevision, aliasScope, view) {
        selecting = false
        batchHashes = emptySet()
        batchConfirm = false
    }
    val batchScope = rememberCoroutineScope()
    val showBackToTop = rememberReturnToTop(listState, visible.isNotEmpty())
    // A measured Column gives the persistent footer its own layout space.
    // A Box overlay lets LazyColumn scroll buttons behind the footer, where
    // real taps hit + Add instead of a transfer's "More details". Avoid a
    // hard-coded footer-height guess: 200% font and accessibility text may
    // increase its actual height.
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).chunkCanvas()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            // Keep the final transfer reachable above the floating return
            // control, without reserving nonexistent footer space in the list.
            contentPadding = PaddingValues(start = ScreenInset, end = ScreenInset, top = 8.dp, bottom = 72.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactRemoteInventoryHeader(
                    environmentLabel = environmentLabel,
                    environment = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(aliasScope),
                    loadedCount = list.size,
                    view = view,
                    stale = stale,
                    loading = loading,
                    onAllEnvironments = onCombined,
                    observedAtEpochMillis = progressObservedAt
                )
                RemoteTransfersPrimaryActions(
                    loading = loading, stale = stale,
                    onAdd = onAdd, onRefresh = onRefresh
                )
                // Keep Exit available while selecting, including after a stale refresh.
                OutlinedButton(onClick = { advancedToolsOpen = !advancedToolsOpen },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (advancedToolsOpen) tr("remote_screens.hide_batch_tools", "Hide batch & tools") else tr("remote_screens.batch_tools", "Batch & tools"))
                }
                RemoteAdvancedListActions(
                    optionsOpen = advancedToolsOpen,
                    selecting = selecting,
                    toolsOpen = toolsOpen,
                    enabled = if (selecting) !batchBusy
                        else !loading && !stale && !batchBusy && list.isNotEmpty(),
                    onToggleSelection = {
                        val enteringSelection = !selecting
                        selecting = enteringSelection
                        batchHashes = emptySet()
                        batchConfirm = false
                        batchMessage = null
                        // Make room for the rows while selecting.
                        if (enteringSelection) advancedToolsOpen = false
                    },
                    onToggleTools = { toolsOpen = !toolsOpen }
                )
                if (advancedToolsOpen && toolsOpen) {
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(onClick = onReviewNames,
                            modifier = place) {
                            Text(tr("remote_screens.review_suggested_queue_names", "Review suggested queue names"))
                        }
                        OutlinedButton(onClick = onExportSnapshot, enabled = !loading && !stale,
                            modifier = place) {
                            Text(tr("remote_screens.save_inventory_only_snapshot", "Save inventory-only snapshot"))
                        }
                    }
                    RemoteTransferHealthExportPanel(
                        transfers = list, serverView = view, stale = stale || loading
                    )
                    BatchMagnetExportPanel(
                        rows = visible.map { io.github.gamesbyian.chunks.model.BatchMagnetHandoff.Row(
                            it.hash, it.name) },
                        stale = stale || loading,
                        sourceLabel = tr("common.remote_2", "remote")
                    )
                    OutlinedButton(onClick = onInspectSnapshot,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text(tr("remote_screens.inspect_saved_chunksnap_file", "Inspect saved .chunksnap file"))
                    }
                }
            }
        }
        if (advancedToolsOpen && toolsOpen) item {
            val down = remember(list) { RemoteRateEvidence.download(list) }
            val up = remember(list) { RemoteRateEvidence.upload(list) }
            Column(Modifier.exactValues {
                if (!down.beyondRange) rate(tr("common.download", "Download"), down.knownBytesPerSecond)
                if (!up.beyondRange) rate(tr("common.upload", "Upload"), up.knownBytesPerSecond)
            }) { RemoteRateStatTiles(down, up, list.count { it.started }) }
            down.caveat(tr("common.download", "Download"))?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            up.caveat(tr("common.upload", "Upload"))?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (advancedToolsOpen && toolsOpen) item {
            val transferring = list.count {
                (it.downBytesPerSecond ?: 0L) > 0L ||
                    (it.upBytesPerSecond ?: 0L) > 0L
            }
            val zeroDownloading = list.count {
                it.started && it.sizeBytes > it.completedBytes &&
                    it.downBytesPerSecond == 0L
            }
            val unknown = list.count {
                it.started && it.sizeBytes > it.completedBytes &&
                    it.downBytesPerSecond == null
            }
            Text(tr("remote_screens.reporting_traffic_started_but_0_b_s",
                "{transferring} reporting traffic · {zeroDownloading} started but 0 B/s down{detail}",
                transferring, zeroDownloading, (if (unknown > 0) tr("remote_screens.without_a_reported_download_rate",
                    " · {unknown} without a reported download rate",
                    unknown) else "")),
                style = MaterialTheme.typography.bodySmall)
            Text(tr("remote_screens.start_set_is_a_client_flag_not",
                "Start set is a client flag, not proof the engine is active or peers are delivering data. Rates are a single " +
                "loaded-view observation."),
                style = MaterialTheme.typography.bodySmall)
        }
        item {
            ClearableTransferSearchField(
                value = query, onValueChange = onQuery,
                label = tr("remote_screens.search_names_aliases_folders_or_hashes", "Search names, aliases, folders or hashes")
            )
        }
        item {
            OutlinedButton(
                onClick = { listControlsOpen = !listControlsOpen },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics {
                        stateDescription = if (listControlsOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                    }
            ) {
                Text(tr("remote_screens.hide_filters_sort_sort",
                    "{listControlsOpen, select, yes {Hide} other {Choose}} filters & sort · {detail} · Sort: {orderLabel} · " +
                    "{directionLabel} · {filterLabel}",
                    listControlsOpen, (if (searched == null) tr("remote_screens.searching", "Searching") else remoteShownCount(visible.size, list.size)), order.label, order.directionLabel(direction), filter.label))
            }
        }
        if (listControlsOpen) item {
            RemoteTransferFilterChoices(selected = filter, onChoose = onFilter)
        }
        if (listControlsOpen && searched != null) item {
            RemoteTransfersSortSummary(visible.size, order.label, onCycleSort = {
                val choices = TransferOrder.entries
                val next = choices[(choices.indexOf(order) + 1) % choices.size]
                onSort(next, next.naturalDirection)
            })
        }
        if (listControlsOpen) item {
            TransferSortDirectionButton(
                sortName = order.label,
                directionLabel = order.directionLabel(direction),
                onReverse = { onSort(order, TransferSortOrdering.reversed(direction)) }
            )
        }
        if (selecting) item {
            val selectedTransfers = remember(list, batchHashes) { list.filter { it.hash in batchHashes } }
            AccentOutlineCard(ChunksColors.Purple) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(tr("remote_screens.batch_collections", "Batch collections"), fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleLarge)
                    Text(tr("remote_screens.selected_from_the_loaded_view",
                        "{batchHashesCount} selected from the loaded '{view}' view. {detail}",
                        batchHashes.size, view, if (searched == null) tr("remote_screens.search_is_pending", "Search is pending.")
                        else tr("remote_screens.select_shown_means_only_the_filtered_matches",
                            "Select shown means only the {visibleCount} filtered matches currently loaded by Chunks, not hidden views " +
                            "or unloaded transfers.",
                            visible.size)))
                    // Wraps instead of splitting "Select shown" letter by letter at 320dp/200%.
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = {
                            val next = batchHashes + visible.map { it.hash }
                            if (next.size > 512) {
                                batchMessage = tr("remote_screens.one_batch_supports_at_most_512_transfers",
                                    "One batch supports at most 512 transfers. Narrow your filter.")
                            } else {
                                batchHashes = next
                                batchConfirm = false
                                batchMessage = null
                            }
                        }, enabled = !stale && !loading && !batchBusy && visible.isNotEmpty(),
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("common.select_shown", "Select shown"))
                        }
                        OutlinedButton(onClick = {
                            batchHashes = emptySet()
                            batchConfirm = false
                        }, enabled = !batchBusy && batchHashes.isNotEmpty(),
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("common.clear", "Clear"))
                        }
                    }
                    OutlinedTextField(
                        value = batchName,
                        onValueChange = { batchName = it; batchConfirm = false },
                        label = { Text(tr("remote_screens.collection_name_for_selected_transfers", "Collection name for selected transfers")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (batchConfirm) {
                        Text(tr("remote_screens.confirm_adding_selected_transfers_to_on_this",
                            "Confirm adding {batchHashesCount} selected transfers to '{batchName}' on this device. Already-present " +
                            "memberships stay intact. No file, torrent name, rTorrent state or location changes.",
                            batchHashes.size, batchName.trim()))
                    }
                    Button(onClick = {
                        val cleaned = CollectionMembershipRules.cleanName(batchName)
                        val targets = batchHashes.toList()
                        if (cleaned == null || targets.isEmpty()) {
                            batchMessage = tr("remote_screens.select_transfers_and_enter_a_valid_collection",
                                "Select transfers and enter a valid Collection name.")
                        } else if (!batchConfirm) {
                            batchConfirm = true
                            batchMessage = null
                        } else {
                            batchBusy = true
                            batchMessage = null
                            batchScope.launch {
                                val accepted = withContext(Dispatchers.IO) {
                                    try {
                                        membershipStore.addBatch(aliasScope, targets, cleaned)
                                    } catch (_: Exception) { false }
                                }
                                batchMessage = if (accepted)
                                    tr("remote_screens.saved_reviewed_memberships_on_this_device_seeding",
                                        "Saved {targetsCount} reviewed memberships on this device. Seeding and remote files are " +
                                        "unchanged.",
                                        targets.size)
                                else tr("remote_screens.batch_save_was_not_confirmed_inspect_current",
                                    "Batch save was not confirmed. Inspect current Collection memberships before retrying; no remote " +
                                    "change was requested.")
                                if (accepted) {
                                    batchHashes = emptySet()
                                    selecting = false
                                    batchName = ""
                                }
                                batchConfirm = false
                                batchBusy = false
                            }
                        }
                    }, enabled = !stale && !loading && !batchBusy &&
                        batchHashes.isNotEmpty() &&
                        CollectionMembershipRules.cleanName(batchName) != null,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text(if (batchBusy) tr("common.saving", "Saving…") else if (batchConfirm)
                            tr("remote_screens.confirm_batch_collection_assignment", "Confirm batch Collection assignment") else
                            tr("remote_screens.review_collection_assignment", "Review Collection assignment"))
                    }
                    batchMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    RemoteBatchLifecyclePanel(
                        selected = selectedTransfers,
                        enabled = !stale && !loading && !batchBusy && batchHashes.isNotEmpty(),
                        onMutationStarted = onMutationStarted,
                        onSettled = onLifecycleSettled,
                        performLifecycle = remote::setStarted,
                        activity = lifecycleActivity
                    )
                    RemoteBatchLocalCopyPanel(
                        selected = selectedTransfers,
                        enabled = !stale && !loading && !batchBusy && batchHashes.isNotEmpty(),
                        run = { items -> runBatchLocalCopy(context, remote, items) },
                        move = { items ->
                            runBatchLocalMove(context, remote, aliasScope, items, list)
                        },
                        activity = copyActivity
                    )
                    val reviewedServerMoves = remember(list, moveRecords) {
                        reviewedMoveRecords(moveRecords, list, { it.hash }) { record, transfer ->
                            TransferMove.sourceIdentityMatches(record, transfer.name, null, transfer.directory)
                        }
                    }
                    val pendingServerMoves = reviewedServerMoves.filter { it.stage == TransferMove.Stage.TARGET_VERIFIED }
                    if (view == "main") CheckLocalMoveTargets(context, aliasScope,
                        reviewedServerMoves.filter { it.stage == TransferMove.Stage.AWAITING_TARGET }.take(io.github.gamesbyian.chunks.model.BatchLocalCopy.MAX_ITEMS),
                        !stale && !loading && !batchBusy) { serverMoveMessage = it }
                    if (view == "main") BatchMoveRemovalPanel(
                        pending = pendingServerMoves, serverScopeDigest = serverDigest,
                        serverLabel = tr("common.this_device", "this device"), sourceLabel = tr("common.remote_client_2", "remote client"),
                        busy = stale || loading,
                        observeTarget = { hash -> TransferMoveObservations.local(hash) },
                        removeSource = { hash ->
                            val original = pendingServerMoves.singleOrNull {
                                it.infoHash.equals(hash, ignoreCase = true)
                            } ?: error(tr("remote_screens.original_remote_move_journal_missing", "Original remote Move journal missing"))
                            val live = list.singleOrNull {
                                it.hash.equals(hash, ignoreCase = true)
                            } ?: error(tr("remote_screens.original_remote_job_unavailable", "Original remote job unavailable"))
                            if (!TransferMove.sourceIdentityMatches(
                                    original, live.name, null, live.directory))
                                error(tr("remote_screens.original_remote_job_changed_after_move_review",
                                    "Original remote job changed after Move review"))
                            remote.eraseFromSession(
                                original.infoHash, original.name,
                                requireNotNull(original.sourceDirectory))
                        },
                        observeSource = { hash -> TransferMoveObservations.server(remote, hash) },
                        save = { record -> moveStore.save(record) },
                        forget = { record -> moveStore.remove(record) },
                        onFinished = { text -> serverMoveMessage = text },
                        onStarted = onMutationStarted,
                        onSettled = onLifecycleSettled
                    )
                }
            }
        }
        // An uncertain source removal may leave zero server jobs. Recovery
        // must remain reachable without batch-selection mode or a source card.
        if (view == "main") item(key = "remote-orphan-move-recovery") {
            OrphanMoveRecoveryPanel(
                store = moveStore,
                direction = TransferMove.Direction.SERVER_TO_LOCAL,
                scopeDigest = serverDigest,
                records = moveRecords,
                visibleSourceHashes = moveSources,
                enabled = !stale && !loading,
                observeSource = { hash -> TransferMoveObservations.server(remote, hash) },
                onChanged = {
                    serverMoveMessage = tr("common.only_the_resolved_local_move_reminder_was",
                        "Only the resolved local Move reminder was cleared. Torrent jobs and downloaded files were not changed.")
                }
            )
        }
        // Journal recovery may close its panel as soon as it succeeds; keep
        // the outcome visible in ordinary Transfers, not only in Select mode.
        if (serverMoveMessage != null) item(key = "remote-move-outcome") {
            Text(serverMoveMessage.orEmpty(), style = MaterialTheme.typography.bodySmall)
        }
        if (addedHidden) item(key = "remote-added-hidden") {
            LocalAddedHiddenNotice(onShowAll = onClearView,
                showAllLabel = tr("remote_screens.show_all_transfers_on", "Show all transfers on {environmentLabel}", environmentLabel))
        }
        if (searched == null) item { TransferSearchPending() }
        else if (visible.isEmpty()) item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ColoredPanel(tr("remote_screens.nothing_in_this_view", "Nothing in this view."),
                    RemoteEmptyTransfers.explanation(list.size, loading, stale, view,
                        query.isNotBlank(), filter != TransferFilter.ALL), Lilac)
                if (RemoteEmptyTransfers.canClear(query, filter)) {
                    OutlinedButton(onClick = onClearView,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(tr("common.clear_search_and_filter", "Clear search and filter"))
                    }
                }
            }
        }
        items(visible, key = { it.hash }) { transfer ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (selecting) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(
                            value = transfer.hash in batchHashes,
                            enabled = !stale && !loading && !batchBusy,
                            role = Role.Checkbox,
                            onValueChange = { checked ->
                                batchHashes = if (checked) {
                                    if (batchHashes.size >= 512) {
                                        batchMessage = tr("remote_screens.a_batch_is_limited_to_512_selected",
                                            "A batch is limited to 512 selected transfers.")
                                        batchHashes
                                    } else batchHashes + transfer.hash
                                } else batchHashes - transfer.hash
                                batchConfirm = false
                            }
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox("RemoteScreens.2", checked = transfer.hash in batchHashes,
                        onCheckedChange = null)
                    Text(tr("remote_screens.select", "Select {get}", (aliasStore.get(aliasScope, transfer.hash) ?: transfer.name)),
                        modifier = Modifier.weight(1f), maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            RemoteTransferCompositionBoundary(aliasScope, transfer.hash) {
            TransferCard(
                remote = remote, stale = stale || loading, mainView = view == "main",
                onMutationStarted = onMutationStarted,
                alias = aliasStore.get(aliasScope, transfer.hash),
                aliasSession = aliasSessions.getOrPut(aliasScope + "\u0000" + transfer.hash) {
                    TransferAliasEditSession(aliasStore.get(aliasScope, transfer.hash))
                },
                onAliasSave = { proposed ->
                    val saved = aliasStore.save(aliasScope, transfer.hash, proposed)
                    if (saved) onAliasSaved()
                    saved
                },
                onLifecycleSettled = onLifecycleSettled,
                progressEnvironmentId = io.github.gamesbyian.chunks.model.EnvironmentSnapshots
                    .serverIdOfAliasScope(aliasScope)?.value,
                transfer = transfer, expanded = selectedHash == transfer.hash,
                snapshotRevision = snapshotRevision,
                otherTransferDownloading = RemoteQueueActivityContext.otherTransferReportsDownloading(
                    transfer, knownDownloadingHashes, !stale && !loading
                ),
                files = files, filesLoading = filesLoading, filesError = filesError,
                onInspect = { onInspect(transfer) },
                onPrepareLocal = { onPrepareLocal(transfer) },
                onCopyToLocal = onCopyToLocal,
                removalEnvironmentLabel = RemoteVerifiedUiIdentity.removalScopeLabel(aliasScope),
                moveScope = aliasScope,
                finishInOrderScope = aliasScope,
                // Same-account relations; opening one filters this list to that exact transfer.
                similar = serverEnvironment?.let { environment -> {
                    remoteTransferKey(environment, transfer.hash)?.let { key ->
                        SimilarTransfersHost(key, observedSources = {
                            remember(key.environment, list, stale, loading, view, progressObservedAt) {
                                listOf(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.server(
                                    key.environment, list, connected = true, stale = stale || loading,
                                    locked = false, fullView = view == "main", observedAtEpochMillis = progressObservedAt))
                            }
                        },
                            environmentLabel = { environmentLabel },
                            environmentColor = { ChunksColors.Blue },
                            onOpen = { target -> onQuery(target.infoHash) })
                    }
                } }
            )
            }
            }
        }
        item { RemoteCapabilityPanel(remote) }
        item {
            Text(tr("remote_screens.remote_snapshot_start_stop_and_main_view",
                "Remote snapshot. Start/stop and main-view session removal each require exact-target confirmation and readback. " +
                "Session removal does not request payload deletion."),
                style = MaterialTheme.typography.bodySmall)
        }
        }
        ReturnToTopControl(
            visible = showBackToTop,
            modifier = Modifier.align(Alignment.BottomEnd),
            onClick = {
                topControlScope.launch {
                    listState.returnToTop(context)
                }
            }
        )
        }
    }
}

@Composable
internal fun TransferCard(
    remote: RTorrentRemote, stale: Boolean, mainView: Boolean,
    onMutationStarted: () -> Boolean,
    alias: String?, aliasSession: TransferAliasEditSession,
    onAliasSave: (String?) -> Boolean,
    onLifecycleSettled: () -> Unit,
    progressEnvironmentId: String?,
    transfer: RemoteTransfer, expanded: Boolean,
    snapshotRevision: Long,
    otherTransferDownloading: Boolean,
    files: List<RemoteFile>?, filesLoading: Boolean, filesError: String?,
    onInspect: () -> Unit,
    onPrepareLocal: () -> Unit,
    onCopyToLocal: (String) -> Unit,
    removalEnvironmentLabel: String?,
    /** Authenticated endpoint + account scope, or null when ambiguous. */
    moveScope: String? = null,
    /** Authenticated endpoint + account scope for Finish in Order; null when ambiguous. */
    finishInOrderScope: String? = null,
    /** Similar Transfers in this card's details; null hides it. */
    similar: (@Composable () -> Unit)? = null
) {
    var confirmLocalHandoff by remember(transfer.hash) { mutableStateOf(false) }
    // Exact profile/hash identity prevents a recycled row inheriting another
    // torrent's expansion. No network/file operation occurs on disclosure.
    var detailsOpen by rememberSaveable(moveScope, transfer.hash) { mutableStateOf(false) }
    if (expanded && files != null) RemoteCardFileEvidence(progressEnvironmentId, transfer, files)
    Card(
        colors = CardDefaults.cardColors(containerColor = ChunksColors.Surface),
        shape = TransferShapes.card(rememberRemoteTransferKey(progressEnvironmentId, transfer.hash)),
        border = androidx.compose.foundation.BorderStroke(2.dp, ChunksColors.Muted),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val artMaxWidth = minOf(maxWidth * 0.32f, 112.dp,
                    (maxWidth - 164.dp).coerceAtLeast(48.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TransferRowArtwork(rememberRemoteTransferKey(progressEnvironmentId, transfer.hash),
                        transfer.name, modifier = Modifier.testTag("remote-card-artwork"),
                        height = if (detailsOpen) 112.dp else 80.dp, maxWidth = artMaxWidth)
                    Column(Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text(alias ?: transfer.name, style = TransferTitleStyle,
                    // Collapsed rows stay compact, but full names are available
                    // to TalkBack and when the user expands this exact card.
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = alias ?: transfer.name
                    },
                    maxLines = if (detailsOpen) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis)
            // Wraps the pill onto its own line when the text is large.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(if (transfer.metadataPending == true) tr("remote_screens.payload_size_and_progress_pending_metadata",
                    "Payload size and progress pending metadata") else
                    tr("remote_screens.of",
                        "{fractionComplete}% · {completedBytes} of {sizeBytes}",
                        (transfer.fractionComplete * 100).toInt().toString(), Units.bytes(transfer.completedBytes), Units.bytes(transfer.sizeBytes)),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues {
                        if (transfer.metadataPending != true) {
                            bytes(tr("common.completed", "Completed"), transfer.completedBytes)
                            bytes(tr("common.size", "Size"), transfer.sizeBytes)
                        }
                    })
                // Same words as the local device, from observed facts only: the started
                // flag alone never reads as "Downloading".
                val status = RemoteStatusLabel.of(transfer, stale)
                StatusPill(status.label, status.tone)
            }
                    }
                }
            }
            // Progress and rates use the full card width beneath the artwork.
            if (transfer.metadataPending != true && transfer.sizeBytes > 0) ChunkedProgressBar(
                progress = transfer.fractionComplete,
                chunkEnds = TransferProgressChunks.of(rememberRemoteTransferKey(progressEnvironmentId, transfer.hash)),
                shape = TransferProgressChunks.shape(rememberRemoteTransferKey(progressEnvironmentId, transfer.hash)),
                modifier = Modifier.fillMaxWidth().testTag("remote-card-progress"),
                fresh = !stale,
                tone = when {
                    transfer.fractionComplete >= 1f -> ChunksTone.COMPLETE
                    !transfer.started -> ChunksTone.PAUSED
                    else -> ChunksTone.ACTIVE
                }
            )
            val timeLeft = if (transfer.started && !stale && transfer.metadataPending != true)
                Units.timeLeft(transfer.sizeBytes - transfer.completedBytes, transfer.downBytesPerSecond) else null
            val ratio = RemoteRateEvidence.reportedRatio(transfer)
            val hasRates = transfer.downBytesPerSecond != null || transfer.upBytesPerSecond != null || ratio != null
            val rates: @Composable (Modifier) -> Unit = { rateModifier ->
                Column(rateModifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // Rates from an out-of-date snapshot are not live.
                    if (stale && hasRates) Text(tr("remote_screens.last_read", "Last read"), style = MaterialTheme.typography.labelMedium,
                        color = ChunksColors.TextSecondary)
                    TransferMetrics(transfer.downBytesPerSecond, transfer.upBytesPerSecond,
                        ratioThousandths = ratio, fresh = !stale)
                    // Last, as on this device and Combined rows: rates first, then the estimate.
                    timeLeft?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            // Thin collapsed cards: at ordinary text sizes the disclosure shares
            // the rates line instead of adding a full-width row to every card.
            val inlineDisclosure = LocalDensity.current.fontScale < 1.5f
            val disclosureLabel = if (detailsOpen) tr("common.hide_details", "Hide details") else tr("common.more_details", "More details")
            val disclosureModifier = Modifier.heightIn(min = 48.dp)
                .semantics { stateDescription = if (detailsOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
            val exactRates = Modifier.exactValues {
                rate(tr("common.download", "Download"), transfer.downBytesPerSecond)
                rate(tr("common.upload", "Upload"), transfer.upBytesPerSecond)
                ratio(tr("common.ratio_2", "Ratio"), transfer.ratioThousandths?.toLong())
            }
            if (inlineDisclosure) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (detailsOpen) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                    else rates(exactRates.weight(1f))
                    androidx.compose.material3.TextButton(onClick = { detailsOpen = !detailsOpen },
                        modifier = disclosureModifier) { Text(disclosureLabel) }
                }
            } else {
                if (!detailsOpen && hasRates) rates(exactRates)
                OutlinedButton(
                    onClick = { detailsOpen = !detailsOpen },
                    modifier = disclosureModifier.fillMaxWidth()
                ) { Text(disclosureLabel) }
            }
            if (detailsOpen) {
                if (alias != null) Text(tr("common.original_torrent", "Original torrent: {transferName}", transfer.name),
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            }
            if (detailsOpen) {
            if (transfer.started && transfer.downBytesPerSecond == 0L &&
                transfer.fractionComplete < 1f) {
                Text(tr("remote_screens.no_download_traffic_in_this_snapshot_start",
                    "No download traffic in this snapshot. Start state alone does not prove the torrent is active or connected; use " +
                    "Diagnose download activity below."),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (otherTransferDownloading) {
                Text(
                    tr("remote_screens.other_transfers_in_this_loaded_client_view",
                        "Other transfers in this loaded client view report download traffic, while this torrent reports none. This is " +
                        "one remote snapshot, not proof of available seeders or future progress for this torrent."),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            RemoteRateEvidence.rateLines(transfer).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (ratio == null) Text(tr("remote_screens.ratio_not_reported", "Ratio: not reported"), style = MaterialTheme.typography.bodySmall)
            else RatioBadge(ratio, fresh = !stale)
            Units.finishedIn(transfer.addedAtEpochMillis, transfer.finishedAtEpochMillis,
                1_000_000.takeIf { transfer.sizeBytes > 0 && transfer.completedBytes == transfer.sizeBytes })
                ?.let { Text(tr("common.finished_in", "Finished in {value}", it), style = MaterialTheme.typography.bodySmall) }
            // Collapsed rows stay scannable; expanded details show the whole
            // Place, because the exact destination is what a person checks.
            Text(tr("remote_screens.place", "Place: {directory}", transfer.directory), style = MaterialTheme.typography.bodySmall,
                color = ChunksColors.TextSecondary,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis)
            val suggestion = remember(transfer.name) { Classifier.suggest(transfer.name) }
            if (suggestion.category != "Unsorted") {
                Text(tr("remote_screens.suggested",
                    "Suggested: {category}{collection}",
                    suggestion.category, (suggestion.collection?.let { " / " + it } ?: "")),
                    style = MaterialTheme.typography.labelLarge, color = Blue)
            }
            // Presentation only, keyed by the exact authenticated account + hash. No remote
            // payload is read and no RPC is issued for identification or artwork.
            val mediaKey = rememberRemoteTransferKey(progressEnvironmentId, transfer.hash)
            val naming = TransferNaming(transfer.name, transfer.hash, alias, onAliasSave, aliasSession)
            if (mediaKey != null) TransferMediaDetailSection(mediaKey, transfer.name, naming = naming) else TransferNameRow(naming)
            similar?.invoke()
            ActionTile(if (expanded) tr("common.hide_files", "Hide files") else tr("remote_screens.inspect_files", "Inspect files"), ChunksColors.Cyan,
                onClick = onInspect, modifier = Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_folder, stacked = false,
                identity = tr("common.files", "Files"))
            if (TorrentIdentityHandoff.prepare(transfer.hash, transfer.name) != null) {
                ActionTile(tr("remote_screens.copy_transfer_to_the_local_device", "Copy Transfer to the local device…"), ChunksColors.Blue,
                    onClick = { confirmLocalHandoff = true }, enabled = !stale,
                    modifier = Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_copy, stacked = false)
                if (confirmLocalHandoff) {
                    Text(tr("remote_screens.this_torrents_v1_hash_and_name_plus",
                        "This torrent's v1 hash and name, plus its public tracker addresses, become a magnet Add draft on your " +
                        "device. Private torrents get the hash and name only: their tracker passkeys are never read, so they may not " +
                        "find peers. No downloaded bytes move, and the local device may download everything again. The remote " +
                        "transfer stays intact."),
                        style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            confirmLocalHandoff = false
                            onPrepareLocal()
                        }, enabled = !stale, modifier = Modifier.weight(1f)
                            .heightIn(min = 48.dp)) { Text(tr("common.review_local_add", "Review local Add")) }
                        OutlinedButton(onClick = { confirmLocalHandoff = false },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Text(tr("common.cancel", "Cancel"))
                        }
                    }
                }
            }
            if (mainView) TransferMoveControl(
                direction = TransferMove.Direction.SERVER_TO_LOCAL,
                infoHash = transfer.hash, name = transfer.name,
                sourceDirectory = transfer.directory,
                serverAliasScope = moveScope?.takeIf {
                    TorrentIdentityHandoff.prepare(transfer.hash, transfer.name) != null
                },
                busy = stale,
                ports = TransferMovePorts(
                    observeTarget = { TransferMoveObservations.local(transfer.hash) },
                    observeSource = { TransferMoveObservations.server(remote, transfer.hash) },
                    // Guarded by the current name and Place; session-only d.erase.
                    removeSource = { remote.eraseFromSession(transfer.hash, transfer.name, transfer.directory) },
                    targetUnavailableReason = tr("remote_screens.open_transfers_on_this_device_once_so",
                        "Open transfers on this device once so Chunks can check the device.")
                ),
                onStartMove = onPrepareLocal,
                onMutationStarted = onMutationStarted,
                onMutationSettled = onLifecycleSettled
            )
            ServerToLocalCopyControl(remote = remote, transfer = transfer, stale = stale,
                onReviewLocalAdd = onCopyToLocal)
            TransferLifecycleControl(
                remote = remote, transfer = transfer, snapshotStale = stale,
                snapshotRevision = snapshotRevision,
                onMutationStarted = onMutationStarted,
                onSettled = onLifecycleSettled
            )
            TransferSessionRemoveControl(
                remote = remote, transfer = transfer, snapshotStale = stale,
                mainView = mainView, onMutationStarted = onMutationStarted,
                onSettled = onLifecycleSettled,
                environmentLabel = removalEnvironmentLabel,
                snapshotRevision = snapshotRevision
            )
            if (expanded) {
                if (filesLoading) Text(tr("remote_screens.reading_remote_file_list", "Reading remote file list…"))
                if (filesError != null) Text(filesError, color = ChunksColors.Red)
                if (files != null) {
                    if (mainView && finishInOrderScope != null) RemoteFinishInOrderPanel(
                        remote = remote, transfer = transfer, scope = finishInOrderScope,
                        files = files, stale = stale,
                        onMutationStarted = onMutationStarted, onSettled = onLifecycleSettled)
                    TransferFilePager(
                        remote = remote, hash = transfer.hash, files = files,
                        snapshotStale = stale, mainView = mainView,
                        onMutationStarted = onMutationStarted,
                        onSettled = onLifecycleSettled
                    )
                }
            }
            }
        }
    }
}

@Composable
internal fun PlacesScreen(list: List<RemoteTransfer>, onUsePlace: (String) -> Unit) {
    val places = remember(list) { TransferCatalog.places(list) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ColoredPanel(tr("remote_screens.everything_has_a_place", "Everything has a place."),
                tr("remote_screens.these_paths_come_from_rtorrent_chunks_hasnt",
                    "These paths come from rTorrent. Chunks hasn't verified filesystem access to them."), Lilac)
        }
        item { LocalStoragePanel() }
        items(places, key = { it.first }) { place ->
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = ChunksColors.Surface)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(R.drawable.chunks_art_folder),
                            null, Modifier.size(40.dp))
                        Column(Modifier.weight(1f)) {
                            Text(place.first, fontWeight = FontWeight.Bold)
                            Text(place.second.toString() + if (place.second == 1) tr("common.transfer_2", " transfer") else tr("common.transfers_4", " transfers"),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    OutlinedButton(onClick = { onUsePlace(place.first) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        GlyphLabel(R.drawable.chunks_glyph_add, tr("remote_screens.use_in_add_preview", "Use in Add preview"))
                    }
                }
            }
        }
        if (places.isEmpty()) item { Text(tr("remote_screens.no_remote_locations_in_this_snapshot", "No remote locations in this snapshot.")) }
    }
}

@Composable
internal fun OrganizeScreen(
    list: List<RemoteTransfer>,
    scope: String,
    aliasStore: TransferAliasStore,
    aliasRevision: Int
) {
    val context = LocalContext.current
    val membershipStore = remember(context) { TransferCollectionStore(context) }
    val nameRegistry = remember(context) { CollectionNameRegistry(context) }
    var registeredNames by remember(nameRegistry, scope) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(nameRegistry, scope) {
        val loaded = if (scope.isBlank()) emptyList() else withContext(Dispatchers.IO) { nameRegistry.names(scope) }
        if (registeredNames == null) registeredNames = loaded
    }
    var manualQuery by remember(scope) { mutableStateOf("") }
    var selectedCollection by remember(scope) { mutableStateOf<String?>(null) }
    var collectionPage by remember(scope) { mutableStateOf(0) }
    val identities = remember(list) { list.mapTo(linkedSetOf()) { it.hash } }
    val membershipsByHash = rememberCollectionMemberships(membershipStore, scope, identities)
    val aliases = rememberRemoteTransferAliases(aliasStore, scope, identities, aliasRevision)
    // Counts apply only to this rTorrent view, including the parents of nested memberships.
    val manualCounts = remember(identities, membershipsByHash) {
        CollectionMembershipFilter.choices(identities.map { membershipsByHash?.get(it).orEmpty() })
    }
    // Apply collection membership before paging; never hide later eligible matches.
    val manualMatches = if (membershipsByHash == null || aliases == null) null else {
        rememberTransferInventorySearch(manualQuery, list.size,
            list, scope, aliases, selectedCollection, membershipsByHash) { checkActive ->
            val belongsToCollection = CollectionMembershipFilter.selection(selectedCollection)
            TransferCatalog.visible(list, manualQuery, TransferFilter.ALL, TransferOrder.NAME, checkActive = checkActive) {
                aliases[it.hash] ?: it.name
            }.filter { transfer ->
                checkActive()
                belongsToCollection(membershipsByHash[transfer.hash].orEmpty())
            }
        }
    }
    val pagedMatches = remember(manualMatches, collectionPage) {
        ManualCollectionPager.slice(manualMatches.orEmpty(), collectionPage)
    }
    val knownRemoteCollections = remember(manualCounts, registeredNames) {
        CollectionMembershipRules.ordered(registeredNames.orEmpty() + manualCounts.map { it.first })
    }
    val visibleCollectionCounts = remember(knownRemoteCollections, manualCounts) {
        knownRemoteCollections.map { name ->
            name to manualCounts.filter { it.first.equals(name, ignoreCase = true) }.sumOf { it.second }
        }
    }
    val (collections, examples) = remember(list) { TransferCatalog.organizationIdeas(list) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ColoredPanel(tr("remote_screens.chunks_has_ideas", "Chunks has ideas."),
                tr("remote_screens.local_filename_suggestions_only_no_media_is",
                    "Local filename suggestions only. No media is inspected, no remote paths are changed."), Coral)
        }
        item {
            Text(tr("common.your_collections", "Your collections"), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold)
            Text(tr("remote_screens.manual_device_local_memberships_a_transfer_may",
                "Manual, device-local memberships. A transfer may belong to several collections; no filenames, folders, rTorrent " +
                "categories or sharing change."),
                style = MaterialTheme.typography.bodySmall)
        }
        val names = registeredNames
        if (scope.isNotBlank() && names != null) item {
            CollectionNameManager(scope, nameRegistry, names) { registeredNames = it }
        }
        if (names != null && membershipsByHash != null && visibleCollectionCounts.isEmpty()) item {
            Text(tr("remote_screens.no_collections_yet_save_an_empty_name",
                "No collections yet. Save an empty name, or assign a transfer to a Collection."))
        }
        items(visibleCollectionCounts, key = { "manual-count-" + it.first }) { (name, count) ->
            FilterChip(
                selected = selectedCollection?.equals(name, ignoreCase = true) == true,
                onClick = {
                    selectedCollection = if (selectedCollection == name) null else name
                    collectionPage = 0
                },
                label = { Text(tr("remote_screens.transfer",
                    "{name} · {count} {count, plural, one {transfer} other {transfers}}",
                    name, count)) },
                modifier = Modifier.heightIn(min = 48.dp)
            )
        }
        if (selectedCollection != null) item {
            Text(tr("remote_screens.showing_only_in_this_client_view_a",
                "Showing only {selectedCollection} in this client view. A saved Collection may have no members in the loaded view.",
                selectedCollection),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { selectedCollection = null; collectionPage = 0 },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("remote_screens.show_all_collections", "Show all collections")) }
        }
        item {
            ClearableTransferSearchField(
                value = manualQuery, onValueChange = { manualQuery = it; collectionPage = 0 },
                label = tr("remote_screens.find_a_transfer_to_organize", "Find a transfer to organize")
            )
            if (manualMatches == null) TransferSearchPending()
            else Text(tr("remote_screens.found_matching_transfers_in_the_loaded_client",
                "Found {totalMatches} matching transfers in the loaded client view and selected collection. Page {pageIndex} of " +
                "{totalPages}.",
                pagedMatches.totalMatches, (pagedMatches.pageIndex + 1), pagedMatches.totalPages),
                style = MaterialTheme.typography.bodySmall)
            if (pagedMatches.totalPages > 1) {
                // Full-width controls survive narrow displays and 200% text.
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(
                            onClick = { collectionPage = (pagedMatches.pageIndex - 1).coerceAtLeast(0) },
                            enabled = pagedMatches.hasPrevious,
                            modifier = place
                        ) { Text(tr("common.previous_page", "Previous page")) }
                        OutlinedButton(
                            onClick = { collectionPage = pagedMatches.pageIndex + 1 },
                            enabled = pagedMatches.hasNext,
                            modifier = place
                        ) { Text(tr("common.next_page", "Next page")) }
                    }
                }
            }
        }
        if (scope.isNotBlank()) {
            items(pagedMatches.items, key = { "manual-edit-" + it.hash }) { transfer ->
                val alias = aliases?.get(transfer.hash)
                if (alias != null && alias != transfer.name) {
                    Text(tr("remote_screens.original_torrent_title", "Original torrent title: {transferName}", transfer.name),
                        style = MaterialTheme.typography.bodySmall)
                }
                TransferCollectionEditor(
                    transfer.copy(name = alias ?: transfer.name), scope, membershipStore,
                    availableCollections = knownRemoteCollections
                ) { confirmed ->
                    registeredNames = nameRegistry.registerConfirmedNames(scope, confirmed)
                }
            }
        }
        item { Text(tr("remote_screens.discovered_collections", "Discovered collections"), style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold) }
        if (collections.isEmpty()) item {
            Text(tr("remote_screens.no_obvious_collections_yet_chunks_will_learn",
                "No obvious collections yet. Chunks will learn from explicit choices in a future release."))
        }
        items(collections, key = { it.first }) { entry ->
            Card(colors = CardDefaults.cardColors(containerColor = Lilac),
                shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text(entry.first, fontWeight = FontWeight.Bold)
                    Text(tr("remote_screens.possible_matches_no_folders_created",
                        "{second} possible matches · no folders created",
                        entry.second.toString()),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item { Text(tr("remote_screens.why_these_suggestions", "Why these suggestions?"), style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold) }
        items(examples, key = { it.first.hash }) { (transfer, idea) ->
            Card(colors = CardDefaults.cardColors(containerColor = ChunksColors.Surface),
                shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(transfer.name, fontWeight = FontWeight.SemiBold, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    Text(tr("remote_screens.category_hint",
                        "{category} · {confidence}% category hint",
                        idea.category + (idea.collection?.let { " · " + it } ?: ""), idea.confidence.toString()),
                        color = Blue, style = MaterialTheme.typography.bodySmall)
                    Text(idea.reasons.joinToString(". "), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
internal fun ServerScreen(
    version: String, displayedView: String, requestedView: String, onRequestedView: (String) -> Unit,
    loading: Boolean, stale: Boolean, count: Int,
    credentialNotice: String?, savedLoginPresent: Boolean, onForgetLogin: () -> Unit,
    onRefresh: () -> Unit, onDisconnect: () -> Unit,
    onSeedingRules: () -> Unit = {},
    /** Exact server environment label, so the view choice states its scope. */
    environmentLabel: String = tr("common.this_remote_client", "this remote client")
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(tr("remote_screens.connection_settings",
                "Connection settings · {removePrefix}",
                environmentLabel.withoutRemotePrefix()),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text(tr("remote_screens.rtorrent_last_known_list_refresh_needed",
                "rTorrent {version}{stale, select, yes { · last known list (refresh needed)} other { · connected session}}",
                version, stale),
                style = MaterialTheme.typography.bodySmall)
        }
        item {
            Text(tr("remote_screens.client_view", "Client view"), style = MaterialTheme.typography.titleLarge)
            SettingScopeNote(environmentLabel)
            Text(tr("remote_screens.different_rtorrent_clients_organize_views_differently_ch",
                "Different rTorrent clients organize views differently. Chunks never assumes the current view covers every torrent."),
                style = MaterialTheme.typography.bodySmall)
        }
        item {
            FlowRow(modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (view in listOf("main", "default", "started", "stopped")) {
                    FilterChip(selected = requestedView == view,
                        onClick = { onRequestedView(view) },
                        label = { Text(view) }, modifier = Modifier.heightIn(min = 48.dp))
                }
            }
        }
        item {
            Text(tr("remote_screens.showing_transfers_from_stale_snapshot",
                "Showing {count} transfers from '{displayedView}'{stale, select, yes { · stale snapshot} other {}}",
                count, displayedView, stale),
                style = MaterialTheme.typography.bodyMedium)
        }
        item {
            Button(onClick = onRefresh, enabled = !loading, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
                Text(if (loading) tr("common.refreshing", "Refreshing…") else tr("remote_screens.load_selected_view", "Load selected view"))
            }
        }
        if (savedLoginPresent) item {
            val confirmSensitive = rememberSensitiveActionGate()
            OutlinedButton(onClick = { confirmSensitive(tr("remote_screens.forget_all_saved_logins", "Forget all saved logins"), onForgetLogin) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("remote_screens.forget_all_saved_logins", "Forget all saved logins"))
            }
        }
        if (credentialNotice != null) item {
            Text(credentialNotice, style = MaterialTheme.typography.bodySmall)
        }
        item {
            OutlinedButton(onClick = onSeedingRules, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
                Text(tr("common.seeding_rules", "Seeding rules…"))
            }
        }
        item {
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
                Text(tr("remote_screens.disconnect", "Disconnect"))
            }
        }
        item {
            Text(tr("remote_screens.the_current_connection_remains_in_memory_unless",
                "The current connection remains in memory. Unless opted out, the remote login is encrypted on this device for later " +
                "reconnection. Torrent operations remain separately confirmed."),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ColoredPanel(
    title: String, message: String, color: Color, titleAsHeading: Boolean = false
) {
    Card(shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = color)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Black, color = Ink,
                modifier = Modifier.semantics { if (titleAsHeading) heading() })
            Text(message, style = MaterialTheme.typography.bodyMedium, color = Ink)
        }
    }
}

/**
 * Preserve an honest entire rate label at 320dp and 200% font size.
 * This is a presentation decision only: rates and the server scope are
 * computed by the existing observation model, and no action is dispatched.
 */
@Composable
internal fun RemoteRateStatTiles(
    download: RemoteRateSubtotal,
    upload: RemoteRateSubtotal,
    started: Int
) {
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 380.dp || scale >= 1.5f) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile(tr("common.down", "Down"), download.tileLabel(), Lilac, Modifier.fillMaxWidth())
                StatTile(tr("common.up", "Up"), upload.tileLabel(), Coral, Modifier.fillMaxWidth())
                StatTile(tr("common.start_set", "Start set"), started.toString(), Lime, Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile(tr("common.down", "Down"), download.tileLabel(), Lilac, Modifier.weight(1f))
                StatTile(tr("common.up", "Up"), upload.tileLabel(), Coral, Modifier.weight(1f))
                StatTile(tr("common.start_set", "Start set"), started.toString(), Lime, Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun StatTile(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Card(modifier = modifier, shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = color)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = Ink)
            // Unknown/partial rate labels must remain readable, including 200% text.
            Text(value, style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold, color = Ink)
        }
    }
}

@Composable
/** A failure the user should read before retrying. */
internal fun Notice(title: String, message: String) =
    ChunksBanner(title, message, ChunksTone.ERROR, Modifier.padding(horizontal = 2.dp))

/** The expanded card's own file list, already read for this exact job, also tells its media type. */
@Composable
private fun RemoteCardFileEvidence(environmentId: String?, transfer: RemoteTransfer, files: List<RemoteFile>) {
    val key = rememberRemoteTransferKey(environmentId, transfer.hash)
    val hints = remember(files) { files.map { io.github.gamesbyian.chunks.media.MediaFileHint(it.path, it.sizeBytes.takeIf { s -> s >= 0 }) } }
    io.github.gamesbyian.chunks.media.OfferShownFileEvidence(key, transfer.name, hints)
}

@Composable
private fun BiglyManageActions(enabled: Boolean, open: (BiglyAccount.Panel) -> Unit) {
    Text(tr("remote_screens.each_review_reconnects_and_checks_this_accounts",
        "Each review reconnects and checks this account’s inventory first."), style = MaterialTheme.typography.bodySmall)
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { open(BiglyAccount.Panel.LIMITS) }, enabled = enabled, modifier = place) {
            Text(tr("remote_screens.review_biglybt_settings", "Review BiglyBT settings"))
        }
        OutlinedButton(onClick = { open(BiglyAccount.Panel.ORDER) }, enabled = enabled, modifier = place) {
            Text(tr("remote_screens.review_biglybt_queue_order", "Review BiglyBT queue order"))
        }
    }
}
