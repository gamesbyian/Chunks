package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only admission for the existing canonical selection. The caller supplies
 * its exact privacy/session epoch and only the currently visible rows; there is
 * no saved-profile sign-in, engine startup, or implicit inventory scan.
 */
@Composable
internal fun CombinedSelectedFileSearch(
    selected: Set<UnifiedTransferKey>,
    visible: List<UnifiedTransferObservation>,
    sources: Map<EnvironmentId, EnvironmentTransferSnapshot>,
    labels: Map<EnvironmentId, String>,
    server: CombinedServerSource?,
    serverId: EnvironmentId?,
    localAllowed: Boolean,
    serverAllowed: Boolean,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>,
    protocolAllowed: Set<EnvironmentId>,
    protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    /** The latest reads of each client, for the ones that address a job only through its own list. */
    protocolListings: Map<EnvironmentId, CombinedReadOnlyProtocolListing>,
    viewWitness: Any,
    viewStillCurrent: () -> Boolean,
    priorityRun: SelectedFilePriorityRun,
    /** Owned by the list screen: results close whenever a list refreshes. */
    priorityScope: kotlinx.coroutines.CoroutineScope,
    priorityOwnerCurrent: () -> Boolean,
    onOpen: (UnifiedTransferKey) -> Unit,
    query: String? = null,
    inventory: TransferFileInventory? = null,
    includedClientsUnavailable: Boolean = false,
    privacyScopes: Map<EnvironmentId, String?> = emptyMap()
) {
    val selectedSearch = query == null
    if (selectedSearch) SelectedFilePriorityReceipt(priorityRun)
    if (selectedSearch && selected.isEmpty()) return
    if (selectedSearch && selected.size > SelectedFileSearch.MAX_TRANSFERS) {
        androidx.compose.material3.Text(tr("combined_selected_file_search.find_files_select_at_most_transfers_for",
            "Find files: select at most {maxTRANSFERS} transfers for one search.",
            SelectedFileSearch.MAX_TRANSFERS))
        return
    }
    val visibleByKey = remember(visible, selected, selectedSearch) {
        visible.asSequence().filter { !selectedSearch || it.key in selected }.associateBy { it.key }
    }
    // Do not silently narrow a previously selected batch after filters change.
    if (selectedSearch && visibleByKey.keys != selected) {
        androidx.compose.material3.Text(tr("combined_selected_file_search.some_selected_transfers_are_hidden_clear_the",
            "Some selected transfers are hidden. Clear the selection before finding files."))
        return
    }
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val localEngine = LocalEngineHolder.current()
    val remote = verifiedCombinedLifecycleOwner(server, serverId)
    val localNow = rememberUpdatedState(localAllowed)
    val serverNow = rememberUpdatedState(serverAllowed)
    val remoteNow = rememberUpdatedState(remote)
    val profilesByEnvironment = remember(protocolProfiles) { protocolProfiles.uniqueRowsBy { it.environment } }
    val profilesNow = rememberUpdatedState(profilesByEnvironment)
    val serverRoster = remember(remote, server?.transfers) {
        if (remote == null) emptyMap()
        else server?.transfers.orEmpty().uniqueRowsBy { it.hash.lowercase(java.util.Locale.ROOT) }
    }
    val registeredSearch = remember(profilesByEnvironment, protocolAllowed, protocolListings) {
        buildMap {
            for (environment in protocolAllowed) {
                val profile = profilesByEnvironment[environment] ?: continue
                val read = RegisteredClientFiles.search(profile, protocolListings[environment]) ?: continue
                put(environment, read)
            }
        }
    }
    val protocolAllowedNow = rememberUpdatedState(protocolAllowed)
    val ownerNow = rememberUpdatedState(protocolOwnerCurrent)
    val sourceNow = rememberUpdatedState(sources)
    val visibleNow = rememberUpdatedState(visibleByKey.keys)
    val viewNow = rememberUpdatedState(viewStillCurrent)

    // Not the list's own order: a list sorted by speed moves its rows all the time, and that must not end a search.
    val ordered = remember(visibleByKey) {
        visibleByKey.values.sortedWith(compareBy({ it.displayName }, { it.key.environment.value }, { it.key.storedIdentity() }))
    }
    val targets = ordered.map { row ->
        val exact = row.key
        val env = exact.environment
        val profile = profilesByEnvironment[env]
        val registration = row.qbittorrentRegistration
        val currentSource = sources[env]?.canClaimCompleteLiveInventory == true
        val registered = if (currentSource) registeredSearch[env]?.invoke(exact) else null
        val verifiedServer = currentSource && env == serverId && serverAllowed && remote != null &&
            exact.identity.v2 == null && serverRoster[exact.infoHash] != null
        val ownerCheck: () -> Boolean = when {
            env == EnvironmentSnapshots.LOCAL -> {
                { localNow.value && localEngine != null && LocalEngineHolder.current() === localEngine }
            }
            env == serverId -> {
                { serverNow.value && remote != null && remoteNow.value === remote }
            }
            profile != null -> {
                { env in protocolAllowedNow.value &&
                    profilesNow.value[env]?.identityWitness == profile.identityWitness &&
                    ownerNow.value(profile) }
            }
            else -> { { false } }
        }
        val read: (suspend () -> List<io.github.gamesbyian.chunks.rpc.ClientFile>)? =
            if (!currentSource) null else when {
                env == EnvironmentSnapshots.LOCAL && localAllowed && localEngine != null -> {
                    { withContext(Dispatchers.IO) {
                        if (LocalEngineHolder.current() !== localEngine) throw java.io.IOException(tr("combined_selected_file_search.local_engine_changed",
                            "Local engine changed"))
                        val files = localEngine.readSearchFiles(exact.identity, SelectedFileSearch.MAX_FILES_PER_TRANSFER)
                            ?: throw java.io.IOException(tr("combined_selected_file_search.could_not_confirm_the_selected_local_identity",
                                "Could not confirm the selected Local identity and files"))
                        if (LocalEngineHolder.current() !== localEngine) throw java.io.IOException(tr("combined_selected_file_search.local_engine_changed",
                            "Local engine changed"))
                        files.map { LocalTorrentClient.fileOf(it) }
                    } }
                }
                registration != null && registration.identity == exact.identity && profile != null &&
                    profile.operations != null && env in protocolAllowed -> {
                    {
                        val operations = requireNotNull(profile.operations).invoke()
                        val client = operations.client as? io.github.gamesbyian.chunks.rpc.QBittorrentClient
                            ?: throw java.io.IOException(tr("combined_selected_file_search.changed_file_search_client",
                                "Changed file search client"))
                        val version = withContext(Dispatchers.IO) { operations.session().version }
                        if (!ownerCheck() || !viewNow.value() || exact !in visibleNow.value ||
                            sourceNow.value[env]?.canClaimCompleteLiveInventory != true)
                            throw java.io.IOException(tr("combined_selected_file_search.file_search_owner_changed",
                                "File search owner changed"))
                        withContext(Dispatchers.IO) { client.reportedSearchFiles(registration, version) }
                            ?: throw java.io.IOException(tr("combined_selected_file_search.unable_to_verify_both_remote_file_observations",
                                "Unable to verify both remote file observations"))
                    }
                }
                exact.identity.v2 != null -> null
                verifiedServer && remote != null -> {
                    { withContext(Dispatchers.IO) {
                        RTorrentClientAdapter(remote).searchFiles(exact.infoHash, SelectedFileSearch.MAX_FILES_PER_TRANSFER)
                    } }
                }
                profile != null && profile.operations != null && env in protocolAllowed -> {
                    { withContext(Dispatchers.IO) { requireNotNull(profile.operations).invoke().client.searchFiles(exact.infoHash, SelectedFileSearch.MAX_FILES_PER_TRANSFER) } }
                }
                registered != null -> {
                    { withContext(Dispatchers.IO) { registered.read(SelectedFileSearch.MAX_FILES_PER_TRANSFER) } }
                }
                else -> null
            }
        val changeOperations = if (selectedSearch && read != null) {
            registered?.operations ?: priorityOperations(env, exact, app, remote, profile,
                verifiedServer = verifiedServer, reported = registration != null && registration.identity == exact.identity)
        } else null
        val routeRow = row.takeIf { selectedSearch && ordered.size == 1 }
        SelectedFileSearch.Target(
            key = exact,
            clientLabel = labels[env] ?: tr("common.client", "Client"),
            transferName = row.displayName,
            metadataPending = row.metadataPending,
            read = read,
            requiresDefinition = registration != null,
            routeRow = routeRow,
            routeLabels = if (routeRow == null) emptyMap() else labels.entries
                .filter { sources[it.key]?.canClaimCompleteLiveInventory == true }
                .associate { it.key.value to it.value },
            writer = if (read == null || changeOperations == null) null else SelectedFilePriority.Writer(
                generation = when {
                    env == EnvironmentSnapshots.LOCAL -> EnvironmentSnapshots.LOCAL.value
                    profile != null -> profile.identityWitness
                    else -> requireNotNull(remote).commandGeneration
                },
                authorized = { priorityOwnerCurrent() && ownerCheck() },
                ready = { env != EnvironmentSnapshots.LOCAL || !LocalMutationFence.revision.blocksMutations() },
                reported = registration?.takeIf { exact.identity.v2 != null },
                operations = changeOperations
            ),
            authorized = {
                viewNow.value() && exact in visibleNow.value &&
                    sourceNow.value[env]?.canClaimCompleteLiveInventory == true && ownerCheck()
            }
        )
    }
    // A live source becoming stale, an engine replacement or an owner change
    // drops the completed result even if the selected hash remains identical.
    val readWitness = listOf(viewWitness, ordered.map { it.localRegistration }, localEngine, remote, ordered.map { it.qbittorrentRegistration }, targets.map {
        Triple(it.key, it.read != null, it.metadataPending)
    })
    if (query != null && inventory != null) {
        UnifiedFileResults(query, targets, readWitness, inventory, includedClientsUnavailable,
            viewCurrent = { viewNow.value() }, onOpen = onOpen) { match, target ->
            val row = visibleByKey[match.key]
            val listed = ListedFile(match.index, match.path, match.sizeBytes, match.completedBytes)
            if (row != null && target.authorized()) when {
                match.key.environment == EnvironmentSnapshots.LOCAL && localEngine != null -> {
                    val source = androidx.compose.runtime.remember(row, localEngine) {
                        localFileSource(app, match.key.infoHash, { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }, row)
                    }
                    FileActionsHost(source, match.key, enabled = target.authorized()) { FileActionsButton(listed) }
                }
                privacyScopes[match.key.environment] != null -> {
                    val profile = profilesNow.value[match.key.environment]
                    val registration = row.qbittorrentRegistration
                    val api = androidx.compose.runtime.remember(remote, profile?.identityWitness, match.key.environment, registration) {
                        val client = if (match.key.environment == serverId && remote != null) RTorrentClientAdapter(remote)
                            else profile?.operations?.invoke()?.client
                        when {
                            registration != null && client is io.github.gamesbyian.chunks.rpc.QBittorrentClient &&
                                registration.identity == match.key.identity ->
                                io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView(client, registration)
                            match.key.identity.v2 == null -> client
                            else -> null
                        }
                    }
                    if (api != null && (api.reportsMetainfo || api.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.RTORRENT)) {
                        val owner = DetailCopyOwner(readWitness, privacyScopes[match.key.environment]) { target.authorized() }
                        val hash = registration?.locator ?: match.key.infoHash
                        RemoteFileActions(match.key.environment.value, match.clientLabel, hash, api,
                            current = target.authorized(), owner = owner, registered = registration?.identity,
                            metainfo = { if (match.key.environment == serverId && remote != null) remote.readOriginalMetainfo(it)
                                else api.metainfo(it) }) { FileActionsButton(listed) }
                    }
                }
                else -> Unit
            }
        }
        return
    }
    SelectedFileSearchSection(
        targets = targets,
        viewWitness = readWitness,
        viewCurrent = {
            viewNow.value() && visibleNow.value == selected &&
                targets.all { it.read == null || it.authorized() }
        },
        priorityRun = priorityRun,
        onPriority = { files, priority ->
            ProtocolOperationReceipts.install(app)
            priorityRun.start(priorityScope, files, priority,
                targets.mapNotNull { target -> target.writer?.let { target.key to it } }.toMap())
        },
        onOpen = onOpen
    )
}

/**
 * The shared file-priority workflow. A v2 or hybrid job on this device is changed under its verified identity; on
 * qBittorrent it goes through that client's own reviewed change of one stopped registration.
 */
private fun priorityOperations(
    env: EnvironmentId, exact: UnifiedTransferKey, app: android.content.Context,
    remote: io.github.gamesbyian.chunks.rpc.RTorrentRemote?, profile: CombinedReadOnlyProtocolProfile?,
    verifiedServer: Boolean, reported: Boolean
): (() -> io.github.gamesbyian.chunks.rpc.ClientOperations)? {
    return when {
        env == EnvironmentSnapshots.LOCAL -> {
            { io.github.gamesbyian.chunks.rpc.ClientOperations(
                LocalTorrentClient.forApp(app, verified = exact.identity.takeIf { it.v2 != null })) }
        }
        exact.identity.v2 != null -> if (reported) profile?.operations else null
        verifiedServer && remote != null -> {
            { io.github.gamesbyian.chunks.rpc.ClientOperations(RTorrentClientAdapter(remote)) }
        }
        else -> profile?.operations
    }
}

/** One tap instead of one per row; hidden when everything the list shows is already selected. */
@Composable
internal fun SelectAllForFileSearch(selected: Set<UnifiedTransferKey>, shown: List<UnifiedTransferObservation>,
                                    select: (Set<UnifiedTransferKey>) -> Unit) {
    val all = androidx.compose.runtime.remember(shown) { shown.mapTo(HashSet()) { it.key } }
    if (all.isEmpty() || all.size > SelectedFileSearch.MAX_TRANSFERS || selected == all) return
    OutlinedButton(onClick = { select(all.toSet()) }, modifier = androidx.compose.ui.Modifier.heightIn(min = 48.dp)
        .testTag("transfers-find-files-all")) { androidx.compose.material3.Text(tr("combined_selected_file_search.select_all_shown",
            "Select all {allCount} shown",
            all.size)) }
}
