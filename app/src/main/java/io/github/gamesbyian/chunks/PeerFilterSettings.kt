package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientPeerFilter
import io.github.gamesbyian.chunks.rpc.PeerFilterEditor
import io.github.gamesbyian.chunks.rpc.PeerFilterField
import io.github.gamesbyian.chunks.rpc.PeerFilterTarget

private val touch = Modifier.heightIn(min = 48.dp)

internal fun peerFilterLines(filter: ClientPeerFilter): List<String> = listOfNotNull(
    "Peer blocklist · " + if (filter.on) "On" else "Off",
    if (filter.source == null) null else (if (filter.sourceIsFile) "List file · " else "List from · ") + (filter.shownSource ?: "not set"),
    filter.rules?.let { "Rules loaded · $it" },
    filter.trackers?.let { "Also for trackers · " + if (it) "On" else "Off" },
    filter.onStart?.let { "Load the list when Deluge starts · " + if (it) "On" else "Off" })

/** O066: the list of peer addresses a client refuses, read and changed one reviewed setting at a time. */
@Composable
internal fun PeerFilterSettings(label: String, kind: String, editor: PeerFilterEditor, ownerCurrent: () -> Boolean) {
    val setting = remember(editor, label, kind) {
        ReviewedClientSetting<ClientPeerFilter, PeerFilterField, PeerFilterTarget>(
            title = "$kind · Peer blocklist", noun = "peer blocklist", read = editor::read, apply = editor::apply,
            status = { filter -> when {
                filter.on && filter.rules == 0L -> "The blocklist is on, but it has no rules yet."
                filter.on -> "Blocklist confirmed by this client."
                filter.source == null -> "The blocklist is off. Deluge has it as the Blocklist plugin."
                else -> "The blocklist is off."
            } },
            values = { filter, current ->
                Text("$kind refuses connections with addresses on this list. This applies to every transfer." +
                    (if (filter.sourceIsFile) " $kind does not say whether it could read the file or how many rules it has." else ""),
                    style = MaterialTheme.typography.bodySmall)
                CopyableClientSettingValues(editor, peerFilterLines(filter), "Copy blocklist settings", current = current)
            },
            actions = { filter, edit -> PeerFilterActions(filter, edit) },
            editor = { filter, field, cancel, apply -> PeerFilterEdit(label, filter, field, cancel, apply) })
    }
    ReviewedClientSection(editor, setting, ownerCurrent)
}

@Composable
private fun PeerFilterActions(filter: ClientPeerFilter, edit: (PeerFilterField) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    @Composable fun action(text: String, field: PeerFilterField) = OutlinedButton(onClick = { edit(field) }, modifier = touch) { Text(text) }
    action(if (filter.on) "Turn blocklist off" else "Turn blocklist on", PeerFilterField.ON)
    if (filter.source != null) action(if (filter.sourceIsFile) "Change list file" else "Change list address", PeerFilterField.SOURCE)
    if (filter.updates && !filter.source.isNullOrEmpty()) action("Download the list now", PeerFilterField.UPDATE)
    filter.trackers?.let { action(if (it) "Leave trackers out" else "Use it for trackers too", PeerFilterField.TRACKERS) }
    filter.onStart?.let { action(if (it) "Do not load at start" else "Load at start", PeerFilterField.ON_START) }
}

@Composable
private fun PeerFilterEdit(label: String, filter: ClientPeerFilter, field: PeerFilterField, cancel: () -> Unit, apply: (PeerFilterTarget) -> Unit) {
    var draft by remember(filter, field) { mutableStateOf("") }
    val target: PeerFilterTarget? = when (field) {
        PeerFilterField.ON -> PeerFilterTarget.Switch(!filter.on)
        PeerFilterField.TRACKERS -> PeerFilterTarget.Switch(filter.trackers != true)
        PeerFilterField.ON_START -> PeerFilterTarget.Switch(filter.onStart != true)
        PeerFilterField.UPDATE -> PeerFilterTarget.Now
        PeerFilterField.SOURCE -> PeerFilterTarget.Source(draft.trim()).takeIf { PeerFilterEditor.representable(filter, field, it) == null }
    }
    if (field == PeerFilterField.SOURCE) OutlinedTextField(draft, { draft = it.take(ClientPeerFilter.MAX_SOURCE) }, singleLine = true,
        label = { Text(if (filter.sourceIsFile) "Full path on the server (.dat, .p2p or .p2b)" else "List address (http or https)") },
        modifier = Modifier.fillMaxWidth())
    Text(when (field) {
        PeerFilterField.ON -> if (filter.on) "Turn off the blocklist on $label? It can then connect to every address again."
            else "Turn on the blocklist on $label? It can disconnect peers that its list names. It also applies to trackers and web seeds on " +
                "some clients."
        PeerFilterField.SOURCE -> if (filter.sourceIsFile) "$label reads this file from its own server, now and at each start."
            else "$label downloads the list itself. " + (if (filter.loadsAtOnce) "It does so as soon as the address changes, and later from time to time. "
                else "This changes only the address. Download the list afterwards. ") + "The full address is " +
                "not shown again, because it can contain a sign-in."
        PeerFilterField.TRACKERS -> if (filter.trackers == true) "Stop using the list for trackers on $label?"
            else "Use the list for trackers on $label too? A tracker it names stops answering."
        PeerFilterField.ON_START -> if (filter.onStart == true) "Stop loading the list when Deluge starts? After a restart nothing is blocked until you " +
            "download the list again." else "Load the list each time Deluge starts?"
        PeerFilterField.UPDATE -> "Ask $label to download its list from ${filter.shownSource} now? It replaces the rules it has. A long list can take minutes."
    })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { target?.let(apply) }, enabled = target != null, modifier = touch) { Text("Apply blocklist change") }
        OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
    }
}
