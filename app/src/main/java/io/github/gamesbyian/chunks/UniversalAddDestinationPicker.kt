package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.model.TransferDisplayNames
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The visible Add target is a draft edit, never an execution permission. Only
 * the independently authenticated current account may be offered as a ready
 * remote target. Saved profiles require authentication before remote Add.
 */
internal data class UniversalAddSavedDestination(val id: String, val label: String, val clientName: String = "rTorrent")

internal fun eligibleUniversalAddRemote(
    authenticatedAccountScope: String?,
    candidateAccountScope: String?
): Boolean = !authenticatedAccountScope.isNullOrBlank() &&
    authenticatedAccountScope == candidateAccountScope

/**
 * Compact labels may be duplicated because names are editable aliases, not keys.
 * Disambiguate collisions in the visible Add selector; callbacks still receive
 * immutable saved profile IDs, and the active remote uses its authenticated scope.
 */
internal fun compactUniversalAddTargetLabels(
    authenticatedName: String?,
    saved: List<UniversalAddSavedDestination>
): Pair<String?, List<UniversalAddSavedDestination>> {
    val raw = listOfNotNull(authenticatedName) + saved.map { it.label }
    val normalized = raw.map { it.trim().ifBlank { "rTorrent" } }
    val reserved = (normalized + "Local").toMutableList()
    val distinct = normalized.mapIndexed { index, label ->
        if (normalized.count { it.equals(label, true) } == 1 && !label.equals("Local", true)) label
        else {
            val profile = saved.getOrNull(index - if (authenticatedName == null) 0 else 1)
            val reference = profile?.let { protocolAccountReference(it.id) }
            if (reference != null) reserveAddLabel("$reference · $label", reserved)
            else reserveAddLabel(label, reserved)
        }
    }
    val active = if (authenticatedName == null) null else distinct.first()
    val offset = if (authenticatedName == null) 0 else 1
    return active to saved.mapIndexed { index, profile ->
        profile.copy(label = distinct[index + offset])
    }
}

// A user can also name another destination exactly like a generated label.
private fun reserveAddLabel(base: String, reserved: MutableList<String>): String {
    var candidate = base
    var ordinal = 0
    while (reserved.any { it.equals(candidate, ignoreCase = true) }) {
        candidate = "$base (${++ordinal})"
    }
    reserved.add(candidate)
    return candidate
}

/** Display only. Never derive an action target from a shortened account digest. */
internal fun protocolAccountReference(id: String): String? =
    id.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        ?.take(10)?.chunked(5)?.joinToString(" ")

internal fun protocolChoiceLabels(
    clients: List<UniversalAddSavedDestination>, otherLabels: List<String>
): List<UniversalAddSavedDestination> {
    val labels = otherLabels + clients.map { it.label }
    val reserved = labels.map { it.trim() }.toMutableList()
    return clients.map { client ->
        if (labels.count { it.trim().equals(client.label.trim(), ignoreCase = true) } == 1) client
        else {
            val ref = protocolAccountReference(client.id)
            val peers = clients.filter { protocolAccountReference(it.id) == ref }.map { it.id }.sorted()
            val prefix = if (ref != null && peers.size == 1) ref else tr("universal_add_destination_picker.account",
                "Account {indexOf}",
                peers.indexOf(client.id) + 1)
            client.copy(label = reserveAddLabel("$prefix · ${client.label.trim()}", reserved))
        }
    }
}

@Composable
internal fun UniversalAddDestinationPicker(
    addingRemotely: Boolean,
    authenticatedRemoteLabel: String?,
    savedOtherProfiles: List<UniversalAddSavedDestination>,
    enabled: Boolean,
    incomingSourceWaiting: Boolean = false,
    canReplaceIncoming: Boolean = true,
    importingSource: Boolean = false,
    sourceError: String? = null,
    onAcceptIncoming: () -> Unit = {},
    onKeepDraft: () -> Unit = {},
    onLocal: () -> Unit,
    onAuthenticatedRemote: () -> Unit,
    onConnectSaved: (String) -> Unit,
    /** Connected Transmission / qBittorrent / Deluge clients (exact typed profiles). */
    protocolDestinations: List<UniversalAddSavedDestination> = emptyList(),
    selectedProtocolId: String? = null,
    /** The saved client that was chosen and is being connected to. */
    chosenSavedId: String? = null,
    localSelected: Boolean = !addingRemotely && selectedProtocolId == null,
    showDraftOptions: Boolean = true,
    onProtocol: (String) -> Unit = {},
    /** Smart Routing's proposal (label + reason); never applied without a tap. */
    routingSuggestion: Pair<String, String>? = null,
    routingSuggestionSelected: Boolean = false,
    onUseRoutingSuggestion: () -> Unit = {}
) {
    val (activeRemoteName, otherDestinations) = compactUniversalAddTargetLabels(
        authenticatedRemoteLabel, savedOtherProfiles)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showDraftOptions && incomingSourceWaiting) {
            Text(tr("universal_add_destination_picker.another_torrent_source_was_shared_keep_the",
                "Another torrent source was shared. Keep the current draft or explicitly replace it; neither choice adds a transfer."),
                style = MaterialTheme.typography.bodyMedium)
            FlowRow(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = onAcceptIncoming, enabled = enabled && canReplaceIncoming && !importingSource,
                        modifier = place) { Text(tr("universal_add_destination_picker.use_new_source", "Use new source")) }
                    OutlinedButton(onClick = onKeepDraft, enabled = enabled && !importingSource,
                        modifier = place) { Text(tr("universal_add_destination_picker.keep_current_draft", "Keep current draft")) }
                }
            }
        }
        if (importingSource) Text(tr("universal_add_destination_picker.reading_torrent_document_no_transfer_has_been",
            "Reading .torrent document; no transfer has been submitted."),
            style = MaterialTheme.typography.bodySmall)
        sourceError?.let { SelectableMessage(it, color = MaterialTheme.colorScheme.error) }
        Text(tr("universal_add_destination_picker.add_to", "Add to"), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        routingSuggestion?.takeIf { showDraftOptions }?.let { (label, reason) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(tr("universal_add_destination_picker.smart_routing_suggests",
                    "Smart Routing suggests {label} · {reason}",
                    label, reason), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f).testTag("chunks.add.routing.suggestion"))
                if (!routingSuggestionSelected) OutlinedButton(onClick = onUseRoutingSuggestion, enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.add.routing.use")) { Text(tr("universal_add_destination_picker.use",
                        "Use {label}",
                        label)) }
            }
        }
        var query by androidx.compose.runtime.remember { mutableStateOf("") }
        val choices = protocolChoiceLabels(protocolDestinations, listOfNotNull(tr("common.local", "Local"), activeRemoteName) +
            otherDestinations.map { it.label })
        val typed = choices.filter { it.id == selectedProtocolId || matchesAccountSearch(query, it.label, it.clientName, it.id) }
        val saved = otherDestinations.filter { matchesAccountSearch(query, it.label, it.clientName, it.id) }
        if (choices.size + otherDestinations.size >= 3 || query.isNotEmpty()) {
            ClearableTransferSearchField(query, { query = it.take(120) }, tr("universal_add_destination_picker.find_remote_destination",
                "Find remote destination"))
            if (query.isNotBlank() && saved.isEmpty() && typed.none { it.id != selectedProtocolId })
                Text(tr("universal_add_destination_picker.no_other_matching_saved_destinations", "No other matching saved destinations."), style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = localSelected, enabled = enabled,
                onClick = onLocal, label = { Text(tr("common.local", "Local")) },
                modifier = Modifier.heightIn(min = 48.dp).testTag(ChunksSemantics.ADD_TARGET_DEVICE))
            activeRemoteName?.let { name ->
                FilterChip(selected = addingRemotely && selectedProtocolId == null, enabled = enabled,
                    onClick = onAuthenticatedRemote,
                    label = { Text(name) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag(ChunksSemantics.ADD_TARGET_REMOTE))
            }
            typed.forEach { client ->
                FilterChip(selected = selectedProtocolId == client.id, enabled = enabled,
                    onClick = { onProtocol(client.id) },
                    label = { Text(client.label) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.add.target.protocol." + client.id))
            }
            saved.forEach { profile ->
                // Not connected yet. Choosing it checks that exact account's saved login first, with the draft kept.
                FilterChip(selected = profile.id == chosenSavedId, enabled = enabled,
                    onClick = { if (profile.id != chosenSavedId) onConnectSaved(profile.id) },
                    label = { Text(profile.label) },
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription = tr("universal_add_destination_picker.connect_to_before_adding",
                            "Connect to {profileLabel} before adding",
                            profile.label)
                    })
            }
        }
    }
}
