package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun LocalDetailsPort.verifiedWebSeeds(expected: UnifiedTransferObservation): LocalWebSeedView? {
    val identity = expected.key.identity
    if (identity.v1 != null || identity.v2 == null || expected.key.environment != EnvironmentSnapshots.LOCAL ||
        expected.localRegistration.isNullOrBlank() || expected.localIdentityUnresolved) return null
    fun current() = exactV2Status(identity)?.let {
        it.nativeReviewToken == expected.localRegistration && it.verifiedV2Identity == identity &&
            !it.identityUnresolved && it.infoHash == identity.legacyLocator() && it.savePath == expected.reportedSaveFolder
    } == true
    if (!current()) return null
    val view = webSeedView(identity.legacyLocator()) ?: return null
    return view.takeIf { current() }
}

/**
 * O220 web seeds in canonical Local Details: each web seed by scheme and host only (the rest of its
 * address is never shown), plain HTTP named as unencrypted, the traffic now coming from web-seed
 * connections, and the person's own reviewed add and remove. Read on expand, Refresh or after a change,
 * off the main thread; changes go through the shared local change fence.
 */
@Composable
internal fun LocalDetailsWebSeeds(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    expected: UnifiedTransferObservation? = null
) {
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
    var view by remember(infoHash) { mutableStateOf<LocalWebSeedView?>(null) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[expected?.key?.infoHash ?: infoHash] ?: 0
    LaunchedEffect(infoHash, expanded, revision, refresh) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try { if (expected == null) engine()?.webSeedView(infoHash) else engine()?.verifiedWebSeeds(expected) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide web seeds" else "Web seeds…")
    }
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
                        "Replacement unconfirmed. Both addresses may be present. Refresh before starting or editing."
                    else localWebSeedEditFeedback(outcome)
                }
            }
            return@Column
        }
        OutlinedButton(onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REFRESH)
        ) { Text("Refresh web seeds") }
        val lines = localWebSeedLines(current)
        if (current == null || current.seeds.isEmpty() || current.tokens.size != current.seeds.size) {
            for (line in lines) Text(line, style = MaterialTheme.typography.bodySmall)
        } else {
            Text(lines.first(), style = MaterialTheme.typography.bodySmall)
            for ((index, seed) in current.seeds.withIndex()) {
                val token = current.tokens[index]
                Text(lines[index + 1], style = MaterialTheme.typography.bodySmall)
                val name = localWebSeedName(seed)
                if (roster == null) continue
                if (seed.first.isEmpty() || current.seeds.count { it == seed } != 1) {
                    Text("Removal needs a readable, distinct server label.")
                    continue
                }
                if (confirming == token) {
                    Text("Remove $name from this transfer? Files already downloaded stay, and other sources are not changed.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { confirming = null; change { port -> localWebSeedEditFeedback(port.removeWebSeed(infoHash, roster, token)) } },
                        enabled = !locked,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REMOVE_CONFIRM)
                    ) { Text("Remove web seed") }
                    OutlinedButton(onClick = { confirming = null },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Keep web seed") }
                } else OutlinedButton(
                    onClick = { adding = false; confirming = token },
                    enabled = !locked,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REMOVE)
                ) { Text("Remove $name…") }
                if (witness != null && confirming == null && seed.first.isNotEmpty() &&
                    current.seeds.count { it == seed } == 1) {
                    OutlinedButton(onClick = { adding = false; replacing = token }, enabled = !locked,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Replace $name…") }
                }
            }
            for (line in lines.drop(current.seeds.size + 1)) Text(line, style = MaterialTheme.typography.bodySmall)
            if (witness == null || current.seeds.distinct().size != current.seeds.size)
                Text("Replacement needs a stopped public v1 or pure-v2 transfer, a distinct server label and fewer than 20 web seeds.",
                    style = MaterialTheme.typography.bodySmall)
        }
        if (expected != null && roster == null)
            Text("Stop this v2 transfer outside the automatic queue and refresh to edit web seeds.")
        if (current != null && roster == null)
            Text("Changes need a complete list from a public transfer with metadata. Refresh to check again.")
        if (roster != null) {
            val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            OutlinedTextField(
                value = address, onValueChange = { address = it },
                label = { Text("Web seed address to add") }, singleLine = true, enabled = !locked, readOnly = adding,
                isError = address.length > 2048,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_ADDRESS))
            if (address.length > 2048) Text("Use an address of at most 2,048 characters.")
            if (adding) {
                Text("This server may receive file requests immediately. The full address can appear in exports. " +
                    "Use a trusted server and avoid private links. HTTP traffic is unencrypted.")
                val proposed = address
                OutlinedButton(onClick = {
                    if (adding && address == proposed) {
                        adding = false
                        change { port -> localWebSeedEditFeedback(port.addWebSeed(infoHash, roster, proposed)) }
                    }
                }, enabled = !locked, modifier = button) { Text("Confirm web seed") }
                OutlinedButton(onClick = { adding = false }, modifier = button) { Text("Edit web seed address") }
            } else OutlinedButton(
                onClick = { confirming = null; adding = true },
                enabled = !locked && address.isNotBlank() && address.length <= 2048,
                modifier = button.testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_ADD)
            ) { Text("Review web seed") }
        }
    }
}

internal fun localWebSeedName(seed: Pair<String, String>): String =
    if (seed.first.isEmpty()) "Web seed with an unreadable address"
    else "${seed.second} (${seed.first.uppercase(java.util.Locale.ROOT)})"

internal fun localWebSeedLine(seed: Pair<String, String>): String = when (seed.first) {
    "" -> "A web seed with an unreadable address."
    "http" -> "${seed.second} (HTTP, not encrypted: the network can see what is downloaded from it)."
    else -> "${seed.second} (HTTPS)."
}

internal fun localWebSeedLines(view: LocalWebSeedView?): List<String> {
    if (view == null) return listOf("Web seeds could not be read. The local engine may not be running.")
    val support = "Local uses BEP 19 file mirrors. This engine cannot use legacy BEP 17 HTTP seeds."
    if (view.seeds.isEmpty()) return listOf("This transfer has no web seeds. Web seeds are web servers that also hold the files.", support)
    return buildList {
        add("Web seeds are web servers that also hold the files. Every piece from them is checked like a piece " +
            "from a peer. They are shown by address only.")
        for ((index, seed) in view.seeds.withIndex()) {
            val count = view.observedErrors.getOrNull(index) ?: 0
            add(localWebSeedLine(seed) + if (count > 0)
                " Recent error reports for this address on this transfer · $count. Refresh for current activity." else "")
        }
        add(support)
        view.connectionLimit?.let {
            add("Running web seed limit · $it per transfer. Existing connections can stay open above a lower limit.")
        }
        add(if (view.connected == 0) "No web seed is in use now. The engine uses them while it still wants data."
            else "${view.connected} web seed ${if (view.connected == 1) "connection" else "connections"} in use now: " +
                "${Units.bytes(view.receivedWhileConnected)} received over ${if (view.connected == 1) "it" else "them"}, " +
                "${Units.bytes(view.downBytesPerSecond.toLong())}/s.")
    }
}

internal fun localWebSeedEditFeedback(outcome: LocalWebSeedEditOutcome): String = when (outcome) {
    LocalWebSeedEditOutcome.APPLIED -> "The web seeds for this transfer are changed and saved."
    LocalWebSeedEditOutcome.APPLIED_NOT_SAVED ->
        "The web seeds are changed, but saving them could not be confirmed. The change may not be kept after a restart."
    LocalWebSeedEditOutcome.PRIVATE -> "A private torrent's files come only from its own swarm, and a transfer whose file " +
        "information has not arrived cannot use a web seed, so web seeds are not changed here. Nothing was changed."
    LocalWebSeedEditOutcome.INVALID ->
        "That is not a web seed address. Use an http or https address with a host and no spaces. Nothing was changed."
    LocalWebSeedEditOutcome.CREDENTIALS -> "That address contains a user name or password. Chunks would keep it and " +
        "send it to the server, so it is not added. Nothing was changed."
    LocalWebSeedEditOutcome.DUPLICATE -> "That web seed is already listed. Nothing was changed."
    LocalWebSeedEditOutcome.LIMIT -> "This transfer already has twenty web seeds. Nothing was changed."
    LocalWebSeedEditOutcome.CHANGED -> "The web seeds changed since they were shown. Refresh and review them again. Nothing was changed."
    LocalWebSeedEditOutcome.UNCONFIRMED -> "The engine did not confirm the change. Refresh before another change; nothing was retried."
    LocalWebSeedEditOutcome.NOT_FOUND -> "This transfer is no longer on this device. Nothing was changed."
}

@Composable
private fun WebSeedReplacement(name: String, locked: Boolean, cancel: () -> Unit, apply: (String) -> Unit) {
    var draft by remember(name) { mutableStateOf("") }
    var reviewing by remember(name) { mutableStateOf(false) }
    Text("Replace $name on this stopped transfer")
    Text("Use a public HTTPS address without login, query, fragment or custom port. End folder addresses with /.")
    val problem = try {
        io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.validateMirror(draft, single = true)
        false
    } catch (_: IllegalArgumentException) { true }
    OutlinedTextField(value = draft, onValueChange = { draft = it }, singleLine = true,
        label = { Text("New HTTPS web seed") }, enabled = !locked, readOnly = reviewing,
        isError = draft.isNotEmpty() && problem,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth())
    if (reviewing && !problem) {
        Text("The new server can receive file requests after Start. The full address may appear in exports. " +
            "The engine adds it before removing the old address. Interruption may leave both. Downloaded files stay.")
        val reviewed = draft
        OutlinedButton(onClick = { if (reviewing && draft == reviewed) apply(reviewed) }, enabled = !locked,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Confirm replacement") }
        OutlinedButton(onClick = { reviewing = false }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Edit address")
        }
    } else OutlinedButton(onClick = { reviewing = true }, enabled = !locked && !problem,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Review replacement") }
    OutlinedButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel replacement") }
}
