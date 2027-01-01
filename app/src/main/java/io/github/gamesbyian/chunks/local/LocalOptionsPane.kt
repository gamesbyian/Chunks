package io.github.gamesbyian.chunks.local

import io.github.gamesbyian.chunks.snapshotPriorities
import io.github.gamesbyian.chunks.currentExport
import io.github.gamesbyian.chunks.magnetRow
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.layout.ColumnScope
import io.github.gamesbyian.chunks.R
import android.net.Uri
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.AppNotificationOptions
import io.github.gamesbyian.chunks.AppThemeOptions
import io.github.gamesbyian.chunks.BatchMagnetExportPanel
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.ChunksSwitch
import io.github.gamesbyian.chunks.ClearableTransferSearchField
import io.github.gamesbyian.chunks.ClientSettings
import io.github.gamesbyian.chunks.ClipboardPrefillToggle
import io.github.gamesbyian.chunks.CollectionNameManager
import io.github.gamesbyian.chunks.CollectionNameRegistry
import io.github.gamesbyian.chunks.DevicePreferences
import io.github.gamesbyian.chunks.DevicePreferencesPanel
import io.github.gamesbyian.chunks.DiagnosticSummaryPanel
import io.github.gamesbyian.chunks.DisplayOption
import io.github.gamesbyian.chunks.DisplayOptionsCard
import io.github.gamesbyian.chunks.DownloadSignInOptions
import io.github.gamesbyian.chunks.DownloadsPublicationHistoryPanel
import io.github.gamesbyian.chunks.ExternalAddSource
import io.github.gamesbyian.chunks.FinishInOrderController
import io.github.gamesbyian.chunks.FinishInOrderStore
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.InterfaceColourOptions
import io.github.gamesbyian.chunks.LOCAL_ENVIRONMENT_LABEL
import io.github.gamesbyian.chunks.LanguageOptions
import io.github.gamesbyian.chunks.LocalAnonymousModeOptions
import io.github.gamesbyian.chunks.LocalArchiveOptions
import io.github.gamesbyian.chunks.LocalCompletionAutomationOptions
import io.github.gamesbyian.chunks.LocalConnectionPresetOptions
import io.github.gamesbyian.chunks.LocalDataBudgetOptions
import io.github.gamesbyian.chunks.LocalDeviceInventory
import io.github.gamesbyian.chunks.LocalDownloadPlace
import io.github.gamesbyian.chunks.LocalDownloadPlaces
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.LocalMutationFence
import io.github.gamesbyian.chunks.LocalNamesReviewPanel
import io.github.gamesbyian.chunks.LocalOptionsShortcut
import io.github.gamesbyian.chunks.LocalOptionsShortcutResults
import io.github.gamesbyian.chunks.LocalPeerBlocklistOptions
import io.github.gamesbyian.chunks.LocalPeerExchangeOptions
import io.github.gamesbyian.chunks.LocalPeerFilterOverrides
import io.github.gamesbyian.chunks.LocalPeerListenPortOptions
import io.github.gamesbyian.chunks.LocalPeerProxyOptions
import io.github.gamesbyian.chunks.LocalPeerTransportOptions
import io.github.gamesbyian.chunks.LocalQueueActivityOptions
import io.github.gamesbyian.chunks.LocalRequestedClientSetting
import io.github.gamesbyian.chunks.LocalSpaceGuardOptions
import io.github.gamesbyian.chunks.LocalSpeedLimits
import io.github.gamesbyian.chunks.LocalStoppedSwarmOption
import io.github.gamesbyian.chunks.LocalStoragePanel
import io.github.gamesbyian.chunks.LocalTrackerPolicyOptions
import io.github.gamesbyian.chunks.LocalTransferConditionOptions
import io.github.gamesbyian.chunks.LocalTransferHealthExportPanel
import io.github.gamesbyian.chunks.LocalVpnRequiredOptions
import io.github.gamesbyian.chunks.LocalWatchedFolderPanel
import io.github.gamesbyian.chunks.LocalWebSeedLimitOptions
import io.github.gamesbyian.chunks.LocalZipInterruptedExtractions
import io.github.gamesbyian.chunks.NamingOptionsCard
import io.github.gamesbyian.chunks.OfflineHelpPanel
import io.github.gamesbyian.chunks.OptionsCategory
import io.github.gamesbyian.chunks.OptionsCategoryCard
import io.github.gamesbyian.chunks.OptionsCategoryTitle
import io.github.gamesbyian.chunks.OptionsSettingsGroup
import io.github.gamesbyian.chunks.OriginalTorrentHandling
import io.github.gamesbyian.chunks.OriginalTorrentHandlingChoice
import io.github.gamesbyian.chunks.OriginalTorrentHandlingStore
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.PortableSettingsFilePanel
import io.github.gamesbyian.chunks.ProjectReleaseNotes
import io.github.gamesbyian.chunks.ReloadedAfterPreferenceChange
import io.github.gamesbyian.chunks.RemoteInventoryRefreshOptions
import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.SavedClientSettingsResults
import io.github.gamesbyian.chunks.SavedClientSettingsShortcut
import io.github.gamesbyian.chunks.SelectableMessage
import io.github.gamesbyian.chunks.SessionStatisticsPanel
import io.github.gamesbyian.chunks.SettingScopeNote
import io.github.gamesbyian.chunks.SettingsCard
import io.github.gamesbyian.chunks.TransferActionHistoryOptions
import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.WebProxyOptions
import io.github.gamesbyian.chunks.WhatsNewPanel
import io.github.gamesbyian.chunks.category
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.label
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.shortcut
import io.github.gamesbyian.chunks.snapshots.AndroidSnapshotRestoreJournalStore
import io.github.gamesbyian.chunks.snapshots.LocalBep52Restore
import io.github.gamesbyian.chunks.snapshots.LocalInventorySnapshotPanel
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotPriorityRestore
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestoreFingerprint
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestorePreviewPanel
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities
import io.github.gamesbyian.chunks.snapshots.SnapshotLocalBatchRestoreV1
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotRestorePreviewV1
import io.github.gamesbyian.chunks.snapshots.SnapshotSettingsCapture
import io.github.gamesbyian.chunks.snapshots.SnapshotVerifiedTorrentDocumentV1
import io.github.gamesbyian.chunks.snapshots.applyLocalSnapshotAlias
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the Options destination can lead. A null route has no entry. */
internal class LocalOptionsRoutes(
    val onSeedingRules: (() -> Unit)?,
    val onSmartRouting: (() -> Unit)?,
    val onDiscover: (() -> Unit)?,
    val onReviewFolderTorrent: ((ExternalAddSource.TorrentDocument) -> Unit)?,
    val onMediaSettings: (() -> Unit)?,
    val onCreateTorrent: (() -> Unit)?,
    val onZipReview: (() -> Unit)?,
    val onCombined: (() -> Unit)?,
    val onConnections: (() -> Unit)?,
    val onRemoteClientSettings: (() -> Unit)?,
    val savedClientSettings: List<SavedClientSettingsShortcut>,
    val onSavedClientSettings: ((String) -> Unit)?,
    val remoteEnvironmentLabel: String?,
    val onRemotePlaces: (() -> Unit)?,
    val onRemoteOrganize: (() -> Unit)?,
    val onRemoteNames: (() -> Unit)?,
    val onRemoteSnapshot: (() -> Unit)?,
    val onOpenAdd: (() -> Unit)?,
    /** Without an Add route of its own, the screen opens Add where it is. */
    val showAddHere: () -> Unit
)

/** The Options destination, emitted into the screen's scrolling column. */
@Composable
internal fun ColumnScope.LocalOptionsPane(
    routes: LocalOptionsRoutes,
    actions: LocalActionState,
    sourceRead: LocalSourceRead,
    sourceReading: Boolean,
    reviews: LocalSnapshotReviews,
    pendingState: MutableState<PendingLocalAdd?>,
    deviceSettings: LocalDeviceSettings,
    optionsNavigation: LocalOptionsNavigation,
    scrollTargets: LocalScrollTargets,
    toolReturnTargets: LocalToolReturnTargets,
    scrollState: ScrollState,
    revealSnapshotReview: suspend () -> Unit,
    releaseIncomingTorrent: () -> Unit,
    inventory: LocalDeviceInventory,
    inventoryStale: Boolean,
    displayedTransfers: List<LocalTransferStatus>,
    place: LocalDownloadPlace?,
    aliasStore: TransferAliasStore,
    aliasRevisionState: MutableState<Int>,
    nameRegistry: CollectionNameRegistry,
    registeredNamesState: MutableState<List<String>>,
    finishInOrderStore: FinishInOrderStore,
    showLocalToolsState: MutableState<Boolean>,
    resumeTick: Int
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val requestedClientSetting = LocalRequestedClientSetting.current
    val onSeedingRules = routes.onSeedingRules
    val onSmartRouting = routes.onSmartRouting
    val onDiscover = routes.onDiscover
    val onReviewFolderTorrent = routes.onReviewFolderTorrent
    val onMediaSettings = routes.onMediaSettings
    val onCreateTorrent = routes.onCreateTorrent
    val onZipReview = routes.onZipReview
    val onCombined = routes.onCombined
    val onConnections = routes.onConnections
    val onRemoteClientSettings = routes.onRemoteClientSettings
    val savedClientSettings = routes.savedClientSettings
    val onSavedClientSettings = routes.onSavedClientSettings
    val remoteEnvironmentLabel = routes.remoteEnvironmentLabel
    val onRemotePlaces = routes.onRemotePlaces
    val onRemoteOrganize = routes.onRemoteOrganize
    val onRemoteNames = routes.onRemoteNames
    val onRemoteSnapshot = routes.onRemoteSnapshot
    val onOpenAdd = routes.onOpenAdd
    var localOptionsSearch by optionsNavigation.search
    val optionsCategory by optionsNavigation.category
    var optionsLaunchError by optionsNavigation.launchError
    var showLocalTools by showLocalToolsState
    var aliasRevision by aliasRevisionState
    var registeredNames by registeredNamesState
    var message by actions.messageState
    val busy by actions.busyState
    val noteProblem: (String) -> Unit = actions::noteProblem
    var pending by pendingState
    val transfers = inventory.frame.entries
    val dht = deviceSettings.dht
    val dhtSaving = deviceSettings.dhtSaving
    val dhtError = deviceSettings.dhtError
    val clipboardPrefillOn = deviceSettings.clipboardPrefillOn
    val clipboardPrefillSaving = deviceSettings.clipboardPrefillSaving
    val clipboardPrefillError = deviceSettings.clipboardPrefillError
        // App-wide settings live behind a real Options destination.
        optionsCategory?.let { OptionsCategoryTitle(it, Modifier.padding(top = 12.dp)
            .bringIntoViewRequester(scrollTargets.optionsRequester)) }
        if (optionsCategory != null) OutlinedButton(onClick = optionsNavigation::returnToIndex,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_engine_screen.all_options", "All options")) }
        ClearableTransferSearchField(value = localOptionsSearch, onValueChange = { localOptionsSearch = it },
            // The Options root names itself once (MainActivity's section pane title);
            // a second "Options" pane here made TalkBack/tests see two panes.
            label = tr("local_engine_screen.search_options", "Search options"), modifier = Modifier.bringIntoViewRequester(scrollTargets.optionsRequester))
        optionsLaunchError?.let {
            SelectableMessage(it, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        }
        val (matchingCategories, matchingShortcuts) = remember(localOptionsSearch) {
            if (localOptionsSearch.isBlank()) OptionsCategory.entries to emptyList()
            else {
                val query = LocalSearchQuery(localOptionsSearch, LocalSearchQuery.Domain.OPTIONS)
                OptionsCategory.entries.filter { it.matches(query) } to LocalOptionsShortcut.search(localOptionsSearch, query)
            }
        }
        if (optionsNavigation.showsIndex()) {
            matchingCategories.forEach { category ->
                OptionsCategoryCard(category) {
                    when (category) {
                        OptionsCategory.CONNECTIONS -> onConnections?.invoke()
                        OptionsCategory.ARTWORK -> onMediaSettings?.invoke()
                        else -> optionsNavigation.openCategory(category)
                    }
                }
            }
        }
        val privacyControlsHosted = io.github.gamesbyian.chunks.privacy.LocalPrivacyControls.current != null
        if (localOptionsSearch.isNotBlank()) {
            // Only entries whose screen or panel exists here; a result never changes a value.
            val results = matchingShortcuts.filter {
                when (it.shortcut) {
                    LocalOptionsShortcut.SEEDING_RULES -> onSeedingRules != null
                    LocalOptionsShortcut.MEDIA -> onMediaSettings != null
                    LocalOptionsShortcut.CREATE_TORRENT -> onCreateTorrent != null
                    LocalOptionsShortcut.ZIP_REVIEW -> onZipReview != null
                    LocalOptionsShortcut.DISCOVER -> onDiscover != null
                    LocalOptionsShortcut.WATCHED_FOLDER -> onReviewFolderTorrent != null
                    LocalOptionsShortcut.PRIVACY, LocalOptionsShortcut.DOWNLOAD_EXPORT_RECEIPTS -> privacyControlsHosted
                    LocalOptionsShortcut.CONNECTIONS, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS -> onConnections != null
                    LocalOptionsShortcut.SERVER_PLACES -> onRemotePlaces != null
                    LocalOptionsShortcut.SERVER_ORGANIZE -> onRemoteOrganize != null
                    LocalOptionsShortcut.SERVER_NAMES -> onRemoteNames != null
                    LocalOptionsShortcut.SERVER_BACKUP -> onRemoteSnapshot != null
                    else -> true
                }
            }
            val clientMatch = results.any { it.shortcut == LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS }
            val savedSettingsResults = if (onSavedClientSettings == null) emptyList() else savedClientSettings
                .filter { it.matches(localOptionsSearch, clientMatch) }
            if (results.isEmpty() && savedSettingsResults.isEmpty() && matchingCategories.isEmpty())
                Text(tr("local_engine_screen.no_matching_option_clear_search_to_see",
                    "No matching option. Clear search to see all settings and tools."),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
            LocalOptionsShortcutResults(results) { shortcut ->
                val external = shortcut in setOf(LocalOptionsShortcut.CONNECTIONS, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS,
                    LocalOptionsShortcut.SEEDING_RULES, LocalOptionsShortcut.MEDIA,
                    LocalOptionsShortcut.CREATE_TORRENT, LocalOptionsShortcut.ZIP_REVIEW,
                    LocalOptionsShortcut.DISCOVER,
                    LocalOptionsShortcut.DOWNLOAD_LOCATION, LocalOptionsShortcut.FINISH_IN_ORDER, LocalOptionsShortcut.SERVER_PLACES,
                    LocalOptionsShortcut.SERVER_ORGANIZE, LocalOptionsShortcut.SERVER_NAMES,
                    LocalOptionsShortcut.SERVER_BACKUP)
                if (!external || shortcut in setOf(LocalOptionsShortcut.SEEDING_RULES,
                        LocalOptionsShortcut.CREATE_TORRENT, LocalOptionsShortcut.ZIP_REVIEW, LocalOptionsShortcut.DISCOVER))
                    optionsNavigation.openCategory(shortcut.category,
                        resetScroll = shortcut != LocalOptionsShortcut.COLLECTION_NAMES)
                when (shortcut) {
                    LocalOptionsShortcut.SEEDING_RULES -> onSeedingRules?.invoke()
                    LocalOptionsShortcut.MEDIA -> onMediaSettings?.invoke()
                    LocalOptionsShortcut.CONNECTIONS -> onConnections?.invoke()
                    LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS -> {
                        requestedClientSetting.value = ClientSettings.destination(localOptionsSearch)
                        (onRemoteClientSettings ?: onConnections)?.invoke()
                    }
                    LocalOptionsShortcut.SERVER_PLACES -> onRemotePlaces?.invoke()
                    LocalOptionsShortcut.SERVER_ORGANIZE -> onRemoteOrganize?.invoke()
                    LocalOptionsShortcut.SERVER_NAMES -> onRemoteNames?.invoke()
                    LocalOptionsShortcut.TRANSFER_NAMES, LocalOptionsShortcut.APP_THEME, LocalOptionsShortcut.LANGUAGE, LocalOptionsShortcut.CLIENT_COLOURS,
                    LocalOptionsShortcut.TRANSFER_CARDS, LocalOptionsShortcut.NAVIGATION_FOOTER, LocalOptionsShortcut.INTERFACE_COLOURS -> Unit // Opens Appearance, where they live.
                    LocalOptionsShortcut.SERVER_BACKUP -> onRemoteSnapshot?.invoke()
                    LocalOptionsShortcut.CREATE_TORRENT -> onCreateTorrent?.invoke()
                    LocalOptionsShortcut.ZIP_REVIEW -> onZipReview?.invoke()
                    LocalOptionsShortcut.DISCOVER -> onDiscover?.invoke()
                    LocalOptionsShortcut.WATCHED_FOLDER -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.watchedFolderRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.STORAGE_AND_DATA -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.storageLimitsRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.TRANSFER_CONDITIONS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.transferConditionsRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.DHT -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.dhtRequester.bringIntoView() }
                    LocalOptionsShortcut.CLIPBOARD_PREFILL -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }; scrollTargets.clipboardRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_EXCHANGE -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.exchangeRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_TRANSPORTS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.transportRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.WEB_SEED_LIMIT -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.webSeedRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.TRACKER_POLICY -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }; scrollTargets.trackerRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_LISTEN_PORT -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.listenPortRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_BLOCKLIST, LocalOptionsShortcut.PEER_PROXY, LocalOptionsShortcut.VPN_REQUIRED,
                    LocalOptionsShortcut.ANONYMOUS_MODE, LocalOptionsShortcut.DOWNLOAD_SIGNINS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }; scrollTargets.blocklistRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.DOWNLOAD_LOCATION, LocalOptionsShortcut.FINISH_IN_ORDER -> {
                        // These controls still live with the existing Add workflow.
                        // Navigating cannot authorize or submit a transfer.
                        if (onOpenAdd != null) onOpenAdd.invoke()
                        else routes.showAddHere()
                    }
                    LocalOptionsShortcut.AUTOMATION -> Unit
                    LocalOptionsShortcut.QUEUE_ACTIVITY -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.queueRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.SPEED_LIMITS, LocalOptionsShortcut.CONNECTION_PRESET ->
                        scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.speedRequester.bringIntoView() }
                    LocalOptionsShortcut.PRIVACY -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.privacyRequester.bringIntoView() }
                    LocalOptionsShortcut.REMOTE_INVENTORY_REFRESH -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.remoteInventoryRefreshRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.COMMAND_HISTORY -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.actionHistoryRequester.bringIntoView() }
                    LocalOptionsShortcut.SNAPSHOT_RESTORE -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.restoreRequester.bringIntoView() }
                    LocalOptionsShortcut.DEVICE_PREFERENCES -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.devicePreferencesRequester.bringIntoView() }
                    LocalOptionsShortcut.EXPORTS -> { showLocalTools = true; scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.exportsRequester.bringIntoView() } }
                    LocalOptionsShortcut.COLLECTION_NAMES -> {
                        focusManager.clearFocus()
                        optionsNavigation.requestCollectionNames()
                    }
                    LocalOptionsShortcut.AUTOMATIC_ARCHIVES -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.archiveRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.SWARM_COMPARISON -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.swarmRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.DOWNLOAD_EXPORT_RECEIPTS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.downloadReceiptsRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.ORIGINAL_TORRENT_FILES -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.originalFilesRequester.bringIntoView() }
                }
            }
            if (onSavedClientSettings != null) SavedClientSettingsResults(savedSettingsResults) { profileId ->
                requestedClientSetting.value = ClientSettings.destination(localOptionsSearch)
                onSavedClientSettings(profileId)
            }
        }
        // Search is a filtered destination view: unrelated settings and their
        // duplicate headings must not remain below matching shortcut cards.
        // Clearing search restores the existing controls without saving new state.
        // Keep long-lived, process-memory-only review state (notably snapshot
        // comparisons) composed while filtering. Only the presentation and
        // accessibility tree are hidden; searching never destroys a draft.
        Column(
            modifier = Modifier.fillMaxWidth().then(if (localOptionsSearch.isBlank() && optionsCategory != null) Modifier
                else Modifier.height(0.dp).clipToBounds().focusProperties { canFocus = false }
                    .clearAndSetSemantics { })
        ) {
        OptionsSettingsGroup(optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
        if (optionsCategory == OptionsCategory.DOWNLOADS)
SettingsCard {
            LocalArchiveOptions(Modifier.bringIntoViewRequester(scrollTargets.archiveRequester),
                reviewVisible = { localOptionsSearch.isBlank() })
}
        if (remoteEnvironmentLabel != null && onRemotePlaces != null &&
            onRemoteOrganize != null && onRemoteNames != null && onRemoteSnapshot != null) {
            // The local Options route is independently privacy-gated from
            // remote profiles. Do not speak the server host/username here.
SettingsCard {
            Text(tr("local_engine_screen.connected_remote_client_tools", "Connected remote client tools"), style = MaterialTheme.typography.titleMedium)
            Text(tr("local_engine_screen.these_tools_operate_only_on_the_currently",
                "These tools operate only on the currently authenticated remote client. Opening a tool does not submit an Add or " +
                "change any torrent."),
                style = MaterialTheme.typography.bodySmall)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = onRemotePlaces,
                    modifier = place) {
                    GlyphLabel(R.drawable.chunks_glyph_folder, tr("common.remote_folders_destinations", "Remote folders & destinations"))
                }
                OutlinedButton(onClick = onRemoteOrganize,
                    modifier = place) {
                    GlyphLabel(R.drawable.chunks_glyph_collection, tr("common.remote_collections", "Remote collections"))
                }
            }
}
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.APPEARANCE && localOptionsSearch.isBlank()) {
        if (remoteEnvironmentLabel != null && onRemoteNames != null) {
            OutlinedButton(onClick = onRemoteNames,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_rename, tr("common.remote_transfer_names", "Remote transfer names"))
            }
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
        if (remoteEnvironmentLabel != null && onRemoteSnapshot != null) {
            OutlinedButton(onClick = onRemoteSnapshot,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_save, tr("common.remote_inventory_backup", "Remote inventory backup"))
            }
        }
        } // server tools remain scoped to the authenticated account
        OptionsSettingsGroup(optionsCategory == OptionsCategory.SEEDING && localOptionsSearch.isBlank()) {
        if (onSeedingRules != null) OutlinedButton(onClick = onSeedingRules,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).bringIntoViewRequester(toolReturnTargets.seedingReturnIntoView).focusRequester(toolReturnTargets.seedingFocus)) {
            GlyphLabel(R.drawable.chunks_glyph_speed, tr("common.seeding_rules", "Seeding rules…"))
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.PRIVACY && localOptionsSearch.isBlank()) {
        io.github.gamesbyian.chunks.privacy.LocalPrivacyControls.current?.let { controls ->
            Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.privacyRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) { controls() }
        }
SettingsCard {
        RemoteInventoryRefreshOptions(Modifier.bringIntoViewRequester(scrollTargets.remoteInventoryRefreshRequester))
}
SettingsCard {
        TransferActionHistoryOptions(Modifier.bringIntoViewRequester(scrollTargets.actionHistoryRequester))
}
        // Settings first, then occasional tools: the person looking for a
        // speed limit does not have to scroll past snapshot and export panels.
SettingsCard {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .bringIntoViewRequester(scrollTargets.dhtRequester)
            .toggleable(value = dht, enabled = !dhtSaving, role = Role.Switch,
                onValueChange = deviceSettings::requestDht), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("local_engine_screen.find_peers_without_trackers_dht", "Find peers without trackers (DHT)"))
                Text(tr("local_engine_screen.needed_for_most_magnet_links_off_by",
                    "Needed for most magnet links. Off by default: when on, this device's IP address is shared with the public DHT " +
                    "network."),
                    style = MaterialTheme.typography.bodySmall)
                SettingScopeNote(LOCAL_ENVIRONMENT_LABEL)
                if (dhtSaving) Text(tr("local_engine_screen.applying_dht_setting", "Applying DHT setting…"), style = MaterialTheme.typography.bodySmall)
                dhtError?.let { SelectableMessage(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error) }
            }
            ChunksSwitch(identity = "dht", checked = dht, enabled = !dhtSaving, onCheckedChange = null)
        }
}
        // Clipboard suggestions can only fill an empty foreground Add draft.
        // The durable preference is configured here in Options, not on each Add.
        SettingsCard(Modifier.bringIntoViewRequester(scrollTargets.clipboardRequester)) {
            clipboardPrefillOn?.let { current ->
                ClipboardPrefillToggle(checked = current,
                    enabled = !clipboardPrefillSaving, onChange = deviceSettings::setClipboardPrefill)
                Text(tr("local_engine_screen.only_when_add_opens_in_the_foreground",
                    "Only when Add opens in the foreground with an empty source. A suggestion remains a draft and cannot start a " +
                    "transfer."),
                    style = MaterialTheme.typography.bodySmall)
            }
            clipboardPrefillError?.let {
                SelectableMessage(it, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        // F04.12: an opt-in blocklist from a file the person chooses.
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.blocklistRequester),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsCard { LocalPeerBlocklistOptions() }
            SettingsCard { LocalPeerFilterOverrides() }
            SettingsCard { LocalPeerProxyOptions() }
            SettingsCard { WebProxyOptions() }
            SettingsCard { LocalVpnRequiredOptions() }
            ReloadedAfterPreferenceChange {
            SettingsCard { LocalAnonymousModeOptions() }
            SettingsCard { LocalTrackerPolicyOptions(Modifier.bringIntoViewRequester(scrollTargets.trackerRequester)) }
            SettingsCard { LocalPeerExchangeOptions(Modifier.bringIntoViewRequester(scrollTargets.exchangeRequester)) }
            SettingsCard { LocalPeerTransportOptions(Modifier.bringIntoViewRequester(scrollTargets.transportRequester)) }
            SettingsCard { LocalWebSeedLimitOptions(Modifier.bringIntoViewRequester(scrollTargets.webSeedRequester)) }
            SettingsCard { LocalPeerListenPortOptions(Modifier.bringIntoViewRequester(scrollTargets.listenPortRequester)) }
            }
            SettingsCard { DownloadSignInOptions(showSiteCopy = { localOptionsSearch.isBlank() }) }
        }
        } // privacy and network
        OptionsSettingsGroup(optionsCategory == OptionsCategory.SEEDING && localOptionsSearch.isBlank()) {
            Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.speedRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ReloadedAfterPreferenceChange {
                    SettingsCard { LocalSpeedLimits() }
                    SettingsCard { LocalConnectionPresetOptions(reviewVisible = { localOptionsSearch.isBlank() }) }
                    SettingsCard { LocalQueueActivityOptions(Modifier.bringIntoViewRequester(scrollTargets.queueRequester)) }
                }
            }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
            ResponsiveActionGroup(maxColumns = 2) { place ->
                if (onOpenAdd != null) OutlinedButton(onClick = onOpenAdd,
                    modifier = place) { GlyphLabel(R.drawable.chunks_glyph_folder, tr("local_engine_screen.download_location_and_save_to",
                        "Download location and Save to…")) }
                if (onSmartRouting != null) OutlinedButton(onClick = onSmartRouting,
                    modifier = place
                        .testTag("chunks.options.smart_routing")) { GlyphLabel(R.drawable.chunks_glyph_connections, tr("local_engine_screen.smart_routing",
                            "Smart Routing…")) }
            }
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.restoreRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        var bep52Notice by remember(place) { mutableStateOf<String?>(null) }
        bep52Notice?.let { Text(it) }
        LocalSnapshotRestorePreviewPanel(
            transfers = transfers,
            restorePlace = place,
            onBep52Alias = { review ->
                val engine = LocalEngineHolder.current()
                if (engine == null || busy || sourceReading || inventoryStale || !inventory.confirmed ||
                    !LocalMutationFence.revision.isCurrent(review.generation) || pending != null ||
                    transfers.map(SnapshotRestorePreviewV1::observe) != review.inventory) {
                    bep52Notice = tr("local_engine_screen.the_transfer_list_changed_compare_the_snapshot",
                        "The transfer list changed. Compare the snapshot again.")
                } else actions.mutate {
                    val saved = withContext(Dispatchers.IO) {
                        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                        try {
                            LocalBep52Restore.applyAlias(review, engine,
                                { job?.isActive == true && LocalEngineHolder.current() === engine },
                                aliasStore::saveVerifiedLocalBep52Alias)
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) { false }
                    }
                    aliasRevision++
                    bep52Notice = if (saved) tr("common.saved_alias_verified_on_this_device", "Saved alias verified on this device.")
                        else tr("local_engine_screen.could_not_confirm_a_new_alias_existing",
                            "Could not confirm a new alias. Existing labels are kept. Check transfer Details.")
                }
            },
            onBep52Group = { group, checkOnly ->
                val selected = place
                if (selected == null || busy || sourceReading || inventoryStale || !inventory.confirmed ||
                    !LocalMutationFence.revision.isCurrent(group.generation) || pending != null ||
                    transfers.map(SnapshotRestorePreviewV1::observe) != group.before) {
                    bep52Notice = tr("local_engine_screen.the_transfer_list_or_add_review_changed",
                        "The transfer list or Add review changed. Compare the snapshot again.")
                } else actions.mutate {
                    bep52Notice = withContext(Dispatchers.IO) {
                        val live = LocalEngineHolder.current() ?: return@withContext tr("local_engine_screen.the_local_engine_is_unavailable_2",
                            "The Local engine is unavailable.")
                        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                        val current = { job?.isActive == true && LocalEngineHolder.current() === live }
                        try {
                            val target = LocalSnapshotRestoreFingerprint.of("chunks-local-v1:" + context.filesDir.canonicalPath)
                            val journal = AndroidSnapshotRestoreJournalStore(context)
                            if (checkOnly) {
                                val findings = LocalBep52Restore.inspectGroup(group, live, journal::read,
                                    target, selected.root, current)
                                findings?.mapIndexed { index, finding ->
                                    tr("local_engine_screen.definition_v2",
                                        "Definition {index} · {findingLabel}\nv2 {v2}",
                                        index + 1, finding.label, group.definitions[index].identity.v2)
                                }?.joinToString("\n", prefix = tr("local_engine_screen.previous_restores",
                                    "Previous restores · {path}\n",
                                    selected.root.path),
                                    postfix = tr("local_engine_screen.no_add_sent_payload_files_were_not",
                                        "\nNo Add sent. Payload files were not checked."))
                                    ?: tr("local_engine_screen.could_not_confirm_the_inventory_folder_or",
                                        "Could not confirm the inventory, folder or records. Compare again. No Add sent.")
                            } else {
                                val folder = LocalDownloadPlaces.materialize(selected)
                                    ?: return@withContext tr("local_engine_screen.the_selected_folder_is_unavailable_no_add",
                                        "The selected folder is unavailable. No Add sent.")
                                LocalBep52Restore.restoreGroup(group, live, journal, target, folder, current).message
                            }
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            tr("local_engine_screen.could_not_confirm_the_group_compare_again",
                                "Could not confirm the group. Compare again and check each previous restore.")
                        }
                    }
                }
            },
            onBep52 = { review, checkOnly ->
                val selected = place
                if (selected == null || busy || sourceReading || inventoryStale || !inventory.confirmed ||
                    !LocalMutationFence.revision.isCurrent(review.generation) || pending != null ||
                    transfers.map(SnapshotRestorePreviewV1::observe) != review.inventory) {
                    bep52Notice = tr("local_engine_screen.the_transfer_list_or_add_review_changed",
                        "The transfer list or Add review changed. Compare the snapshot again.")
                } else actions.mutate(retainAddAfterNavigation = !checkOnly) {
                    bep52Notice = withContext(Dispatchers.IO) {
                        val live = LocalEngineHolder.current() ?: return@withContext tr("local_engine_screen.the_local_engine_is_unavailable_2",
                            "The Local engine is unavailable.")
                        try {
                            val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                            val folder = if (checkOnly) selected.root else LocalDownloadPlaces.materialize(selected)
                                ?: return@withContext tr("local_engine_screen.the_selected_folder_is_unavailable_no_add",
                                    "The selected folder is unavailable. No Add sent.")
                            val target = LocalSnapshotRestoreFingerprint.of("chunks-local-v1:" + context.filesDir.canonicalPath)
                            LocalBep52Restore.execute(review, live, AndroidSnapshotRestoreJournalStore(context),
                                target, folder, checkOnly,
                                current = { job?.isActive == true && LocalEngineHolder.current() === live }).message
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            LocalBep52Restore.Outcome.UNKNOWN.message
                        }
                    }
                }
            },
            inventoryConfirmed = inventory.confirmed,
            inventoryStale = inventoryStale,
            busyEngine = busy || sourceReading,
            mutationGeneration = LocalMutationFence.revision.snapshot(),
            onApplyAlias = { entry, generation, report ->
                if (inventoryStale || !inventory.confirmed || busy || sourceReading ||
                    !LocalMutationFence.revision.isCurrent(generation)) {
                    report(tr("local_engine_screen.the_local_inventory_changed_compare_the_snapshot",
                        "The local inventory changed. Compare the snapshot again."))
                } else actions.mutate {
                    val outcome = withContext(Dispatchers.IO) {
                        val observed = runCatching {
                            LocalEngineHolder.current()?.status(entry.infoHashV1)
                        }.getOrNull()
                        applyLocalSnapshotAlias(aliasStore, entry, observed)
                    }
                    aliasRevision++
                    report(outcome)
                }
            },
            readBep52Priorities = { review ->
                withContext(Dispatchers.IO) {
                    val owner = review.row.identity
                    val hash = owner.legacyLocator()
                    val engine = LocalEngineHolder.current()
                    if (engine == null || finishInOrderStore.holdsSnapshotPriorities(hash, owner)) null
                    else LocalSnapshotPriorityRestore.plan(review, engine.readStoppedFilePriorities(hash, owner))
                }
            },
            readPriorityReview = { entry ->
                withContext(Dispatchers.IO) {
                    val hash = entry.infoHashV1
                    val engine = LocalEngineHolder.current()
                    if (engine == null || finishInOrderStore.get(hash) != null ||
                        hash in finishInOrderStore.afterMetadataRequests()) null
                    else LocalSnapshotPriorityRestore.plan(entry, engine.readStoppedFilePriorities(hash))
                }
            },
            onApplyPriorities = { review, generation, report ->
                if (inventoryStale || !inventory.confirmed || busy || sourceReading ||
                    !LocalMutationFence.revision.isCurrent(generation)) {
                    report(tr("common.the_local_inventory_changed_compare_the_snapshot",
                        "The Local inventory changed. Compare the snapshot again."))
                } else actions.mutate {
                    val outcome = withContext(Dispatchers.IO) {
                        FinishInOrderController.exclusive {
                            val hash = review.target.infoHash
                            val target = LocalEngineHolder.current()
                            if (target == null || finishInOrderStore.holdsSnapshotPriorities(hash,
                                    review.target.verifiedV2Identity)) {
                                LocalFileBatchOutcome.STALE_REVIEW
                            } else runCatching {
                                target.applyStoppedFilePriorities(review.target, review.desiredByIndex)
                            }.getOrDefault(LocalFileBatchOutcome.UNCERTAIN)
                        }
                    }
                    report(when (outcome) {
                        LocalFileBatchOutcome.VERIFIED ->
                            tr("local_engine_screen.file_priorities_verified_and_saved_the_local",
                                "File priorities verified and saved. The Local transfer is stopped.")
                        LocalFileBatchOutcome.UNCHANGED ->
                            tr("common.the_stopped_local_transfer_already_has_these",
                                "The stopped Local transfer already has these file priorities.")
                        LocalFileBatchOutcome.STALE_REVIEW, LocalFileBatchOutcome.NOT_FOUND ->
                            tr("local_engine_screen.the_stopped_transfer_or_its_file_choices",
                                "The stopped transfer or its file choices changed. No priorities were submitted.")
                        LocalFileBatchOutcome.UNCERTAIN ->
                            tr("local_engine_screen.could_not_verify_saved_priorities_check_the",
                                "Could not verify saved priorities. Check the Local transfer’s current files before another review.")
                    })
                }
            },
            onPrepareAdd = { originalBytes ->
                check(!busy && sourceRead.job == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                releaseIncomingTorrent()
                // This callback changes only the local Add DRAFT, not the
                // engine, destination folder, existing transfers or data.
                try {
                    val bytes = originalBytes.copyOf()
                    pending = PendingLocalAdd(TorrentMetainfoReader.preview(bytes), bytes)
                    reviews.clear()
                    message = tr("local_engine_screen.original_snapshot_torrent_is_ready_for_manual",
                        "Original snapshot .torrent is ready for manual local Add review. Check the destination and Start choice " +
                        "before confirming; no Add occurred.")
                    if (onOpenAdd != null) onOpenAdd.invoke()
                    else scope.launch { scrollState.animateScrollTo(0) }
                } catch (_: Exception) {
                    noteProblem(tr("local_engine_screen.snapshot_definition_could_not_populate_add_review",
                        "Snapshot definition could not populate Add review.{pending, select, yes { Your previous .torrent remains " +
                        "selected.} other {}}",
                        pending != null))
                }
            },
            onReviewBatchRecovery = { verified, entries, frozen, generation ->
                check(!busy && sourceRead.job == null) {
                    tr("local_engine_screen.another_source_review_is_in_progress", "Another source review is in progress")
                }
                releaseIncomingTorrent()
                reviews.prepare(scope, generation, publish = reviews::showBatchRecovery, reveal = revealSnapshotReview,
                    published = { tr("local_engine_screen.choose_the_original_local_folder_to_check",
                                "Choose the original Local folder to check prior stopped restores. Existing journals are read; no " +
                                "transfer will be added.") },
                    changed = { tr("local_engine_screen.the_local_inventory_changed_before_the_previous",
                                "The Local inventory changed before the previous group check. Reopen the snapshot.") },
                    failed = { tr("local_engine_screen.cannot_prepare_the_previous_batch_check_refresh",
                                "Cannot prepare the previous batch check. Refresh the verified snapshot comparison.") }
                ) {
                    require(entries.size in 2..512)
                    val originalHashes = entries.map { it.infoHashV1 }.sorted()
                    require(originalHashes.size == originalHashes.toSet().size)
                    require(originalHashes.all { hash ->
                        verified.manifest.items.any {
                            it.infoHashV1 == hash &&
                                it.recovery == SnapshotManifestV1.Recovery.METAINFO
                        }
                    })
                    LocalSnapshotBatchRecoveryDraft(
                        originalHashes,
                        SnapshotManifestV1.definitionArchiveFingerprint(verified),
                        frozen.toList(), generation)
                }
            },
            onReviewBatchRestore = { verified, entries, frozen, generation ->
                check(!busy && sourceRead.job == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                releaseIncomingTorrent()
                reviews.prepare(scope, generation, publish = reviews::showBatch, reveal = revealSnapshotReview,
                    published = { tr("local_engine_screen.review_the_shared_destination_and_confirm_each",
                                "Review the shared destination and confirm each stopped restore as one batch. No transfer has been " +
                                "added.") },
                    changed = { tr("local_engine_screen.the_local_inventory_changed_before_batch_review",
                                "The local inventory changed before batch review. Reopen the snapshot.") },
                    failed = { tr("local_engine_screen.the_batch_source_could_not_be_prepared",
                                "The batch source could not be prepared. Check its torrent definitions and the 24 MiB batch size " +
                                "limit.") }
                ) {
                    // Keep a bounded verified snapshot from exhausting
                    // the device before any local native Add. Every
                    // definition is prepared before the batch review.
                    require(entries.size in 2..512)
                    require(entries.sumOf {
                        verified.metainfoByHash[it.infoHashV1]?.size?.toLong() ?: 0L
                    } <= SnapshotLocalBatchRestoreV1.MAX_TOTAL_METAINFO_BYTES)
                    val originals = entries.map { entry ->
                        SnapshotVerifiedTorrentDocumentV1.prepare(
                            verified, entry.infoHashV1)
                    }.sortedBy { it.infoHashV1 }
                    require(originals.map { it.infoHashV1 }.toSet().size == originals.size)
                    LocalSnapshotBatchStoppedRestoreDraft(
                        originals, SnapshotManifestV1.definitionArchiveFingerprint(verified),
                        frozen.toList(), generation)
                }
            },
            onReviewOneRestore = { verified, original, frozen, generation ->
                check(!busy && sourceRead.job == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                releaseIncomingTorrent()
                reviews.prepare(scope, generation, publish = reviews::showRestore, reveal = revealSnapshotReview,
                    published = { tr("local_engine_screen.review_the_new_local_destination_and_explicitly",
                                "Review the new local destination and explicitly confirm the stopped restore. No torrent has been " +
                                "added.") },
                    changed = { tr("local_engine_screen.the_comparison_changed_before_restore_review_reopen",
                                "The comparison changed before restore review. Reopen the snapshot.") },
                    failed = { tr("local_engine_screen.the_verified_original_snapshot_definition_could_not",
                                "The verified original snapshot definition could not be prepared.") }
                ) {
                    require(original.matchesOriginalBytes(verified.metainfoByHash[original.infoHashV1])) {
                        tr("local_engine_screen.original_torrent_bytes_changed_after_the_stopped",
                            "Original torrent bytes changed after the stopped restore comparison")
                    }
                    LocalSnapshotStoppedRestoreDraft(
                        original,
                        SnapshotManifestV1.definitionArchiveFingerprint(verified),
                        frozen.toList(), generation)
                }
            },
            onReviewPreviousRestore = { verified, entry, frozen, generation ->
                check(!busy && sourceRead.job == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                releaseIncomingTorrent()
                reviews.prepare(scope, generation, publish = reviews::showRestore, reveal = revealSnapshotReview,
                    published = { tr("local_engine_screen.choose_the_original_local_destination_to_check",
                                "Choose the original local destination to check the previous restore journal. This review never " +
                                "repeats Add.") },
                    changed = { tr("local_engine_screen.the_comparison_changed_before_restore_review_reopen",
                                "The comparison changed before restore review. Reopen the snapshot.") },
                    failed = { tr("local_engine_screen.the_verified_original_snapshot_definition_could_not",
                                "The verified original snapshot definition could not be prepared.") }
                ) {
                    val original = SnapshotVerifiedTorrentDocumentV1.prepare(
                        verified, entry.infoHashV1)
                    LocalSnapshotStoppedRestoreDraft(
                        original,
                        SnapshotManifestV1.definitionArchiveFingerprint(verified),
                        frozen.toList(), generation, recoveryOnly = true)
                }
            }
        )
        } // restore anchor
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
        if (onCreateTorrent != null) OutlinedButton(onClick = onCreateTorrent,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).bringIntoViewRequester(toolReturnTargets.createReturnIntoView).focusRequester(toolReturnTargets.createFocus)) {
            GlyphLabel(R.drawable.chunks_glyph_add_torrent, tr("local_engine_screen.create_a_torrent", "Create a torrent…"))
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
        if (onZipReview != null) OutlinedButton(onClick = onZipReview,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).bringIntoViewRequester(toolReturnTargets.zipReturnIntoView).focusRequester(toolReturnTargets.zipFocus)) {
            GlyphLabel(R.drawable.chunks_glyph_archive, tr("common.review_zip_archives", "Review ZIP archives…"))
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
        SettingsCard { DevicePreferencesPanel(Modifier.bringIntoViewRequester(scrollTargets.devicePreferencesRequester)) }
        SettingsCard { PortableSettingsFilePanel() }
        OutlinedButton(
            onClick = { showLocalTools = !showLocalTools },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics { stateDescription = if (showLocalTools) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
        ) { GlyphLabel(R.drawable.chunks_glyph_settings, if (showLocalTools) tr("local_engine_screen.hide_local_tools", "Hide local tools") else tr("local_engine_screen.more_local_tools",
            "More local tools")) }
        if (showLocalTools) {
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.exportsRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val snapshotEngine = LocalEngineHolder.current()
        LocalInventorySnapshotPanel(
            transfers = transfers,
            stale = inventoryStale,
            busyEngine = busy,
            settingsCapture = snapshotEngine?.let { engine ->
                SnapshotSettingsCapture(
                    readAlias = { hash -> aliasStore.get(TransferCollectionStore.LOCAL_ENGINE_SCOPE, hash) },
                    readFiles = { hash ->
                        val files = engine.snapshotPriorities(hash, transfers)
                        files?.map { row ->
                            SnapshotFilePriorities.Observation(
                                SnapshotFilePriorities.File(row.index, row.path, row.sizeBytes), row.priority)
                        }
                    }
                )
            },
            sourceGeneration = LocalMutationFence.revision.snapshot(),
            sourceStillCurrent = { generation ->
                LocalEngineHolder.current() === snapshotEngine &&
                    LocalMutationFence.revision.snapshot() == generation &&
                    !LocalMutationFence.revision.blocksMutations()
            }
        )
        LocalTransferHealthExportPanel(
            transfers = transfers,
            stale = inventoryStale || busy
        )
        BatchMagnetExportPanel(
            rows = displayedTransfers.map { it.magnetRow() },
            currentLocal = { row -> LocalEngineHolder.current()?.currentExport(row) == true },
            stale = inventoryStale || busy,
            sourceLabel = tr("common.local_2", "local")
        )
        } // exports anchor
        }
        }
        val showingDownloadSettings = optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()
        OptionsSettingsGroup(showingDownloadSettings) {
        SettingsCard {
        CollectionNameManager(
            scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
            registry = nameRegistry,
            registeredNames = registeredNames,
            createActionModifier = Modifier.onGloballyPositioned(optionsNavigation::onCollectionActionPlaced),
            onNamesChanged = { registeredNames = it }
        )
        } // names anchor
        // After the existing panels, so their scroll targets keep their place.
        if (localOptionsSearch.isBlank()) {
            var storageOpen by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { storageOpen = !storageOpen },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_storage, if (storageOpen) tr("local_engine_screen.hide_local_device_storage",
                    "Hide local device storage") else tr("local_engine_screen.check_local_device_storage",
                    "Check local device storage"))
            }
            if (storageOpen) LocalStoragePanel()
        }
        Box(Modifier.bringIntoViewRequester(scrollTargets.storageLimitsRequester)) {
SettingsCard {
            LocalSpaceGuardOptions(visible = showingDownloadSettings, reviewVisible = { localOptionsSearch.isBlank() })
}
        }
        SettingsCard { LocalDataBudgetOptions(visible = showingDownloadSettings, reviewVisible = { localOptionsSearch.isBlank() }) }
        if (optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
            DownloadsPublicationHistoryPanel(Modifier.bringIntoViewRequester(scrollTargets.downloadReceiptsRequester))
            SettingsCard { LocalStoppedSwarmOption(Modifier.bringIntoViewRequester(scrollTargets.swarmRequester)) }
        }
SettingsCard {
        LocalTransferConditionOptions(Modifier.fillMaxWidth()
            .bringIntoViewRequester(scrollTargets.transferConditionsRequester), visible = showingDownloadSettings)
}
        if (onReviewFolderTorrent != null && optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
            LocalWatchedFolderPanel(
                onReviewFolderTorrent,
                Modifier.bringIntoViewRequester(scrollTargets.watchedFolderRequester)
            )
        }
        if (onDiscover != null) OutlinedButton(onClick = onDiscover,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("chunks.options.discover")) { GlyphLabel(R.drawable.chunks_glyph_search, tr("local_engine_screen.discover_feeds_and_enable_discovery",
                    "Discover: feeds and Enable Discovery…")) }
        var defaultHandling by remember { mutableStateOf<OriginalTorrentHandling?>(null) }
        LaunchedEffect(optionsCategory) {
            if (optionsCategory == OptionsCategory.DOWNLOADS) DevicePreferences.revision.collect {
                defaultHandling = withContext(Dispatchers.IO) { OriginalTorrentHandlingStore(context).default }
            }
        }
SettingsCard {
        defaultHandling?.let { shown ->
            Text(tr("local_engine_screen.add_files", "Add & files"), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, modifier = Modifier.bringIntoViewRequester(scrollTargets.originalFilesRequester)
                    .semantics { heading() }
                    .testTag(ChunksSemantics.OPTIONS_ADD_AND_FILES))
            OriginalTorrentHandlingChoice(tr("common.original_torrent_file_after_a_verified_add",
                "Original .torrent file after a verified Add"),
                selected = shown, enabled = true,
                onSelect = { choice ->
                    scope.launch {
                        if (withContext(Dispatchers.IO) { OriginalTorrentHandlingStore(context).setDefault(choice) })
                            defaultHandling = choice
                        else message = tr("local_engine_screen.the_default_for_original_torrent_files_could",
                            "The default for original .torrent files could not be saved.")
                    }
                })
        }
        Text(tr("local_engine_screen.applies_to_every_torrent_file_you_open",
            "Applies to every .torrent file you open or share from another app. Only the original .torrent document is affected, " +
            "never downloaded files. Delete always asks again first."),
            style = MaterialTheme.typography.bodySmall)
}
        SettingsCard { LocalZipInterruptedExtractions() }
        }
        if (optionsCategory == OptionsCategory.AUTOMATION && localOptionsSearch.isBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { LocalCompletionAutomationOptions(onCombined, onConnections) }
        }
        val showingNotificationSettings = optionsCategory == OptionsCategory.NOTIFICATIONS && localOptionsSearch.isBlank()
        OptionsSettingsGroup(showingNotificationSettings) {
            AppNotificationOptions(resumeTick, onDiscover, visible = showingNotificationSettings)
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.APPEARANCE && localOptionsSearch.isBlank()) {
            SettingsCard { LanguageOptions() }
            SettingsCard { AppThemeOptions() }
            DisplayOptionsCard(tr("common.transfer_cards", "Transfer cards"), DisplayOption.CLIENT_STRIPE, DisplayOption.CLIENT_NAME)
            DisplayOptionsCard(tr("common.navigation_footer", "Navigation footer"), DisplayOption.FOOTER_COLOURED, DisplayOption.FOOTER_HIGHLIGHT)
            NamingOptionsCard()
            LocalNamesReviewPanel(transfers, inventoryStale || busy, aliasStore, aliasRevision) { aliasRevision++ }
            InterfaceColourOptions(onConnections)
            if (onMediaSettings != null) OutlinedButton(onClick = onMediaSettings,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_video, tr("local_engine_screen.artwork_size_and_display",
                    "Artwork size and display…")) }
            Text(tr("local_engine_screen.chunks_follows_androids_text_size", "Chunks follows Android's text size."),
                style = MaterialTheme.typography.bodySmall)
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
            val appVersion = remember(context) {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            }
SettingsCard {
            Text(tr("local_engine_screen.chunks_torrent_client_remote", "Chunks Torrent Client & Remote"), style = MaterialTheme.typography.titleMedium)
            Text(tr("local_engine_screen.version", "Version {appVersion}", appVersion), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://github.com/gamesbyian/Chunks"))) }
                catch (_: android.content.ActivityNotFoundException) { optionsLaunchError = tr("local_engine_screen.no_browser_is_available_to_open_chunks",
                    "No browser is available to open Chunks help.") }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_info, tr("local_engine_screen.help_and_project_information",
                "Help and project information")) }
}
            OfflineHelpPanel()
            WhatsNewPanel()
            ProjectReleaseNotes()
            DiagnosticSummaryPanel()
            SessionStatisticsPanel()
        }
        } // full Options controls retained but visually hidden while searching
}
