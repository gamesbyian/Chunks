package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Bundled offline help (REMOTE-INTEGRATIONS-AND-PREFERENCES F14.12). Plain text that ships with
 * the app: reading it makes no request. Each topic describes behaviour that exists today.
 */
internal object OfflineHelp {
    data class Topic(val title: String, val body: String) {
        private val searchableTitle by localized { LocalSearchQuery.OptionsText(title) }
        private val searchableBody by localized { LocalSearchQuery.OptionsText(body) }

        fun cost(query: LocalSearchQuery) = query.cost(searchableTitle, searchableBody)
    }

    val topics by localized { listOf(
        Topic(tr("offline_help.adding_a_transfer", "Adding a transfer"),
            tr("offline_help.tap_add_and_give_a_magnet_link",
                "Tap Add and give a magnet link, a .torrent file or a link to one. Before anything is added you review which client " +
                "receives it, the folder (Place) it saves to, and whether it starts. Nothing starts downloading the payload without a " +
                "Start choice. A magnet can still contact peers for metadata. A separately authorized automatic intake rule can " +
                "submit an Add without opening this review.")),
        Topic(tr("offline_help.this_device_and_remote_clients", "This device and remote clients"),
            tr("offline_help.this_device_runs_its_own_torrent_engine",
                "This device runs its own torrent engine. A remote client is a BitTorrent program on another computer or seedbox " +
                "(rTorrent, qBittorrent, Transmission or Deluge) that Chunks controls over HTTPS after you sign in. Transfers shows " +
                "both together, each labelled with where it runs.")),
        Topic(tr("offline_help.checking_and_repairing_a_stopped_transfer", "Checking and repairing a stopped transfer"),
            tr("offline_help.open_a_stopped_transfers_details_recheck_files",
                "Open a stopped transfer's details. Recheck files reads what is already on this device and recounts verified pieces " +
                "without downloading. If you moved the transfer's folder with another app, Find moved files looks for it in Chunks' " +
                "download folders. After you confirm, Chunks points the transfer at that folder without moving any file and checks " +
                "every piece.")),
        Topic(tr("offline_help.running_low_on_storage", "Running low on storage"),
            tr("offline_help.options_downloads_storage_has_an_optional_low",
                "Options → Downloads & storage has an optional low-storage hold, off until you turn it on. When free space falls " +
                "below the level you choose, Chunks pauses incomplete downloads on this device. Transfers that are sharing keep " +
                "sharing, and nothing resumes by itself.")),
        Topic(tr("offline_help.limiting_data_use", "Limiting data use"),
            tr("offline_help.options_downloads_storage_has_an_optional_monthly",
                "Options → Downloads & storage has an optional monthly data limit, off until you turn it on. Chunks counts the " +
                "torrent data its transfers on this device move, on metered networks only or on all networks. At the limit it pauses " +
                "running transfers once. Network overhead and other apps are not counted, and nothing resumes by itself, even after " +
                "the monthly reset.")),
        Topic(tr("offline_help.blocking_a_peer", "Blocking a peer"),
            tr("offline_help.in_a_transfers_details_on_this_device",
                "In a transfer's details on this device, Show connected peers lists who you are connected to. Block stops one exact " +
                "address, for a day, a week or until you unblock it, for every transfer on this device. Nothing is blocked " +
                "automatically, and no range of addresses is ever blocked.")),
        Topic(tr("common.discover", "Discover"),
            tr("offline_help.discovery_is_off_until_you_enable_it",
                "Discovery is off until you enable it. Review RSS or Atom feeds and Torznab indexers before enabling scheduled " +
                "checks. Alerts count new matches. Automatic intake needs separate approval. Turning Discovery off stops new checks. " +
                "A request already sent can still finish.")),
        Topic(tr("offline_help.automatic_intake_and_duplicate_protection", "Automatic intake and duplicate protection"),
            tr("offline_help.in_discover_choose_a_feed_saved_filter",
                "In Discover, choose a feed, saved filter and client. The first successful check records existing entries. Later " +
                "checks can add new matches. Pause keeps the baseline, so items posted during a pause may qualify when you resume. " +
                "Changing the rule starts a new baseline. Before retrying an uncertain Add, look for the exact torrent hash in the " +
                "client.")),
        Topic(tr("offline_help.move_a_job_or_copy_files", "Move a job or copy files"),
            tr("offline_help.smart_routing_chooses_a_client_copying_a",
                "Smart Routing chooses a client. Copying a job registers the transfer there and can start another download. Finishing " +
                "a move retires the original job after confirmation. To keep an independent copy of completed bytes, choose file " +
                "delivery instead. Delivery leaves the original job and files in place.")),
        Topic(tr("offline_help.resume_an_interrupted_sftp_delivery", "Resume an interrupted SFTP delivery"),
            tr("offline_help.use_a_dedicated_openssh_account_and_a",
                "Use a dedicated OpenSSH account and a private folder only this installation can write. Verify the host fingerprint " +
                "independently. Reopen the same completed file, account and folder and check the saved receipt. Chunks checks " +
                "ownership and the existing bytes before resuming. Leave unfamiliar partial files untouched. A changed host key needs " +
                "investigation before you sign in.")),
        Topic(tr("offline_help.check_an_uncertain_webdav_upload", "Check an uncertain WebDAV upload"),
            tr("offline_help.keep_the_original_local_download_reopen_the",
                "Keep the original Local download. Reopen the same HTTPS folder with the same account. Find saved receipts and check " +
                "pending deliveries before sending anything again. A lost reply can mean the file was saved. Verification reads the " +
                "copy back through this device and can use metered data.")),
        Topic(tr("offline_help.notifications_and_webhooks", "Notifications and webhooks"),
            tr("offline_help.a_rule_for_an_exact_local_selection",
                "A rule for an exact Local selection can notify you once across restarts. Chunks must observe the event. An offer to " +
                "review a webhook waits for you to confirm. An automatic webhook can send without another prompt. If delivery is " +
                "uncertain, check the recipient before trying again.")),
        Topic(tr("offline_help.sharing_with_a_browser", "Sharing with a browser"),
            tr("offline_help.create_a_public_single_file_v1_torrent",
                "Create a public single-file v1 torrent and check browser compatibility. Use a trusted Chunks browser peer page and " +
                "compare the full v1 hash. A browser setup link contains the filename and piece hashes. To transfer bytes you still " +
                "need a WebRTC seeder and a shared WSS signaling service. The LAN tracker helps torrent apps find peers and cannot " +
                "supply file bytes.")),
        Topic(tr("offline_help.continue_a_saved_task", "Continue a saved task"),
            tr("offline_help.in_transfers_open_find_files_and_look",
                "In Transfers, open Find files and look for saved tasks. A checkpoint records where you left off. A saved " +
                "verification describes an earlier observation. Pause task tracking to freeze edits and comparisons while transfers " +
                "continue. Resuming tracking keeps the checkpoint.")),
        Topic(tr("offline_help.plex_friendly_names", "Plex-friendly names"),
            tr("offline_help.in_a_transfers_file_list_check_names",
                "In a transfer's file list, Check names for Plex suggests the smallest name changes that Plex's naming guide " +
                "describes. It is a preview only: nothing is renamed, and renaming a transfer inside Chunks does not change what Plex " +
                "sees.")),
        Topic(tr("offline_help.moving_to_another_device", "Moving to another device"),
            tr("offline_help.connections_more_offline_tools_export_setup_shares",
                "Connections → More offline tools → Export setup shares each saved client's type, name, HTTPS address and username. You can " +
                "leave usernames out. Passwords are left out unless you choose them for that one file, where they are readable. After " +
                "Import setup you enter only what the file does not have.")),
        Topic(tr("offline_help.privacy", "Privacy"),
            tr("offline_help.remote_client_passwords_are_encrypted_and_kept",
                "Remote client passwords are encrypted and kept on this device unless you opt out of remembering them. The diagnostic " +
                "summary in About contains only counts and switches, never transfer names, files, trackers or accounts, and is copied " +
                "only when you tap Copy."))
    ) }

    fun search(text: String): List<Topic> {
        val query = LocalSearchQuery(text, LocalSearchQuery.Domain.OPTIONS)
        if (query.isBlank) return topics
        return topics.mapNotNull { item -> item.cost(query)?.let { it to item } }
            .sortedBy { it.first }.map { it.second }
    }

    /** Bundled changelog, newest first; ships with the app like the help topics. */
    data class Release(val date: String, val changes: List<String>)

    val whatsNew by localized { listOf(
        Release("2026-12-20", listOf(
            tr("offline_help.discover_can_pause_individual_feed_rules_and",
                "Discover can pause individual feed rules and limit intake to chosen UTC weekdays."),
            tr("offline_help.weekly_local_reviews_can_expire_at_a",
                "Weekly Local reviews can expire at a selected minute and keep your last 14 decisions."),
            tr("offline_help.create_can_share_a_setup_link_for", "Create can share a setup link for a trusted browser peer page."),
            tr("offline_help.task_tracking_can_pause_independently_while_jobs",
                "Task tracking can pause independently while jobs continue."))),
        Release("2026-12-04", listOf(
            tr("offline_help.find_moved_files_a_stopped_transfer_on",
                "Find moved files: a stopped transfer on this device whose folder was moved by another app can be pointed at the new " +
                "folder and checked, without moving any file."),
            tr("offline_help.export_setup_and_import_setup_move_your",
                "Export setup and Import setup move your list of remote clients to another device without passwords."),
            tr("offline_help.an_optional_monthly_data_limit_for_transfers",
                "An optional monthly data limit for transfers on this device, and release filters in Discover (resolution, codec, " +
                "source, HDR, language and age)."),
            tr("offline_help.details_on_this_device_show_connected_peers",
                "Details on this device: show connected peers and block one exact address."),
            tr("offline_help.details_on_a_qbittorrent_remote_client_show",
                "Details on a qBittorrent remote client: show connected peers and ban one exact address."),
            tr("offline_help.preview_a_file_on_this_device_while",
                "Preview a file on this device while it downloads: the app you choose gets only parts that match the torrent."),
            tr("offline_help.an_optional_peer_blocklist_from_a_file",
                "An optional peer blocklist from a file you choose, in Privacy & network, with a check for one address and an allowed " +
                "list for addresses a list blocks by mistake."),
            tr("offline_help.details_on_this_device_an_optional_retry",
                "Details on this device: an optional Retry after errors, which starts a transfer again after an engine or disk error, " +
                "up to three times."),
            tr("offline_help.a_connections_preset_for_this_device_in",
                "A Connections preset for this device in Seeding & limits, with a way back to the previous one."),
            tr("offline_help.an_optional_socks5_peer_proxy_for_this",
                "An optional SOCKS5 peer proxy for this device in Privacy & network. Nothing goes direct while it is set."),
            tr("offline_help.download_sign_ins_in_privacy_network_a",
                "Download sign-ins in Privacy & network: a token or cookie for sites whose .torrent links need you signed in, sent " +
                "only to that site."),
            tr("offline_help.connect_prowlarr_in_discover_add_the_torrent",
                "Connect Prowlarr in Discover: add the torrent indexers you already run there as search sources."),
            tr("offline_help.files_on_this_device_in_a_qbittorrent",
                "Files on this device in a qBittorrent or rTorrent transfer's Details: find its finished files in a shared folder " +
                "here, checked by their pieces."),
            tr("offline_help.about_help_on_this_device_and_a", "About: help on this device and a reviewed diagnostic summary."))),
        Release("2026-12-03", listOf(
            tr("offline_help.discover_an_enable_discovery_switch_and_rss",
                "Discover: an Enable Discovery switch and RSS/Atom feeds that open the usual Add review."),
            tr("offline_help.details_speed_history_swarm_health_diagnose_slow",
                "Details: speed history, swarm health, Diagnose slow download and Changes seen."),
            tr("offline_help.details_check_incoming_connections_and_see_where",
                "Details: check incoming connections, and see where a remote connection failed (DNS, refused, timeout or " +
                "certificate)."),
            tr("offline_help.details_share_a_trackerless_magnet_or_torrent",
                "Details: share a trackerless magnet or .torrent copy, and Check names for Plex as a preview."))),
        Release("2026-12-02", listOf(
            tr("offline_help.smart_seeding_check_current_transfers_try_a",
                "Smart Seeding: Check current transfers, Try a change previews and an explicit Apply to existing transfers on one " +
                "client."),
            tr("offline_help.details_explains_which_seeding_limits_govern_a", "Details explains which seeding limits govern a transfer.")))
    ) }
}

@Composable
internal fun OfflineHelpPanel() {
    var open by rememberSaveable { mutableStateOf(false) }
    var topic by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { open = !open },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TAG)
                .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
        ) { Text(if (open) tr("offline_help.hide_help", "Hide help") else tr("offline_help.help_on_this_device", "Help on this device")) }
        if (!open) return@Column
        ExploreChunksEntry()
        AskYourAgent(tr("offline_help.help_on_this_device", "Help on this device"))
        var query by remember { mutableStateOf("") }
        OutlinedTextField(query, { query = it.take(128); topic = null }, singleLine = true,
            label = { Text(tr("offline_help.search_offline_help", "Search offline help")) }, modifier = Modifier.fillMaxWidth().testTag("$TAG.search"))
        val results = remember(query) { OfflineHelp.search(query) }
        if (results.isEmpty()) Text(tr("offline_help.no_matching_help_topics_try_a_shorter",
            "No matching help topics. Try a shorter search."))
        if (query.isNotEmpty()) OutlinedButton({ query = ""; topic = null }) { Text(tr("offline_help.clear_help_search",
            "Clear help search")) }
        results.forEach { item ->
            val expanded = topic == item.title
            OutlinedButton(onClick = { topic = if (expanded) null else item.title },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.topic")
                    .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
            ) { Text(item.title) }
            if (expanded) {
                val clipboard = rememberInformationClipboard(item, sensitive = false) {
                    open && topic == item.title
                }
                SelectableInformation(clipboard) {
                    Text(item.body, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("$TAG.body"))
                }
                OutlinedButton({ clipboard.copy(item.body) }) { Text(tr("offline_help.copy_this_help_topic", "Copy this help topic")) }
            }
        }
    }
}

@Composable
internal fun WhatsNewPanel() {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { open = !open },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(NEW_TAG)
                .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
        ) { Text(if (open) tr("offline_help.hide_whats_new", "Hide what's new") else tr("offline_help.whats_new", "What's new")) }
        if (open) OfflineHelp.whatsNew.forEach { release ->
            Text(release.date, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            val clipboard = rememberInformationClipboard(release, sensitive = false) { open }
            SelectableInformation(clipboard) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    release.changes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

@Composable
internal fun ProjectReleaseNotes() {
    val context = LocalContext.current
    var unavailable by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = {
        unavailable = try {
            val page = Uri.parse("https://github.com/gamesbyian/Chunks/releases")
            context.startActivity(Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE))
            false
        } catch (_: ActivityNotFoundException) {
            true
        } catch (_: SecurityException) {
            true
        }
    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("offline_help.open_published_releases_in_browser", "Open published releases in browser"))
    }
    if (unavailable) Text(tr("offline_help.couldnt_open_the_project_releases_page", "Couldn't open the project releases page."),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private const val TAG = "chunks.options.offline_help"
private const val NEW_TAG = "chunks.options.whats_new"
