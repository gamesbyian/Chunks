package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.privacy.ProtocolTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.BandwidthEditOutcome
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.ClientDownloadsEditor
import io.github.gamesbyian.chunks.rpc.ClientDiskCacheEditor
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import androidx.compose.ui.platform.testTag
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.ClientSpeedModeEditor
import io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor
import io.github.gamesbyian.chunks.rpc.EffectiveBandwidth
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteReadAuthEvidence
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/** One read of a client's limits: configured values, or (qBittorrent fallback) the active mode's effective ones. */
internal sealed interface BandwidthReading {
    data class Configured(val value: NativeBandwidth) : BandwidthReading
    data class Effective(val value: EffectiveBandwidth) : BandwidthReading
}

@Composable
internal fun RTorrentBandwidthSettingsEntry(
    label: String, profileId: String?, remote: RTorrentRemote, initiallyOpen: Boolean = false
) {
    val accountScope = remote.addAccountScope()
    val identity = EnvironmentSnapshots.serverIdOfAliasScope(accountScope) ?: return
    if ((profileId != null && profileId != identity.value) ||
        remote.readAuthenticationEvidence() != RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED) return
    val privacyScope = RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(accountScope) ?: return
    val latestIdentity = androidx.compose.runtime.rememberUpdatedState(identity)
    var opened by remember(privacyScope, remote) { mutableStateOf(initiallyOpen) }
    BandwidthSettingsToggle(opened) { opened = !opened }
    if (opened) RemoteTransferPrivacyGate(privacyScope, onBack = { opened = false }, controlsInContent = true) {
        val adapter = remember(remote) { RTorrentClientAdapter(remote) }
        val editor = remember(adapter) { ClientBandwidthEditor(adapter) }
        val networkEditor = remember(adapter) { ClientNetworkEditor(adapter) }
        val diskEditor = remember(adapter) { ClientDiskCacheEditor(adapter) }
        val downloadsEditor = remember(adapter) { io.github.gamesbyian.chunks.rpc.ClientDownloadsEditor(adapter) }
        val folderEditor = remember(adapter) { io.github.gamesbyian.chunks.rpc.ClientDefaultFolderEditor(adapter) }
        val boundIdentity = remember(adapter) { identity }
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            GroupedNativeSettings("rTorrent", adapter, { latestIdentity.value == boundIdentity }) {
                val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
                val saved by androidx.compose.runtime.produceState<TimedSwitchTarget?>(null, app, identity) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { RTorrentStallClient.saved(app, identity.value) }
                }
                NativeBandwidthSettings(label, "rTorrent", identity, editor, restartNote = RTORRENT_LIVE_ONLY_NOTE, timed = saved) {
                    remote.nativeBandwidth()?.let(BandwidthReading::Configured)
                }
                RTorrentDailyLimitsSettings(label, remember(remote) { io.github.gamesbyian.chunks.rpc.RTorrentDailyLimitsEditor(remote) },
                    boundIdentity.value) {
                    latestIdentity.value == boundIdentity
                }
                ForegroundTrafficPanel(adapter, "rTorrent", { latestIdentity.value == boundIdentity }, remote::throttleCounters)
                NativeNetworkSettings(label, "rTorrent", networkEditor, restartNote = RTORRENT_LIVE_ONLY_NOTE,
                    ownerCurrent = { latestIdentity.value == boundIdentity },
                    presetJournalKey = "rtorrent:" + boundIdentity.value,
                    presetSavedKey = savedRTorrentPresetKey(boundIdentity.value)) {
                    remote.nativeNetwork()
                }
                ClientPortFromHere(label, adapter, { latestIdentity.value == boundIdentity }) { remote.peerListener() }
                NativeDownloadsSettings(label, "rTorrent", downloadsEditor, restartNote = RTORRENT_LIVE_ONLY_NOTE,
                    ownerCurrent = { latestIdentity.value == boundIdentity }, folderEditor = folderEditor) {
                    remote.nativeDownloads()
                }
                NativeDiskCacheSettings(label, "rTorrent", diskEditor, restartNote = RTORRENT_LIVE_ONLY_NOTE,
                    ownerCurrent = { latestIdentity.value == boundIdentity }) {
                    remote.nativeDiskCache()
                }
                ClientAdvancedPanel(label, "rTorrent", remember(adapter) { io.github.gamesbyian.chunks.rpc.AdvancedSettingsEditor(adapter) },
                    RTORRENT_LIVE_ONLY_NOTE) { latestIdentity.value == boundIdentity }
                ClientCannotSection(RemoteBackendKind.RTORRENT)
            }
        }
    }
}

@Composable
internal fun ProtocolBandwidthSettingsEntry(profile: RememberedRemoteProtocolProfiles.Profile,
    initiallyOpen: Boolean = false, reconnect: Boolean = false) {
    val bound = remember(profile) { RemoteProtocolCombinedProfiles.saved(listOf(profile)).singleOrNull() } ?: return
    val timed = remember(profile) { TimedSwitchTarget.of(profile) }
    ProtocolBandwidthSettingsEntry(bound, initiallyOpen, timed, reconnect)
}

@Composable
internal fun ProtocolBandwidthSettingsEntry(profile: CombinedReadOnlyProtocolProfile, initiallyOpen: Boolean = false,
                                            timed: TimedSwitchTarget? = null, reconnect: Boolean = false) {
    val privacyScope = CombinedReadOnlyProtocolAdmission.privacyScope(profile) ?: return
    if (profile.backend == RemoteBackendKind.ARIA2) {
        var opened by remember(profile, reconnect) { mutableStateOf(initiallyOpen) }
        BandwidthSettingsToggle(opened) { opened = !opened }
        if (opened) ProtocolTransferPrivacyGate(privacyScope, "aria2", onBack = { opened = false }, controlsInContent = true) {
            if (!reconnect || savedSettingsReady(profile)) Aria2Settings(profile)
        }
        return
    }
    val operations = profile.operations ?: return
    when (profile.backend) {
        RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT, RemoteBackendKind.DELUGE -> Unit
        RemoteBackendKind.BIGLYBT, RemoteBackendKind.ARIA2, RemoteBackendKind.RTORRENT -> return
    }
    val kind = RemoteProtocolLabels.kind(profile.backend)
    var opened by remember(profile, reconnect) { mutableStateOf(initiallyOpen) }
    val latestWitness = androidx.compose.runtime.rememberUpdatedState(profile.identityWitness)
    BandwidthSettingsToggle(opened) { opened = !opened }
    if (opened) ProtocolTransferPrivacyGate(privacyScope, kind, onBack = { opened = false }, controlsInContent = true) {
        if (reconnect && !savedSettingsReady(profile)) return@ProtocolTransferPrivacyGate
        val client = remember(profile) { operations().client }
        val editor = remember(client) { ClientBandwidthEditor(client) }
        val queueEditor = remember(client) { ClientQueueEditor(client) }
        val seedingEditor = remember(client) { ClientSeedingLimitEditor(client) }
        val networkEditor = remember(client) { ClientNetworkEditor(client) }
        val diskEditor = remember(client) { ClientDiskCacheEditor(client) }
        val boundWitness = remember(client) { profile.identityWitness }
        val downloadsEditor = remember(client) { ClientDownloadsEditor(client) }
        val folderEditor = remember(client) { io.github.gamesbyian.chunks.rpc.ClientDefaultFolderEditor(client) }
        var scheduleRevision by remember(client) { mutableIntStateOf(0) }
        val scheduleEditor = remember(client) { ClientScheduleEditor(client) }
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            GroupedNativeSettings(kind, client, { latestWitness.value == boundWitness }) {
                val modeEditor = remember(client) { ClientSpeedModeEditor(client) }
                NativeBandwidthSettings(profile.label, kind, EnvironmentId(profile.id), editor, modeEditor = modeEditor,
                    timed = timed, scheduleRevision = scheduleRevision) {
                    if (client is TransmissionClient) {
                        client.authenticatedNativeBandwidth()?.let(BandwidthReading::Configured)
                    } else {
                        // qBittorrent's configured rates are corroborated against its effective ones. A
                        // client that refuses that read can still report the active mode's effective rates.
                        client.nativeBandwidth()?.let(BandwidthReading::Configured)
                            ?: if (profile.backend == RemoteBackendKind.QBITTORRENT)
                                client.effectiveBandwidth()?.let(BandwidthReading::Effective) else null
                    }
                }
                NativeQueueSettings(profile.label, kind, queueEditor,
                    ownerCurrent = { latestWitness.value == boundWitness },
                    queueActivity = when (client) {
                        is TransmissionClient -> client::queueLimitActivity
                        is QBittorrentClient -> client::queueLimitActivity
                        is DelugeClient -> client::queueLimitActivity
                        else -> null
                    }) { client.nativeQueue() }
                val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
                NativeSeedingLimitSettings(profile.label, kind, seedingEditor, ownerCurrent = { latestWitness.value == boundWitness }, explain = { limits ->
                    // Saved rules are read off the main thread; the client's bandwidth is a fresh separate read.
                    val snapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        io.github.gamesbyian.chunks.seeding.SeedingRuleStore(context).load()
                    }
                    if (snapshot.unreadable) null else {
                        val environment = io.github.gamesbyian.chunks.seeding.RemoteSeeding.protocolEnvironment(profile.id)
                        val policy = snapshot.defaults[environment] ?: io.github.gamesbyian.chunks.seeding.SeedingPolicy()
                        io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.explain(
                            io.github.gamesbyian.chunks.seeding.SeedingResolution(policy,
                                io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.DEFAULT, null,
                                listOf(tr("native_bandwidth_settings.chunks_default_for_this_client", "Chunks default for this client"))),
                            kind, limits, try {
                                client.nativeBandwidth()
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                null // Without the client's caps, the explanation shows Chunks' side only.
                            })
                    }
                }) { client.nativeSeedingLimits() }
                NativeNetworkSettings(profile.label, kind, networkEditor,
                    ownerCurrent = { latestWitness.value == boundWitness },
                    presetJournalKey = boundWitness,
                    presetSavedKey = timed?.takeIf { it.profileId == profile.id }?.let { it.profileId + ":" + it.binding }) { client.nativeNetwork() }
                if (client is QBittorrentClient) QBittorrentPeerConnectionCheck(client)
                if (client is io.github.gamesbyian.chunks.rpc.PeerBindingClient) PeerBindingSettings(profile.label, kind,
                    remember(client) { io.github.gamesbyian.chunks.rpc.PeerBindingEditor(client) }) { latestWitness.value == boundWitness }
                if (client is io.github.gamesbyian.chunks.rpc.AdvancedSettingsClient) ClientAdvancedPanel(profile.label, kind,
                    remember(client) { io.github.gamesbyian.chunks.rpc.AdvancedSettingsEditor(client) }) { latestWitness.value == boundWitness }
                if (client is io.github.gamesbyian.chunks.rpc.PeerFilterClient) PeerFilterSettings(profile.label, kind,
                    remember(client) { io.github.gamesbyian.chunks.rpc.PeerFilterEditor(client) }) { latestWitness.value == boundWitness }
                ClientPortTestPanel(client, kind) { latestWitness.value == boundWitness }
                ClientPortFromHere(profile.label, boundWitness, { latestWitness.value == boundWitness }) {
                    profile.host?.let { host -> client.nativeNetwork()?.listenPort?.let { RemotePeerSource.listener(host, it, profile.label) } }
                }
                ForegroundTrafficPanel(client, kind, { latestWitness.value == boundWitness }, client::trafficTotals)
                NativeScheduleSettings(profile.label, kind, scheduleEditor,
                    refreshBandwidth = { if (latestWitness.value == boundWitness) scheduleRevision++ },
                    ownerCurrent = { latestWitness.value == boundWitness }) { client.nativeSchedule() }
                if (client is DelugeClient) DelugeScheduleSettings(profile.label,
                    remember(client) { io.github.gamesbyian.chunks.rpc.DelugeScheduleEditor(client) }) { latestWitness.value == boundWitness }
                NativeDownloadsSettings(profile.label, kind, downloadsEditor,
                    ownerCurrent = { latestWitness.value == boundWitness },
                    folderEditor = folderEditor,
                    folderBrowser = ClientFolderBrowser({ client.session().browsesDirectories },
                        client::childDirectories)) { client.nativeDownloads() }
                NativeDiskCacheSettings(profile.label, kind, diskEditor, cacheOwner = boundWitness,
                    ownerCurrent = { latestWitness.value == boundWitness }) { client.nativeDiskCache() }
                if (client is QBittorrentClient) io.github.gamesbyian.chunks.snapshots.QBittorrentSnapshotExport(profile, client) {
                    latestWitness.value == boundWitness
                } else if (client is TransmissionClient || client is DelugeClient) {
                    io.github.gamesbyian.chunks.snapshots.ListedClientInventory(client, kind) {
                        latestWitness.value == boundWitness
                    }
                    io.github.gamesbyian.chunks.snapshots.PublicTransferSnapshot(client, profile.aliasScope) {
                        latestWitness.value == boundWitness
                    }
                }
                ClientCannotSection(profile.backend)
                io.github.gamesbyian.chunks.snapshots.ClientBackupRestore(profile, client) { latestWitness.value == boundWitness }
            }
        }
    }
}

/**
 * Called only inside the selected account's privacy gate. Reuse the catalog's manual
 * read and exact receipt checks. Nothing is published to the app-wide connection.
 */
@Composable
internal fun savedSettingsReady(profile: CombinedReadOnlyProtocolProfile): Boolean {
    val policy = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val lifecycle = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
    val generation = RemoteCredentialLock.capture()
    return androidx.compose.runtime.key(profile, policy, lifecycle, generation) {
        val id = profile.environment
        val source = rememberCombinedProtocolSources(listOf(profile), setOf(id), System.currentTimeMillis(), null)
        val listing = source.listings[id]
        val ready = source.sources.singleOrNull()?.canClaimCompleteLiveInventory == true &&
            listing?.witness == profile.identityWitness && RemoteCredentialLock.current(generation)
        if (!ready) {
            val busy = listing?.loading == true
            Text(if (listing?.failed == true) tr("native_bandwidth_settings.could_not_verify_this_saved_client_check",
                "Could not verify this saved client. Check the connection before trying again.")
                else tr("native_bandwidth_settings.read_the_saved_clients_inventory_to_verify",
                    "Read the saved client’s inventory to verify this account before opening settings."))
            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
                if (RemoteCredentialLock.current(generation)) source.reload(id)
            }) { Text(if (busy) tr("native_bandwidth_settings.checking_saved_account", "Checking saved account…") else tr("native_bandwidth_settings.reconnect_for_settings",
                "Reconnect for settings")) }
        }
        ready
    }
}

@Composable
private fun BandwidthSettingsToggle(opened: Boolean, onToggle: () -> Unit) {
    OutlinedButton(onClick = onToggle, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (opened) tr("native_bandwidth_settings.close_speed_queue_and_network", "Close speed, queue and network") else tr("native_bandwidth_settings.speed_queue_and_network",
            "Speed, queue and network"))
    }
}

@Composable
internal fun NativeBandwidthSettings(
    label: String, kind: String, identity: EnvironmentId?, editor: ClientBandwidthEditor?,
    restartNote: String? = null,
    modeEditor: ClientSpeedModeEditor? = null,
    timed: TimedSwitchTarget? = null,
    scheduleRevision: Int = 0,
    load: suspend () -> BandwidthReading?
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var refresh by remember(identity, editor) { mutableIntStateOf(0) }
    // A schedule change can switch modes. Never carry an old proposal onto new rates.
    var duration by remember(identity, editor, refresh, scheduleRevision) { mutableStateOf<Long?>(null) }
    var loading by remember(identity, editor, refresh, scheduleRevision) { mutableStateOf(true) }
    var reading by remember(identity, editor, refresh, scheduleRevision) { mutableStateOf<BandwidthReading?>(null) }
    var editing by remember(identity, editor, refresh, scheduleRevision) { mutableStateOf<BandwidthField?>(null) }
    var importedTarget by remember(identity, editor, refresh, scheduleRevision) { mutableStateOf<BandwidthTarget?>(null) }
    var modeTarget by remember(identity, editor, refresh, scheduleRevision) { mutableStateOf<Boolean?>(null) }
    var applying by remember(identity, editor) { mutableStateOf(false) }
    var result by remember(identity, editor) { mutableStateOf<String?>(null) }
    val comparisonReport = rememberSettingsComparison(identity to editor, kind)
    val scope = rememberCoroutineScope()
    LaunchedEffect(identity, editor, refresh, scheduleRevision) {
        loading = true
        reading = null
        try {
            reading = withTimeoutOrNull(45_000) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The response may contain private endpoint or account information.
            reading = null
        } finally {
            loading = false
        }
    }
    val configured = (reading as? BandwidthReading.Configured)?.value
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        EnvironmentBadge(label, server = true, environment = identity)
        Text(tr("native_bandwidth_settings.speed_bandwidth", "{kind} · Speed & bandwidth", kind), style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> tr("native_bandwidth_settings.changing_this_clients_limit", "Changing this client's limit…")
            loading -> tr("native_bandwidth_settings.reading_this_clients_bandwidth_limits", "Reading this client's bandwidth limits…")
            reading != null -> if (editor != null && configured != null) tr("native_bandwidth_settings.limits_confirmed_by_this_client",
                "Limits confirmed by this client.")
                else tr("native_bandwidth_settings.read_only_limits_confirmed_by_this_client", "Read-only limits confirmed by this client.")
            else -> tr("native_bandwidth_settings.could_not_confirm_bandwidth_limits_for_this",
                "Could not confirm bandwidth limits for this client.")
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        when (val current = reading) {
            is BandwidthReading.Configured -> CopyableClientSettingValues(identity to editor,
                configuredBandwidthLines(current.value), tr("native_bandwidth_settings.copy_exact_bandwidth_limits",
                    "Copy exact bandwidth limits"),
                configuredBandwidthLines(current.value, ::exactRate)) {
                reading === current && !loading && !applying
            }
            is BandwidthReading.Effective -> CopyableClientSettingValues(identity to editor,
                effectiveBandwidthLines(current.value), tr("native_bandwidth_settings.copy_exact_bandwidth_limits",
                    "Copy exact bandwidth limits"),
                effectiveBandwidthLines(current.value, ::exactRate)) {
                reading === current && !loading && !applying
            }
            null -> Unit
        }
        val portableClient = NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.BANDWIDTH)
        if (portableClient != null && configured != null && editing == null && modeTarget == null && !loading && !applying) {
            val saved = comparisonReport.value
            val savedMode = if (modeEditor != null) PortableBandwidthSettings.mode(configured, saved) else null
            PortableNativeSettingsControls(portableClient, Triple(identity, editor, configured),
                PortableBandwidthSettings.capture(configured),
                comparison = comparisonReport,
                reviewable = { key, value ->
                    if (key == "alternate-active") savedMode != null
                    else editor != null && PortableBandwidthSettings.review(configured, key, value, saved) != null
                },
                onReview = { draft ->
                    if (draft.key == "alternate-active") {
                        duration = null
                        result = null
                        modeTarget = savedMode
                    } else PortableBandwidthSettings.review(configured, draft.key, draft.value, saved)?.let { (field, target) ->
                        result = null
                        importedTarget = target
                        editing = field
                    }
                }, current = { (reading as? BandwidthReading.Configured)?.value === configured && !loading && !applying && editing == null && modeTarget == null })
        }
        if (configured != null && editor != null) restartNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        if (timed != null) {
            if (modeEditor != null) TimedSwitchStatus(timed, refresh)
            TimedLimitStatus(timed, refresh, ::rate)
            if (configured != null) PhoneSpeedRuleSection(timed, refresh, ::rate)
        }
        val field = editing
        val alternate = configured?.alternate
        val switchTo = modeTarget
        if (modeEditor != null && configured != null && alternate != null && switchTo != null && !loading && !applying) {
            // O037/O043: switching the mode now is reviewed like any client-wide change.
            Text(tr("native_bandwidth_settings.switch_to_its_alternative_limits_now_this",
                "Switch {label} to its {switchTo, select, yes {alternative} other {normal}} limits now? This changes the client " +
                "itself and applies to every transfer on it. While its speed schedule is on, the client switches again at the " +
                "window's next start or end; turning the schedule off does not switch back by itself.",
                label, switchTo))
            if (timed != null && switchTo) TimedSwitchChoice(duration) { duration = it }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    applying = true
                    scope.launch {
                        val outcome = try {
                            modeEditor.apply(configured, switchTo)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            SettingEditOutcome.Uncertain(tr("common.the_clients_reply_was_lost_refresh_before",
                                "The client's reply was lost; refresh before trying again"))
                        }
                        result = speedModeOutcomeText(switchTo, outcome)
                        if (timed != null) recordManualSwitch(context, timed, duration.takeIf { switchTo }, outcome)
                            ?.let { result += " $it" }
                        duration = null
                        modeTarget = null
                        applying = false
                        refresh++
                    }
                }, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.native_bandwidth.mode.apply")) { Text(tr("common.apply_change",
                    "Apply change")) }
                OutlinedButton(onClick = { modeTarget = null; duration = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
                    "Cancel")) }
            }
        } else if (editor != null && configured != null && !loading && !applying) {
            if (field == null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    editableFields(configured).forEach { candidate ->
                        OutlinedButton(onClick = { result = null; importedTarget = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_bandwidth_settings.change",
                                "Change {fieldName}",
                                fieldName(candidate))) }
                    }
                    if (modeEditor != null && alternate != null) {
                        OutlinedButton(onClick = { result = null; duration = null; modeTarget = !alternate.enabled },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.native_bandwidth.mode")) {
                            Text(if (alternate.enabled) tr("native_bandwidth_settings.switch_to_normal_limits_now",
                                "Switch to normal limits now") else tr("native_bandwidth_settings.switch_to_alternative_limits_now",
                                "Switch to alternative limits now"))
                        }
                    }
                }
            } else {
                BandwidthEditReview(label, configured, field, restartNote, onCancel = { editing = null; importedTarget = null },
                    initialTarget = importedTarget, timed = timed != null) { target, until ->
                    applying = true
                    scope.launch {
                        val outcome = try {
                            editor.apply(configured, field, target)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            BandwidthEditOutcome.Uncertain(tr("common.the_clients_reply_was_lost_refresh_before",
                                "The client's reply was lost; refresh before trying again"))
                        }
                        result = editOutcomeText(fieldName(field), outcome)
                        if (timed != null) TimedLimits.record(context, timed, field, configured, target, until, outcome)
                            ?.let { result += " $it" }
                        editing = null
                        importedTarget = null
                        applying = false
                        // Every outcome is followed by a fresh read; nothing is ever re-sent.
                        refresh++
                    }
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("native_bandwidth_settings.refresh_bandwidth_limits",
                "Refresh bandwidth limits")) }
    }
}

/**
 * One field's change, reviewed before it is sent: a whole number of the client's own speed step,
 * or Unlimited where the client can express it. Applying affects every transfer on the client.
 */
@Composable
private fun BandwidthEditReview(
    label: String, reviewed: NativeBandwidth, field: BandwidthField, restartNote: String?,
    onCancel: () -> Unit, initialTarget: BandwidthTarget? = null,
    timed: Boolean = false, onApply: (BandwidthTarget, Long?) -> Unit
) {
    val step = reviewed.nativeStepBytes ?: 1024L
    val stepName = if (step == 1024L) "KiB/s" else if (step == 1000L) "kB/s" else "× ${Units.bytes(step)}/s"
    var draft by remember(field) { mutableStateOf("") }
    var target by remember(field, reviewed, initialTarget) { mutableStateOf(initialTarget) }
    var until by remember(field, reviewed, initialTarget) { mutableStateOf<Long?>(null) }
    val unlimitedAllowed = ClientBandwidthEditor.representable(reviewed, field, BandwidthTarget.Unlimited) == null
    val chosen = target
    if (chosen == null) {
        val steps = draft.toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE.toLong() }
        OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(10) },
            label = { Text(tr("native_bandwidth_settings.new", "New {fieldName} ({stepName})", fieldName(field), stepName)) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { target = BandwidthTarget.Limit(requireNotNull(steps) * step) }, enabled = steps != null,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_limit", "Review limit")) }
            if (unlimitedAllowed) OutlinedButton(onClick = { target = BandwidthTarget.Unlimited },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_unlimited", "Review unlimited")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    } else {
        val value = when (chosen) {
            BandwidthTarget.Unlimited -> tr("common.unlimited_2", "unlimited")
            is BandwidthTarget.Stored -> tr("native_bandwidth_settings.saved_only",
                "{bytesPerSecond} {stepName} (saved only)",
                chosen.bytesPerSecond / step, stepName)
            is BandwidthTarget.Limit -> rate(chosen.bytesPerSecond)
        }
        if (chosen is BandwidthTarget.Stored) {
            Text(tr("native_bandwidth_settings.restore_the_on_to_the_normal_limit",
                "Restore the {fieldName} on {label} to {value}? The normal limit stays off. Alternative speeds and their schedule " +
                "stay unchanged.",
                fieldName(field), label, value))
        } else Text(tr("native_bandwidth_settings.set_the_on_to_this_changes_the",
            "Set the {fieldName} on {label} to {value}? This changes the client itself and applies to every transfer on it, not only " +
            "those added with Chunks.{restartNote}",
            fieldName(field), label, value, restartNote?.let { " $it" }.orEmpty()))
        if (timed && chosen !is BandwidthTarget.Stored && (field == BandwidthField.DOWNLOAD || field == BandwidthField.UPLOAD))
            TimedSwitchChoice(until, limit = true) { until = it }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen, until) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_change",
                "Apply change")) }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}

private fun editableFields(value: NativeBandwidth): List<BandwidthField> = buildList {
    add(BandwidthField.DOWNLOAD)
    add(BandwidthField.UPLOAD)
    if (value.alternate != null) {
        add(BandwidthField.ALTERNATE_DOWNLOAD)
        add(BandwidthField.ALTERNATE_UPLOAD)
    }
}

private fun fieldName(field: BandwidthField): String = when (field) {
    BandwidthField.DOWNLOAD -> tr("common.download_limit", "download limit")
    BandwidthField.UPLOAD -> tr("common.upload_limit", "upload limit")
    BandwidthField.ALTERNATE_DOWNLOAD -> tr("native_bandwidth_settings.alternative_download_limit", "alternative download limit")
    BandwidthField.ALTERNATE_UPLOAD -> tr("native_bandwidth_settings.alternative_upload_limit", "alternative upload limit")
}

private fun speedModeOutcomeText(alternative: Boolean, outcome: SettingEditOutcome<NativeBandwidth>): String {
    val mode = if (alternative) tr("native_bandwidth_settings.alternative", "alternative") else tr("native_bandwidth_settings.normal", "normal")
    return when (outcome) {
        is SettingEditOutcome.Verified -> tr("native_bandwidth_settings.switched_the_client_now_reports_its_limits",
            "Switched: the client now reports its {mode} limits active.",
            mode)
        is SettingEditOutcome.Unchanged -> tr("native_bandwidth_settings.no_change_sent_the_client_already_reports",
            "No change sent: the client already reports its {mode} limits active.",
            mode)
        is SettingEditOutcome.ChangedSinceReview ->
            tr("native_bandwidth_settings.no_change_sent_the_clients_limits_or",
                "No change sent: the client's limits or mode changed since you reviewed them. Check the current values.")
        is SettingEditOutcome.Refused -> tr("common.no_change_sent", "No change sent: {removeSuffix}.", outcome.reason.removeSuffix("."))
        is SettingEditOutcome.Pending -> tr("native_bandwidth_settings.sent_but_the_client_does_not_yet",
            "Sent, but the client does not yet report its {mode} limits active. Refresh to check.",
            mode)
        is SettingEditOutcome.Uncertain -> tr("native_bandwidth_settings.not_confirmed_nothing_will_be_re_sent",
            "Not confirmed: {removeSuffix}. Nothing will be re-sent.",
            outcome.reason.removeSuffix("."))
    }
}

private fun editOutcomeText(name: String, outcome: BandwidthEditOutcome): String = when (outcome) {
    is BandwidthEditOutcome.Verified -> tr("common.changed_the_client_now_reports_the_new",
        "Changed: the client now reports the new {name}.",
        name)
    is BandwidthEditOutcome.Unchanged -> tr("common.no_change_sent_the_client_already_reports",
        "No change sent: the client already reports that {name}.",
        name)
    is BandwidthEditOutcome.ChangedSinceReview ->
        tr("native_bandwidth_settings.no_change_sent_the_clients_limits_changed",
            "No change sent: the client's limits changed since you reviewed them. Check the current values.")
    is BandwidthEditOutcome.Refused -> tr("common.no_change_sent", "No change sent: {removeSuffix}.", outcome.reason.removeSuffix("."))
    is BandwidthEditOutcome.Pending ->
        tr("common.the_client_accepted_the_request_but_does",
            "The client accepted the request but does not yet report exactly the new {name}. Check before trying again.",
            name)
    is BandwidthEditOutcome.Uncertain ->
        tr("common.not_confirmed_the_client_may_have_changed",
            "Not confirmed: the client may have changed the {name}. Check the current values before trying again.",
            name)
}

private fun rate(bytes: Long): String = "${Units.bytes(bytes)}/s"

/**
 * Measured on rTorrent 0.9.8 (ClientSettingsPersistenceInteropTest): global throttles and the
 * per-transfer peer limit revert to rtorrent.rc on restart. Transmission, qBittorrent and Deluge
 * persisted every family across a real daemon restart.
 */
internal val RTORRENT_LIVE_ONLY_NOTE: String get() =
    tr("native_bandwidth_settings.rtorrent_forgets_this_change_when_it_restarts",
        "rTorrent forgets this change when it restarts unless its configuration file sets the same value.")

private fun configuredBandwidthLines(value: NativeBandwidth, rate: (Long) -> String = ::rate): List<String> = buildList {
    fun limit(label: String, limit: NativeBandwidth.Limit): String = when {
        limit.enabled -> tr("native_bandwidth_settings.limit", "{label} limit · {bytesPerSecond}", label, rate(limit.bytesPerSecond))
        limit.bytesPerSecond > 0 -> tr("native_bandwidth_settings.limit_off_saved",
            "{label} limit off · saved {bytesPerSecond}",
            label, rate(limit.bytesPerSecond))
        else -> tr("native_bandwidth_settings.limit_off", "{label} limit off", label)
    }
    add(limit(tr("common.download", "Download"), value.download))
    add(limit(tr("common.upload", "Upload"), value.upload))
    value.alternate?.let {
        add(if (it.enabled) tr("native_bandwidth_settings.alternative_limits_active", "Alternative limits active") else tr("native_bandwidth_settings.alternative_limits_inactive",
            "Alternative limits inactive"))
        fun alternate(bytes: Long) = if (it.zeroIsUnlimited && bytes == 0L) tr("common.unlimited", "Unlimited") else rate(bytes)
        add(tr("native_bandwidth_settings.alternative_download", "Alternative download · {alternate}", alternate(it.downloadBytesPerSecond)))
        add(tr("native_bandwidth_settings.alternative_upload", "Alternative upload · {alternate}", alternate(it.uploadBytesPerSecond)))
    }
}

private fun effectiveBandwidthLines(value: EffectiveBandwidth, rate: (Long) -> String = ::rate): List<String> = listOf(
    if (value.alternateMode) tr("native_bandwidth_settings.alternative_limits_active", "Alternative limits active") else tr("native_bandwidth_settings.normal_limits_active", "Normal limits active"),
    tr("native_bandwidth_settings.effective_download",
        "Effective download · {effectiveRate}",
        effectiveRate(value.downloadBytesPerSecond, rate)),
    tr("native_bandwidth_settings.effective_upload", "Effective upload · {effectiveRate}", effectiveRate(value.uploadBytesPerSecond, rate)),
    tr("native_bandwidth_settings.saved_limits_for_the_inactive_mode_are",
        "Saved limits for the inactive mode are unavailable from this client.")
)

private fun effectiveRate(bytes: Long, rate: (Long) -> String = ::rate): String =
    if (bytes == 0L) tr("common.unlimited", "Unlimited") else rate(bytes)

private fun exactRate(bytes: Long): String = "$bytes B/s"
