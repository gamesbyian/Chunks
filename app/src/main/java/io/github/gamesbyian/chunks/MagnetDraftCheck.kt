package io.github.gamesbyian.chunks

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
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only check of a typed or pasted magnet draft, shown before Add.
 *
 * It never adds anything. It tells the person, while they type, whether the
 * draft is a magnet Chunks can add, and which torrent it names (its display
 * name and infohash) so the right one is recognised before confirming.
 *
 * A base32 `xt=urn:btih:` identity (32 characters, RFC 4648) names exactly the
 * same v1 infohash as its 40-hex form; libtorrent and rTorrent accept both.
 * [Valid.normalized] rewrites only that one parameter to lowercase hex, so the
 * existing strict local/server validators receive the standard form. Every
 * other parameter, including trackers, is kept byte for byte.
 */
internal sealed class MagnetDraftCheck {
    object Empty : MagnetDraftCheck()

    data class Problem(val message: String, /** Valid, but without the hash that most clients need. */ val v2Only: Boolean = false) : MagnetDraftCheck()

    data class Valid(
        val infoHash: String,
        /** Bounded, control-free `dn`; untrusted text from the link, or null. */
        val displayName: String?,
        val trackerCount: Int,
        val normalized: String,
        val convertedFromBase32: Boolean,
        val browserTrackerCount: Int = 0
    ) : MagnetDraftCheck()

    companion object {
        const val MAX_LENGTH = 8192
        private const val MAX_NAME = 160
        private val HEX = Regex("^[0-9a-fA-F]{40}$")

        val NOT_A_MAGNET: String get() =
            tr("magnet_draft_check.paste_a_magnet_link_magnet_xt_urn",
                "Paste a magnet link (magnet:?xt=urn:btih:…) or an https:// link to a .torrent file.")
        val NO_HASH: String get() =
            tr("magnet_draft_check.this_magnet_link_has_no_bittorrent_v1",
                "This magnet link has no BitTorrent v1 hash (xt=urn:btih:…), so it cannot be added.")
        val SEVERAL_HASHES: String get() =
            tr("magnet_draft_check.this_magnet_link_names_more_than_one",
                "This magnet link names more than one torrent. Use a link with exactly one v1 hash.")
        val BAD_HASH: String get() =
            tr("magnet_draft_check.this_magnets_hash_is_incomplete_or_mistyped",
                "This magnet's hash is incomplete or mistyped. A v1 hash has 40 hexadecimal or 32 base32 characters.")
        val BAD_TOPICS: String get() =
            tr("magnet_draft_check.use_one_v1_hash_and_at_most", "Use one v1 hash and at most one complete SHA-256 v2 magnet topic.")
        val V2_ONLY: String get() =
            tr("magnet_draft_check.for_a_v2_only_magnet_choose_this",
                "For a v2-only magnet, choose This device to review public peer metadata or one HTTPS exact source (xs), or open the " +
                ".torrent file.")
        val TOO_LONG: String get() = tr("magnet_draft_check.this_magnet_link_is_too_long_to", "This magnet link is too long to be added.")
        val CONTROL: String get() = tr("magnet_draft_check.this_magnet_link_contains_a_line_break",
            "This magnet link contains a line break or control character. Paste it again as one line.")

        fun inspect(raw: String): MagnetDraftCheck {
            val text = raw.trim()
            if (text.isEmpty()) return Empty
            if (!text.startsWith("magnet:?", ignoreCase = true)) return Problem(NOT_A_MAGNET)
            if (text.length > MAX_LENGTH) return Problem(TOO_LONG)
            if (text.any { it.isISOControl() }) return Problem(CONTROL)
            val parts = text.substring("magnet:?".length).split('&')
            var btih = 0
            var v2Index = -1
            var hashIndex = -1
            var hashValue = ""
            var name: String? = null
            parts.forEachIndexed { index, part ->
                val pair = part.split('=', limit = 2)
                if (pair.size != 2) return@forEachIndexed
                when {
                    decode(pair[0])?.equals("xt", ignoreCase = true) == true -> {
                        val value = decode(pair[1]) ?: pair[1]
                        when {
                            value.startsWith("urn:btih:", ignoreCase = true) -> {
                                btih++
                                hashIndex = index
                                hashValue = value.substring(9)
                            }
                            value.startsWith("urn:btmh:", ignoreCase = true) -> v2Index = index
                        }
                    }
                    pair[0].equals("dn", ignoreCase = true) && name == null ->
                        name = decode(pair[1].replace('+', ' '))?.let(::cleanName)
                }
            }
            if (btih > 1) return Problem(SEVERAL_HASHES)
            if (btih == 0) return if (v2Index >= 0) Problem(V2_ONLY, v2Only = true) else Problem(NO_HASH)
            val converted = !HEX.matches(hashValue)
            val hex = if (converted) {
                TorrentMagnetTopics.decodeBase32Btih(hashValue) ?: return Problem(BAD_HASH)
            } else {
                hashValue.lowercase(Locale.ROOT)
            }
            // Parse both exact topics before passing anything to a client. A second
            // btmh must never silently override the reviewed one, even if encoded.
            val topics = try { TorrentMagnetTopics.parse(text) }
                catch (_: IllegalArgumentException) { return Problem(BAD_TOPICS) }
            if (topics.btih != hex) return Problem(BAD_TOPICS)
            val rebuilt = parts.toMutableList()
            rebuilt[hashIndex] = "xt=urn:btih:" + hex
            topics.btmh?.let { rebuilt[v2Index] = "xt=urn:btmh:1220$it" }
            val normalized = "magnet:?" + rebuilt.joinToString("&")
            if (normalized.length > MAX_LENGTH) return Problem(TOO_LONG)
            val trackers = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.magnetTrackerCounts(parts)
            return Valid(
                infoHash = hex,
                displayName = name,
                trackerCount = trackers.native,
                normalized = normalized,
                convertedFromBase32 = converted,
                browserTrackerCount = trackers.browser
            )
        }

        private fun decode(value: String): String? = try {
            java.net.URLDecoder.decode(value, "UTF-8")
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun cleanName(value: String): String? {
            val clean = value.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                .trim()
            if (clean.isEmpty()) return null
            return if (clean.length <= MAX_NAME) clean else clean.take(MAX_NAME - 1).trimEnd() + "…"
        }

        /** Short, readable hash label: the first and last eight characters. */
        fun shortHash(hex: String): String =
            if (hex.length <= 20) hex else hex.take(8) + "…" + hex.takeLast(8)
    }
}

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
