package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * What a client's own remote interface does not offer, so that a missing control is not mistaken for one that Chunks
 * hides or forgot. This is the one place for these answers; docs/REMOTE-CLIENT-SETTINGS.md records how each was found.
 */
internal object ClientCannot {
    data class Answer(val what: String, val why: String)

    private val portTest by localized { Answer(tr("client_cannot.test_the_incoming_port_from_the_internet", "Test the incoming port from the internet"),
        tr("client_cannot.it_has_no_such_test_test_the",
            "It has no such test. Test the port from this device instead. Off your home network, that also tests it from outside.")) }
    private fun alternative(name: String) = Answer(tr("client_cannot.alternative_speed_limits", "Alternative speed limits"),
        tr("client_cannot.has_one_download_and_one_upload_limit",
            "{name} has one download and one upload limit. A limit for a chosen time in Chunks does the same.",
            name))

    private fun browse(name: String) = Answer(tr("client_cannot.browse_its_folders", "Browse its folders"),
        tr("client_cannot.lists_no_folders_when_you_add_a",
            "{name} lists no folders. When you add a job, choose a folder its jobs already use, or type one.",
            name))

    fun of(kind: RemoteBackendKind): List<Answer> = when (kind) {
        RemoteBackendKind.TRANSMISSION -> listOf(
            browse("Transmission"),
            Answer(tr("client_cannot.ban_one_peer", "Ban one peer"), tr("client_cannot.transmission_takes_only_a_whole_blocklist",
                "Transmission takes only a whole blocklist.")),
            Answer(tr("client_cannot.timeouts_request_sizes_and_piece_order", "Timeouts, request sizes and piece order"), tr("client_cannot.transmission_chooses_these_itself_except_sequential_down",
                "Transmission chooses these itself, except sequential download of one transfer.")))
        RemoteBackendKind.QBITTORRENT -> listOf(
            Answer(tr("client_cannot.browse_its_folders_before_version_5", "Browse its folders before version 5"), tr("client_cannot.only_qbittorrent_5_and_newer_lists_its",
                "Only qBittorrent 5 and newer lists its folders.")), portTest)
        RemoteBackendKind.DELUGE -> listOf(
            Answer(tr("client_cannot.ban_one_peer", "Ban one peer"), tr("client_cannot.deluge_takes_only_a_whole_blocklist_through",
                "Deluge takes only a whole blocklist, through its Blocklist plugin.")),
            Answer(tr("common.web_seeds", "Web seeds"), tr("client_cannot.deluge_does_not_list_or_change_them",
                "Deluge does not list or change them, but it uses the ones in a torrent.")),
            Answer(tr("common.disk_cache", "Disk cache"), tr("client_cannot.deluge_2_with_libtorrent_2_leaves_this",
                "Deluge 2 with libtorrent 2 leaves this to the system and ignores its own cache settings.")))
        RemoteBackendKind.RTORRENT -> listOf(
            Answer(tr("client_cannot.a_speed_limit_for_one_transfer", "A speed limit for one transfer"), tr("client_cannot.rtorrent_has_only_shared_limits_a_transfers",
                "rTorrent has only shared limits. A transfer's priority in its Details gives it a larger or smaller share.")),
            alternative("rTorrent"),
            Answer(tr("client_cannot.peer_encryption_and_dht", "Peer encryption and DHT"), tr("client_cannot.rtorrent_takes_a_new_choice_but_never",
                "rTorrent takes a new choice but never says which one is set, so Chunks could not confirm a change. Set them in " +
                "rTorrent's own configuration file.")),
            Answer(tr("client_cannot.blocklist", "Blocklist"), tr("client_cannot.rtorrent_reads_a_list_only_from_a",
                "rTorrent reads a list only from a file on its own device, and version 0.9.8 cannot reliably remove a range again. " +
                "Set it in rTorrent's own configuration file.")),
            Answer(tr("client_cannot.lift_a_ban", "Lift a ban"), tr("client_cannot.rtorrent_keeps_no_list_of_the_peers",
                "rTorrent keeps no list of the peers it dropped. It forgets them when it restarts.")),
            Answer(tr("common.web_seeds", "Web seeds"), tr("client_cannot.rtorrent_does_not_support_them", "rTorrent does not support them.")),
            Answer(tr("client_cannot.remove_a_tracker", "Remove a tracker"), tr("client_cannot.rtorrent_can_only_turn_one_off_details",
                "rTorrent can only turn one off. Details can do that.")),
            portTest)
        RemoteBackendKind.ARIA2 -> listOf(
            browse("aria2"),
            Answer(tr("client_cannot.delete_a_jobs_files", "Delete a job's files"), tr("client_cannot.aria2_removes_a_job_from_its_list",
                "aria2 removes a job from its list and always keeps the files.")),
            Answer(tr("client_cannot.incoming_port_dht_and_disk_cache", "Incoming port, DHT and disk cache"), tr("client_cannot.aria2_reads_these_only_when_it_starts",
                "aria2 reads these only when it starts. It accepts a change while running, but does not apply it.")),
            Answer(tr("client_cannot.ban_peers_or_use_a_blocklist", "Ban peers or use a blocklist"), tr("client_cannot.aria2_has_neither", "aria2 has neither.")),
            Answer(tr("client_cannot.ask_trackers_again_or_check_files_again", "Ask trackers again or check files again"), tr("client_cannot.aria2_has_no_such_request_for_a",
                "aria2 has no such request for a running download.")),
            Answer(tr("client_cannot.copy_a_job_to_another_client_or", "Copy a job to another client, or its files to this device"), tr("client_cannot.aria2_never_says_whether_a_torrent_is",
                "aria2 never says whether a torrent is private, so Chunks does not hand it on. aria2 can receive a copied job.")),
            Answer(tr("client_cannot.change_the_trackers_of_a_download", "Change the trackers of a download"), tr("client_cannot.aria2_accepts_new_ones_for_a_running",
                "aria2 accepts new ones for a running download but never contacts them.")),
            alternative("aria2"),
            portTest)
        RemoteBackendKind.BIGLYBT -> listOf(
            browse(tr("client_cannot.biglybts_web_interface", "BiglyBT's web interface")),
            Answer(tr("client_cannot.peer_limits_peer_exchange_dht_and_local", "Peer limits, peer exchange, DHT and local discovery"), tr("client_cannot.biglybts_web_interface_accepts_a_change_but",
                "BiglyBT's web interface accepts a change but does not apply it.")),
            Answer(tr("client_cannot.disk_cache_timeouts_and_request_sizes", "Disk cache, timeouts and request sizes"), tr("client_cannot.biglybts_web_interface_does_not_offer_these",
                "BiglyBT's web interface does not offer these.")),
            Answer(tr("client_cannot.speed_ratio_and_idle_limits_for_one", "Speed, ratio and idle limits for one transfer"), tr("client_cannot.biglybts_web_interface_accepts_them_but_does",
                "BiglyBT's web interface accepts them but does not apply them exactly.")),
            Answer(tr("client_cannot.ban_one_peer", "Ban one peer"), tr("client_cannot.biglybts_web_interface_takes_only_a_whole",
                "BiglyBT's web interface takes only a whole blocklist.")),
            Answer(tr("client_cannot.remove_a_tracker_or_change_web_seeds", "Remove a tracker or change web seeds"), tr("client_cannot.biglybts_web_interface_can_only_add_trackers",
                "BiglyBT's web interface can only add trackers.")),
            Answer(tr("client_cannot.add_a_job_with_some_files_skipped", "Add a job with some files skipped"), tr("client_cannot.biglybts_web_interface_takes_no_file_choices",
                "BiglyBT's web interface takes no file choices with a new job. Skip files in its Details before it starts.")),
            Answer(tr("client_cannot.rename_a_folder_inside_a_transfer", "Rename a folder inside a transfer"), tr("client_cannot.biglybts_web_interface_renames_only_the_folder",
                "BiglyBT's web interface renames only the folder of the whole transfer and single files.")),
            alternative(tr("client_cannot.biglybts_web_interface", "BiglyBT's web interface")),
            portTest)
    }
}

/** The client settings screen's closed list of [ClientCannot] answers. */
@Composable
internal fun ClientCannotSection(kind: RemoteBackendKind) {
    var open by rememberSaveable(kind) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp).testTag(CLIENT_CANNOT_TAG)) {
            Text(if (open) tr("client_cannot.hide_what_cannot_do", "Hide what {kind} cannot do", RemoteProtocolLabels.kind(kind)) else tr("client_cannot.what_cannot_do",
                "What {kind} cannot do",
                RemoteProtocolLabels.kind(kind)))
        }
        if (open) ClientCannot.of(kind).forEach { answer ->
            Column {
                Text(answer.what, style = MaterialTheme.typography.titleSmall)
                Text(answer.why, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal const val CLIENT_CANNOT_TAG = "chunks.client.cannot"
