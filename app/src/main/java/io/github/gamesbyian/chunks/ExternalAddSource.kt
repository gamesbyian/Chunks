package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import android.content.Intent
import android.net.Uri
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One source chosen from an Android VIEW/SEND intent, with no I/O or engine
 * mutation. A genuine .torrent document has precedence over incidental
 * EXTRA_TEXT in the same share: there must never be two competing Add drafts.
 *
 * Source values and content URIs may contain private tokens. The caller holds
 * these only in process memory and routes to an explicit Add review.
 */
internal sealed interface ExternalAddSource {
    // Data-class default toString() prints the entire private tracker/passkey
    // or provider document URI. Keep equality/copy for exact source comparison,
    // but never accidentally leak that payload in diagnostics or test failures.
    data class Magnet(val value: String) : ExternalAddSource {
        override fun toString(): String = "ExternalAddSource.Magnet(private)"
    }
    /** A source link only. Existing Add must explicitly fetch, validate and confirm its metainfo. */
    data class TorrentLink(val value: String) : ExternalAddSource {
        override fun toString(): String = "ExternalAddSource.TorrentLink(private)"
    }
    data class TorrentDocument(
        val uri: Uri,
        /** A watched-folder document is validated under its local disclosure gate and carries no cleanup capability. */
        val readOnlyReview: PendingLocalAdd? = null
    ) : ExternalAddSource {
        override fun toString(): String = "ExternalAddSource.TorrentDocument(private)"

        suspend fun review(resolver: android.content.ContentResolver, localSelected: Boolean = false,
                   qBittorrentSelected: Boolean = false): PendingLocalAdd {
            readOnlyReview?.let {
                require(localSelected || it.preview.infoHashV1 != null) { tr("external_add_source.choose_this_device_for_v2",
                    "Choose This device for v2.") }
                return it
            }
            if (localSelected || qBittorrentSelected) return SharedTorrentDocument.readPickedLocal(resolver, uri)
            val document = SharedTorrentDocument.read(resolver, uri)
            return PendingLocalAdd(document.preview, document.bytes, uri)
        }
    }

    companion object {
        fun fromIntent(intent: Intent?): ExternalAddSource? = try {
            when (intent?.action) {
                Intent.ACTION_VIEW -> SharedTorrentDocument.fromIntent(intent)?.let { TorrentDocument(it) }
                    ?: intent.dataString?.let(::schemeNormalizedMagnet)?.let(::Magnet)
                Intent.ACTION_SEND -> fromShare(intent)
                else -> null
            }
        } catch (_: RuntimeException) {
            // A malformed parcel refuses the whole source selection.
            null
        }

        private fun fromShare(intent: Intent): ExternalAddSource? {
            val shared = SharedAndroidItem.read(intent) as? SharedAndroidItem.One ?: return null
            shared.uri?.takeIf { SharedTorrentDocument.accepts(it, intent) }?.let { return TorrentDocument(it) }
            // An explicit document handoff never turns into a text draft when its type is wrong.
            if (shared.stream != null) return null
            val uri = shared.clip?.uri
            val text = shared.clip?.text?.toString()
            val extra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            // Compare every asserted spelling before parsing the chosen source.
            // The host, path, query and fragment remain exact.
            val candidate = (uri?.toString() ?: text ?: extra ?: return null).trim()
            if (candidate.length > MagnetDraftCheck.MAX_LENGTH) return null
            val source = AddSourceScheme.canonical(candidate)
            if (uri != null && !text.isNullOrBlank() && AddSourceScheme.canonical(text.trim()) != source) return null
            if (intent.hasExtra(Intent.EXTRA_TEXT) && (uri != null || text != null) &&
                extra?.trim()?.let { AddSourceScheme.canonical(it) } != source) return null
            return sharedTextSource(source)
        }

        /** No URL fetch here. The exact spelling has already been selected. */
        private fun sharedTextSource(source: String): ExternalAddSource? {
            schemeNormalizedMagnet(source)?.let { return Magnet(it) }
            if (TorrentLinkCheck.inspect(source, allowHttp = true) !is TorrentLinkCheck.Fetchable) return null
            return TorrentLink(source)
        }

        private fun schemeNormalizedMagnet(value: String): String? {
            val candidate = value.trim()
            val scheme = AddSourceScheme.MAGNET
            if (candidate.length > MagnetDraftCheck.MAX_LENGTH || !scheme.matches(candidate)) return null
            return scheme.canonical(candidate)
        }
    }
}
