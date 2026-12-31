package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome
import io.github.gamesbyian.chunks.engine.LocalWebSeedView
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.tr

internal fun LocalDetailsPort.verifiedWebSeeds(expected: UnifiedTransferObservation): LocalWebSeedView? =
    readVerifiedSources(expected) { webSeedView(it) }

/**
 * O220 web seeds in canonical Local Details: each web seed by scheme and host only (the rest of its
 * address is never shown), plain HTTP named as unencrypted, the traffic now coming from web-seed
 * connections, and the person's own reviewed add and remove. Read on expand, Refresh or after a change,
 * off the main thread; changes go through the shared local change fence.
 */
@Composable
internal fun LocalDetailsWebSeeds(
    expected: UnifiedTransferObservation,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit
) {
    val infoHash = expected.key.identity.legacyLocator()
    val startOpen = startsOpen()
    var expanded by rememberSaveable(infoHash) { mutableStateOf(startOpen) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    val view = rememberLocalDetailsRead(infoHash, expected, expanded, refresh) {
        engine()?.verifiedWebSeeds(expected)
    }
    PartDisclosure(tr("common.web_seeds", "Web seeds"), expanded, tr("local_details_web_seeds.web_seeds", "Web seeds…"), tr("local_details_web_seeds.hide_web_seeds", "Hide web seeds"), ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS) { expanded = !expanded }
    if (!expanded) return
    // Not saveable: a typed address may hold a private path and must not enter saved state.
    var replacing by remember(infoHash, view?.replacementWitness, refresh, revision) { mutableStateOf<String?>(null) }
    var confirming by remember(infoHash, view?.editWitness, refresh, revision) { mutableStateOf<String?>(null) }
    val roster = view?.editWitness
    var adding by remember(infoHash, roster, refresh, revision) { mutableStateOf(false) }
    var address by remember(infoHash, roster) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val current = view
        val witness = current?.replacementWitness
        val selected = replacing
        if (current != null && witness != null && selected != null && selected in current.tokens) {
            val label = localWebSeedName(current.seeds[current.tokens.indexOf(selected)])
            WebSeedReplacement(label, locked, { replacing = null }) { proposed ->
                replacing = null
                change { port ->
                    val outcome = port.replaceWebSeed(infoHash, witness, selected, proposed)
                    if (outcome == LocalWebSeedEditOutcome.UNCONFIRMED)
                        tr("local_details_web_seeds.replacement_unconfirmed_both_addresses_may_be_present",
                            "Replacement unconfirmed. Both addresses may be present. Refresh before starting or editing.")
                    else localWebSeedEditFeedback(outcome)
                }
            }
            return@Column
        }
        OutlinedButton(onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REFRESH)
        ) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_details_web_seeds.refresh_web_seeds", "Refresh web seeds")) }
        val lines = remember(current) { localWebSeedLines(current) }
        if (current == null || current.seeds.isEmpty() || current.tokens.size != current.seeds.size) {
            for (line in lines) Text(line, style = MaterialTheme.typography.bodySmall)
        } else {
            Text(lines.first(), style = MaterialTheme.typography.bodySmall)
            val occurrences = remember(current.seeds) { current.seeds.groupingBy { it }.eachCount() }
            for ((index, seed) in current.seeds.withIndex()) {
                val token = current.tokens[index]
                Text(lines[index + 1], style = MaterialTheme.typography.bodySmall)
                val name = localWebSeedName(seed)
                if (roster == null) continue
                if (seed.first.isEmpty() || occurrences[seed] != 1) {
                    Text(tr("local_details_web_seeds.removal_needs_a_readable_distinct_server_label",
                        "Removal needs a readable, distinct server label."))
                    continue
                }
                if (confirming == token) {
                    Text(tr("local_details_web_seeds.remove_from_this_transfer_files_already_downloaded",
                        "Remove {name} from this transfer? Files already downloaded stay, and other sources are not changed.",
                        name),
                        style = MaterialTheme.typography.bodySmall)
                    ResponsiveActionGroup(maxColumns = 2) { cell ->
                        OutlinedButton(
                            onClick = { confirming = null; change { port -> localWebSeedEditFeedback(port.removeWebSeed(infoHash, roster, token)) } },
                            enabled = !locked,
                            modifier = cell.testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REMOVE_CONFIRM)
                        ) { Text(tr("local_details_web_seeds.remove_web_seed", "Remove web seed")) }
                        OutlinedButton(onClick = { confirming = null },
                            modifier = cell) { Text(tr("local_details_web_seeds.keep_web_seed", "Keep web seed")) }
                    }
                } else OutlinedButton(
                    onClick = { adding = false; confirming = token },
                    enabled = !locked,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REMOVE)
                ) { Text(tr("common.remove_2", "Remove {name}…", name)) }
                if (witness != null && confirming == null && seed.first.isNotEmpty() &&
                    occurrences[seed] == 1) {
                    OutlinedButton(onClick = { adding = false; replacing = token }, enabled = !locked,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_details_web_seeds.replace",
                            "Replace {name}…",
                            name)) }
                }
            }
            for (line in lines.drop(current.seeds.size + 1)) Text(line, style = MaterialTheme.typography.bodySmall)
            if (witness == null || occurrences.size != current.seeds.size)
                Text(tr("local_details_web_seeds.replacement_needs_a_stopped_public_transfer_with",
                    "Replacement needs a stopped public transfer with verified identity, a distinct server label and fewer than 20 " +
                    "web seeds."),
                    style = MaterialTheme.typography.bodySmall)
        }
        if (roster == null)
            Text(tr("local_details_web_seeds.check_the_full_registration_and_refresh_after",
                "Check the full registration and refresh after stopping outside the automatic queue."))
        if (current != null && roster == null)
            Text(tr("local_details_web_seeds.changes_need_a_complete_list_from_a",
                "Changes need a complete list from a public transfer with metadata. Refresh to check again."))
        if (roster != null) {
            val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            OutlinedTextField(
                value = address, onValueChange = { address = it },
                label = { Text(tr("local_details_web_seeds.web_seed_address_to_add", "Web seed address to add")) }, singleLine = true, enabled = !locked, readOnly = adding,
                isError = address.length > 2048,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_ADDRESS))
            if (address.length > 2048) Text(tr("local_details_web_seeds.use_an_address_of_at_most_2",
                "Use an address of at most 2,048 characters."))
            if (adding) {
                Text(tr("local_details_web_seeds.this_server_may_receive_file_requests_immediately",
                    "This server may receive file requests immediately. The full address can appear in exports. Use a trusted server " +
                    "and avoid private links. HTTP traffic is unencrypted."))
                val proposed = address
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = {
                        if (adding && address == proposed) {
                            adding = false
                            change { port -> localWebSeedEditFeedback(port.addWebSeed(infoHash, roster, proposed)) }
                        }
                    }, enabled = !locked, modifier = place) { Text(tr("local_details_web_seeds.confirm_web_seed", "Confirm web seed")) }
                    OutlinedButton(onClick = { adding = false }, modifier = place) { Text(tr("local_details_web_seeds.edit_web_seed_address",
                        "Edit web seed address")) }
                }
            } else OutlinedButton(
                onClick = { confirming = null; adding = true },
                enabled = !locked && address.isNotBlank() && address.length <= 2048,
                modifier = button.testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_ADD)
            ) { Text(tr("local_details_web_seeds.review_web_seed", "Review web seed")) }
        }
    }
}

internal fun localWebSeedName(seed: Pair<String, String>): String =
    if (seed.first.isEmpty()) tr("local_details_web_seeds.web_seed_with_an_unreadable_address", "Web seed with an unreadable address")
    else "${seed.second} (${seed.first.uppercase(java.util.Locale.ROOT)})"

internal fun localWebSeedLine(seed: Pair<String, String>): String = when (seed.first) {
    "" -> tr("local_details_web_seeds.a_web_seed_with_an_unreadable_address", "A web seed with an unreadable address.")
    "http" -> tr("local_details_web_seeds.http_not_encrypted_the_network_can_see",
        "{second} (HTTP, not encrypted: the network can see what is downloaded from it).",
        seed.second)
    else -> "${seed.second} (HTTPS)."
}

internal fun localWebSeedLines(view: LocalWebSeedView?): List<String> {
    if (view == null) return listOf(tr("local_details_web_seeds.web_seeds_could_not_be_read_the",
        "Web seeds could not be read. The local engine may not be running."))
    val support = tr("local_details_web_seeds.local_uses_bep_19_file_mirrors_this",
        "Local uses BEP 19 file mirrors. This engine cannot use legacy BEP 17 HTTP seeds.")
    if (view.seeds.isEmpty()) return listOf(tr("local_details_web_seeds.this_transfer_has_no_web_seeds_web",
        "This transfer has no web seeds. Web seeds are web servers that also hold the files."), support)
    return buildList {
        add(tr("local_details_web_seeds.web_seeds_are_web_servers_that_also",
            "Web seeds are web servers that also hold the files. Every piece from them is checked like a piece from a peer. They are " +
            "shown by address only."))
        for ((index, seed) in view.seeds.withIndex()) {
            val count = view.observedErrors.getOrNull(index) ?: 0
            add(localWebSeedLine(seed) + if (count > 0)
                tr("local_details_web_seeds.recent_error_reports_for_this_address_on",
                    " Recent error reports for this address on this transfer · {count}. Refresh for current activity.",
                    count) else "")
        }
        add(support)
        view.connectionLimit?.let {
            add(tr("local_details_web_seeds.running_web_seed_limit_per_transfer_existing",
                "Running web seed limit · {value} per transfer. Existing connections can stay open above a lower limit.",
                it))
        }
        add(if (view.connected == 0) tr("local_details_web_seeds.no_web_seed_is_in_use_now",
            "No web seed is in use now. The engine uses them while it still wants data.")
            else tr("local_details_web_seeds.web_seed_connection_in_use_now_received",
                "{connected} web seed {connected, plural, one {connection} other {connections}} in use now: {receivedWhileConnected} " +
                "received over {connected, plural, one {it} other {them}}, {downBytesPerSecond}/s.",
                view.connected, Units.bytes(view.receivedWhileConnected), Units.bytes(view.downBytesPerSecond.toLong())))
    }
}

internal fun localWebSeedEditFeedback(outcome: LocalWebSeedEditOutcome): String = when (outcome) {
    LocalWebSeedEditOutcome.APPLIED -> tr("local_details_web_seeds.the_web_seeds_for_this_transfer_are",
        "The web seeds for this transfer are changed and saved.")
    LocalWebSeedEditOutcome.APPLIED_NOT_SAVED ->
        tr("local_details_web_seeds.the_web_seeds_are_changed_but_saving",
            "The web seeds are changed, but saving them could not be confirmed. The change may not be kept after a restart.")
    LocalWebSeedEditOutcome.PRIVATE -> tr("local_details_web_seeds.a_private_torrents_files_come_only_from",
        "A private torrent's files come only from its own swarm, and a transfer whose file information has not arrived cannot use a " +
        "web seed, so web seeds are not changed here. Nothing was changed.")
    LocalWebSeedEditOutcome.INVALID ->
        tr("local_details_web_seeds.that_is_not_a_web_seed_address",
            "That is not a web seed address. Use an http or https address with a host and no spaces. Nothing was changed.")
    LocalWebSeedEditOutcome.CREDENTIALS -> tr("local_details_web_seeds.that_address_contains_a_user_name_or",
        "That address contains a user name or password. Chunks would keep it and send it to the server, so it is not added. Nothing " +
        "was changed.")
    LocalWebSeedEditOutcome.DUPLICATE -> tr("local_details_web_seeds.that_web_seed_is_already_listed_nothing",
        "That web seed is already listed. Nothing was changed.")
    LocalWebSeedEditOutcome.LIMIT -> tr("local_details_web_seeds.this_transfer_already_has_twenty_web_seeds",
        "This transfer already has twenty web seeds. Nothing was changed.")
    LocalWebSeedEditOutcome.CHANGED -> tr("local_details_web_seeds.the_web_seeds_changed_since_they_were",
        "The web seeds changed since they were shown. Refresh and review them again. Nothing was changed.")
    LocalWebSeedEditOutcome.UNCONFIRMED -> tr("common.the_engine_did_not_confirm_the_change",
        "The engine did not confirm the change. Refresh before another change; nothing was retried.")
    LocalWebSeedEditOutcome.NOT_FOUND -> tr("common.this_transfer_is_no_longer_on_this_2",
        "This transfer is no longer on this device. Nothing was changed.")
}

@Composable
private fun WebSeedReplacement(name: String, locked: Boolean, cancel: () -> Unit, apply: (String) -> Unit) {
    var draft by remember(name) { mutableStateOf("") }
    var reviewing by remember(name) { mutableStateOf(false) }
    Text(tr("local_details_web_seeds.replace_on_this_stopped_transfer", "Replace {name} on this stopped transfer", name))
    Text(tr("local_details_web_seeds.use_a_public_https_address_without_login",
        "Use a public HTTPS address without login, query, fragment or custom port. End folder addresses with /."))
    val problem = try {
        io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.validateMirror(draft, single = true)
        false
    } catch (_: IllegalArgumentException) { true }
    OutlinedTextField(value = draft, onValueChange = { draft = it }, singleLine = true,
        label = { Text(tr("local_details_web_seeds.new_https_web_seed", "New HTTPS web seed")) }, enabled = !locked, readOnly = reviewing,
        isError = draft.isNotEmpty() && problem,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth())
    if (reviewing && !problem) {
        Text(tr("local_details_web_seeds.the_new_server_can_receive_file_requests",
            "The new server can receive file requests after Start. The full address may appear in exports. The engine adds it before " +
            "removing the old address. Interruption may leave both. Downloaded files stay."))
        val reviewed = draft
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            OutlinedButton(onClick = { if (reviewing && draft == reviewed) apply(reviewed) }, enabled = !locked,
                modifier = cell) { Text(tr("local_details_web_seeds.confirm_replacement", "Confirm replacement")) }
            OutlinedButton(onClick = { reviewing = false }, modifier = cell) {
                Text(tr("local_details_web_seeds.edit_address", "Edit address"))
        }
        }
    } else OutlinedButton(onClick = { reviewing = true }, enabled = !locked && !problem,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_details_web_seeds.review_replacement",
            "Review replacement")) }
    OutlinedButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_details_web_seeds.cancel_replacement",
        "Cancel replacement")) }
}
