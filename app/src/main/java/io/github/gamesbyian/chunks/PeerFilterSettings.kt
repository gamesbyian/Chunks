package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

private val touch = Modifier.heightIn(min = 48.dp)

internal fun peerFilterLines(filter: ClientPeerFilter): List<String> = listOfNotNull(
    tr("peer_filter_settings.peer_blocklist_on", "Peer blocklist · {on, select, yes {On} other {Off}}", filter.on),
    if (filter.source == null) null else (if (filter.sourceIsFile) tr("peer_filter_settings.list_file", "List file · ") else tr("peer_filter_settings.list_from", "List from · ")) + (filter.shownSource ?: tr("peer_filter_settings.not_set",
        "not set")),
    filter.rules?.let { tr("peer_filter_settings.rules_loaded", "Rules loaded · {value}", it) },
    filter.trackers?.let { tr("peer_filter_settings.also_for_trackers_on", "Also for trackers · {value, select, yes {On} other {Off}}", it) },
    filter.onStart?.let { tr("peer_filter_settings.load_the_list_when_deluge_starts_on",
        "Load the list when Deluge starts · {value, select, yes {On} other {Off}}",
        it) })

/** O066: the list of peer addresses a client refuses, read and changed one reviewed setting at a time. */
@Composable
internal fun PeerFilterSettings(label: String, kind: String, editor: PeerFilterEditor, ownerCurrent: () -> Boolean) {
    val setting = remember(editor, label, kind) {
        ReviewedClientSetting<ClientPeerFilter, PeerFilterField, PeerFilterTarget>(
            title = tr("peer_filter_settings.peer_blocklist", "{kind} · Peer blocklist", kind), noun = tr("peer_filter_settings.peer_blocklist_2", "peer blocklist"), read = editor::read, apply = editor::apply,
            status = { filter -> when {
                filter.on && filter.rules == 0L -> tr("peer_filter_settings.the_blocklist_is_on_but_it_has",
                    "The blocklist is on, but it has no rules yet.")
                filter.on -> tr("peer_filter_settings.blocklist_confirmed_by_this_client", "Blocklist confirmed by this client.")
                filter.source == null -> tr("peer_filter_settings.the_blocklist_is_off_deluge_has_it",
                    "The blocklist is off. Deluge has it as the Blocklist plugin.")
                else -> tr("peer_filter_settings.the_blocklist_is_off", "The blocklist is off.")
            } },
            values = { filter, current ->
                Text(tr("peer_filter_settings.refuses_connections_with_addresses_on_this_list",
                    "{kind} refuses connections with addresses on this list. This applies to every transfer.{detail}",
                    kind, (if (filter.sourceIsFile) tr("peer_filter_settings.does_not_say_whether_it_could_read",
                        " {kind} does not say whether it could read the file or how many rules it has.",
                        kind) else "")),
                    style = MaterialTheme.typography.bodySmall)
                CopyableClientSettingValues(editor, peerFilterLines(filter), tr("peer_filter_settings.copy_blocklist_settings",
                    "Copy blocklist settings"), current = current)
            },
            actions = { filter, edit -> PeerFilterActions(filter, edit) },
            editor = { filter, field, cancel, apply -> PeerFilterEdit(label, filter, field, cancel, apply) })
    }
    ReviewedClientSection(editor, setting, ownerCurrent)
}

@Composable
private fun PeerFilterActions(filter: ClientPeerFilter, edit: (PeerFilterField) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    @Composable fun action(text: String, field: PeerFilterField) = OutlinedButton(onClick = { edit(field) }, modifier = touch) { Text(text) }
    action(if (filter.on) tr("peer_filter_settings.turn_blocklist_off", "Turn blocklist off") else tr("peer_filter_settings.turn_blocklist_on", "Turn blocklist on"), PeerFilterField.ON)
    if (filter.source != null) action(if (filter.sourceIsFile) tr("peer_filter_settings.change_list_file", "Change list file") else tr("peer_filter_settings.change_list_address",
        "Change list address"), PeerFilterField.SOURCE)
    if (filter.updates && !filter.source.isNullOrEmpty()) action(tr("peer_filter_settings.download_the_list_now", "Download the list now"), PeerFilterField.UPDATE)
    filter.trackers?.let { action(if (it) tr("peer_filter_settings.leave_trackers_out", "Leave trackers out") else tr("peer_filter_settings.use_it_for_trackers_too",
        "Use it for trackers too"), PeerFilterField.TRACKERS) }
    filter.onStart?.let { action(if (it) tr("peer_filter_settings.do_not_load_at_start", "Do not load at start") else tr("peer_filter_settings.load_at_start", "Load at start"), PeerFilterField.ON_START) }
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
        label = { Text(if (filter.sourceIsFile) tr("peer_filter_settings.full_path_on_the_server_dat_p2p",
            "Full path on the server (.dat, .p2p or .p2b)") else tr("peer_filter_settings.list_address_http_or_https",
            "List address (http or https)")) },
        modifier = Modifier.fillMaxWidth())
    Text(when (field) {
        PeerFilterField.ON -> if (filter.on) tr("peer_filter_settings.turn_off_the_blocklist_on_it_can",
            "Turn off the blocklist on {label}? It can then connect to every address again.",
            label)
            else tr("peer_filter_settings.turn_on_the_blocklist_on_it_can",
                "Turn on the blocklist on {label}? It can disconnect peers that its list names. It also applies to trackers and web " +
                "seeds on some clients.",
                label)
        PeerFilterField.SOURCE -> if (filter.sourceIsFile) tr("peer_filter_settings.reads_this_file_from_its_own_server",
            "{label} reads this file from its own server, now and at each start.",
            label)
            else tr("peer_filter_settings.downloads_the_list_itself_it_does_so",
                "{label} downloads the list itself. {loadsAtOnce, select, yes {It does so as soon as the address changes, and later " +
                "from time to time. } other {This changes only the address. Download the list afterwards. }}The full address is not " +
                "shown again, because it can contain a sign-in.",
                label, filter.loadsAtOnce)
        PeerFilterField.TRACKERS -> if (filter.trackers == true) tr("peer_filter_settings.stop_using_the_list_for_trackers_on",
            "Stop using the list for trackers on {label}?",
            label)
            else tr("peer_filter_settings.use_the_list_for_trackers_on_too",
                "Use the list for trackers on {label} too? A tracker it names stops answering.",
                label)
        PeerFilterField.ON_START -> if (filter.onStart == true) tr("peer_filter_settings.stop_loading_the_list_when_deluge_starts",
            "Stop loading the list when Deluge starts? After a restart nothing is blocked until you download the list again.") else tr("peer_filter_settings.load_the_list_each_time_deluge_starts",
                "Load the list each time Deluge starts?")
        PeerFilterField.UPDATE -> tr("peer_filter_settings.ask_to_download_its_list_from_now",
            "Ask {label} to download its list from {shownSource} now? It replaces the rules it has. A long list can take minutes.",
            label, filter.shownSource)
    })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { target?.let(apply) }, enabled = target != null, modifier = touch) { Text(tr("peer_filter_settings.apply_blocklist_change",
            "Apply blocklist change")) }
        OutlinedButton(onClick = cancel, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
    }
}
