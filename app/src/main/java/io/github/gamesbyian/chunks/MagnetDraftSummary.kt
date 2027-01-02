package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The magnet check under a magnet field. A problem is announced politely and
 * shown in the error colour with its words, never colour alone.
 */
@Composable
internal fun MagnetDraftSummary(check: MagnetDraftCheck, modifier: Modifier = Modifier) {
    when (check) {
        MagnetDraftCheck.Empty -> Unit
        is MagnetDraftCheck.Problem -> {
            val clipboard = rememberInformationClipboard(check, sensitive = false) { true }
            SelectableInformation(clipboard) {
                Text(check.message, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        is MagnetDraftCheck.Valid -> Column(modifier.fillMaxWidth()) {
            val clipboard = rememberInformationClipboard(check, sensitive = true) { true }
            SelectableInformation(clipboard) {
                Text(tr("magnet_draft_check.magnet_for",
                    "Magnet for: {displayName}",
                    (check.displayName ?: tr("magnet_draft_check.name_arrives_with_the_torrents_metadata",
                    "name arrives with the torrent's metadata"))),
                    style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                tr("magnet_draft_check.hash",
                    "Hash {infoHash} · {trackerCount}",
                    MagnetDraftCheck.shortHash(check.infoHash), when (check.trackerCount) {
                    0 -> tr("magnet_draft_check.no_trackers_listed", "no trackers listed")
                    1 -> tr("magnet_draft_check.1_tracker", "1 tracker")
                    else -> tr("magnet_draft_check.trackers", "{trackerCount} trackers", check.trackerCount)
                }),
                style = MaterialTheme.typography.bodySmall
            )
            browserTrackerNotice(check.browserTrackerCount)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            TextButton(
                onClick = { clipboard.copy(check.infoHash) },
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text(tr("common.copy_infohash", "Copy infohash")) }
            if (check.convertedFromBase32) Text(
                tr("magnet_draft_check.this_links_base32_hash_is_the_same",
                    "This link's base32 hash is the same torrent as the standard hash shown; Chunks adds it in the standard form."),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

/**
 * Paste the clipboard's text into a magnet draft, only when tapped. Chunks
 * never reads the clipboard on its own; the pasted draft is still checked and
 * needs the usual Add confirmation.
 */
@Composable
internal fun PasteMagnetButton(
    localDraft: Boolean,
    enabled: Boolean,
    onPaste: (String) -> Unit,
    onNothingToPaste: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    ActionTile(tr("magnet_draft_check.paste_link", "Paste link"), ChunksColors.Purple,
        onClick = {
            val text = if (localDraft) AddSourceClipboard.localText(context) else AddSourceClipboard.remoteText(context)
            if (text.isNullOrEmpty()) onNothingToPaste()
            else if (localDraft && text.startsWith("chunks-peer-v1:")) onPaste(text)
            else onPaste(text.take(MagnetDraftCheck.MAX_LENGTH + 1))
        },
        enabled = enabled,
        modifier = modifier, icon = R.drawable.chunks_glyph_paste, stacked = false)
}

/**
 * O212: honest copy for ws/wss (WebTorrent) trackers in a definition. The Local engine connects to
 * ordinary BitTorrent peers only and never announces to them.
 */
internal fun browserTrackerNotice(count: Int): String? = if (count <= 0) null else
    tr("magnet_draft_check.also_lists_browser_webtorrent_tracker_this_devices",
        "Also lists {count} browser (WebTorrent) {count, plural, one {tracker} other {trackers}}. This device's engine does not use " +
        "them. To serve browsers after adding, open the running transfer in Details and choose Share with browsers.",
        count)
