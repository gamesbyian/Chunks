package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/**
 * O109: one explicitly reviewed entry for a portable public-share manifest.
 * This is an offline export, not a hosted feed, publication receipt or proof of seed availability.
 * Only exact topics from the current Create result are exported, never its original magnet,
 * which can contain display names, tracker URLs and other recipient-visible parameters.
 */
internal class PublicShareManifest private constructor(
    private val identity: TorrentIdentity,
    val title: String,
    val description: String,
    val reviewedAt: Instant
) {
    val shareId = "urn:chunks:share:" + identity.encode()
    val magnet = buildString {
        append("magnet:?")
        identity.v1?.let { append("xt=urn:btih:").append(it) }
        identity.v2?.let {
            if (identity.v1 != null) append('&')
            append("xt=urn:btmh:1220").append(it)
        }
    }

    fun bytes(): ByteArray = JSONObject()
        .put("format", "chunks-public-share-manifest")
        .put("version", 1)
        .put("entries", JSONArray().put(JSONObject()
            .put("id", shareId)
            .put("reviewedAt", reviewedAt.toString())
            .put("title", title)
            .put("description", description)
            .put("magnet", magnet)
            .put("visibility", "public")
            .put("provenance", "chunks-create")
            .put("publication", "export-only")
            .put("availability", "unverified")))
        .toString(2).toByteArray(Charsets.UTF_8)

    companion object {
        const val MAX_TITLE = 256
        const val MAX_DESCRIPTION = 1024
        const val FILE_NAME = "chunks-public-share.json"

        /** The result must have every full topic, not an inferred v2 prefix or a private magnet. */
        private fun publicIdentity(
            created: TorrentMetainfoBuilder.Created, privateTorrent: Boolean
        ): TorrentIdentity? {
            if (privateTorrent) return null
            val magnet = created.magnet ?: return null
            return runCatching {
                val identity = TorrentIdentity(
                    (created as? TorrentMetainfoBuilder.Result)?.infoHashV1, created.infoHashV2
                )
                val topics = TorrentMagnetTopics.parse(magnet)
                identity.takeIf { topics.btih == it.v1 && topics.btmh == it.v2 }
            }.getOrNull()
        }

        fun available(created: TorrentMetainfoBuilder.Created, privateTorrent: Boolean): Boolean =
            publicIdentity(created, privateTorrent) != null

        fun review(
            created: TorrentMetainfoBuilder.Created,
            privateTorrent: Boolean,
            title: String,
            description: String,
            reviewedAt: Instant
        ): PublicShareManifest {
            val identity = requireNotNull(publicIdentity(created, privateTorrent)) {
                "Only a current public creation with complete torrent topics can be exported."
            }
            val name = title.trim()
            val detail = description.trim()
            require(name.isNotEmpty() && title.length <= MAX_TITLE && validText(title, false)) {
                "Enter a public title of 1 to 256 characters without control characters."
            }
            require(description.length <= MAX_DESCRIPTION && validText(description, true)) {
                "Enter a description of up to 1,024 characters without control characters."
            }
            return PublicShareManifest(identity, name, detail, reviewedAt)
        }

        private fun validText(value: String, multiline: Boolean): Boolean =
            value.indices.all { index ->
                val c = value[index]
                when {
                    Character.isHighSurrogate(c) ->
                        index + 1 < value.length && Character.isLowSurrogate(value[index + 1])
                    Character.isLowSurrogate(c) ->
                        index > 0 && Character.isHighSurrogate(value[index - 1])
                    c.isISOControl() -> multiline && (c == '\n' || c == '\t')
                    else -> true
                }
            }
    }
}
