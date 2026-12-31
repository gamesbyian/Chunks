package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.net.URLDecoder
import io.github.gamesbyian.chunks.l10n.tr

/** Only the Local form offers a btmh exact source. No peer, tracker or web seed is contacted here. */
internal object LocalTorrentLink {
    private val INVALID: String get() = tr("local_torrent_link.use_one_complete_v2_hash_and_one",
        "Use one complete v2 hash and one HTTPS exact source (xs), or open the .torrent file.")

    fun inspect(text: String): TorrentLinkCheck = inspect(text, allowSelection = false)

    fun forDraft(text: String): TorrentLinkCheck = inspect(text, allowSelection = true)

    private fun inspect(text: String, allowSelection: Boolean): TorrentLinkCheck {
        // The interactive forms may name a plain-HTTP document; a magnet's exact source stays HTTPS.
        val ordinary = TorrentLinkCheck.inspect(text, allowHttp = allowSelection)
        if (!text.startsWith("magnet:?", ignoreCase = true)) return ordinary
        val topics = try { TorrentMagnetTopics.parse(text) } catch (_: IllegalArgumentException) { return ordinary }
        if (topics.btih != null) {
            // Only the interactive Local form can offer a separate hybrid document review.
            // A plain hybrid magnet keeps its usual pending and peer actions.
            if (!allowSelection || topics.btmh == null) return ordinary
            val hasSource = try {
                text.substring(8).split('&').any {
                    URLDecoder.decode(it.substringBefore('='), "UTF-8").equals("xs", true)
                }
            } catch (_: IllegalArgumentException) { false }
            if (!hasSource) return ordinary
        }
        val invalid = TorrentLinkCheck.Problem(INVALID)
        val invalidSelection = TorrentLinkCheck.Problem(tr("local_torrent_link.use_one_file_selection_with_up_to",
            "Use one file selection with up to 300 distinct indices and no overlapping ranges."))
        var source: String? = null
        var selected: Set<Int>? = null
        try {
            for (field in text.substring(8).split('&')) {
                if ('=' !in field) return invalid
                val value = URLDecoder.decode(field.substringAfter('='), "UTF-8")
                when (URLDecoder.decode(field.substringBefore('='), "UTF-8").lowercase()) {
                    "xt" -> if (!value.startsWith("urn:btmh:", ignoreCase = true) &&
                        !value.startsWith("urn:btih:", ignoreCase = true)) return invalid
                    "so" -> {
                        if (!allowSelection) return invalid
                        if (selected != null) return invalidSelection
                        selected = io.github.gamesbyian.chunks.engine.LocalMagnetSelection.forPicker(value) ?: return invalidSelection
                    }
                    "xs" -> {
                        if (source != null || value.trim() != value || '#' in value) return invalid
                        source = value
                    }
                    "dn", "tr" -> Unit // Only metadata from the reviewed document will be used.
                    else -> return invalid // In particular, never silently drop a file selection.
                }
            }
        } catch (_: IllegalArgumentException) { return invalid }
        val link = TorrentLinkCheck.inspect(source ?: return invalid) as? TorrentLinkCheck.Fetchable ?: return invalid
        return link.copy(expectedV2 = requireNotNull(topics.btmh), selected = selected, expectedV1 = topics.btih)
    }

    /** Only the Local interactive form can keep proposed choices through document review. */
    fun fetchForDraft(link: TorrentLinkCheck.Fetchable,
                      fetch: (TorrentLinkCheck.Fetchable) -> TorrentLinkResult): TorrentLinkResult {
        val result = fetch(link)
        if (result !is TorrentLinkResult.Fetched) return result
        if (link.expectedV1 != null && (link.expectedV2 == null || result.preview.infoHashV1 != link.expectedV1 ||
                result.preview.v2InfoHash != link.expectedV2 || result.preview.isPrivate))
            return TorrentLinkResult.Refused(tr("local_torrent_link.the_public_document_must_match_both_magnet",
                "The public document must match both magnet hashes. Nothing was added."))
        val wanted = link.selected ?: return result
        val refused = TorrentLinkResult.Refused(
            tr("local_torrent_link.could_not_match_the_magnets_file_selection",
                "Could not match the magnet’s file selection to this public torrent. Check for missing files or padding indices."))
        if (link.expectedV2 == null || result.preview.v2InfoHash != link.expectedV2) return refused
        val draft = selectedLocalDraft(result.bytes, result.preview, wanted) ?: return refused
        return result.copy(proposedFiles = draft.proposedFiles ?: return refused)
    }
}
