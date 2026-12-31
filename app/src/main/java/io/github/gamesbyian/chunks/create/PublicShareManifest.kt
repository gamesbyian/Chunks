package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.storage.sha256
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O109: an explicitly reviewed entry for a portable public-share manifest.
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
    /** How the action history names this torrent on this device. */
    internal fun recordIdentity() = identity.storedIdentity()
    val shareId = ID_PREFIX + identity.encode()
    val magnet = buildString {
        append("magnet:?")
        identity.v1?.let { append("xt=urn:btih:").append(it) }
        identity.v2?.let {
            if (identity.v1 != null) append('&')
            append("xt=urn:btmh:1220").append(it)
        }
    }

    fun bytes(format: PublicShareExportFormat = PublicShareExportFormat.JSON): ByteArray = collectionBytes(listOf(this), format)

    /** Only a previously reviewed public entry may be revised; identity is immutable. */
    fun revise(title: String, description: String, reviewedAt: Instant): PublicShareManifest =
        checkedEntry(identity, title, description, reviewedAt)

    private fun json() = JSONObject()
        .put("id", shareId)
        .put("reviewedAt", reviewedAt.toString())
        .put("title", title)
        .put("description", description)
        .put("magnet", magnet)
        .put("visibility", "public")
        .put("provenance", "chunks-create")
        .put("publication", "export-only")
        .put("availability", "unverified")

    // Untrusted input can only leave this parser as a recipient preview, never a publishable entry.
    class Preview internal constructor(val title: String, val description: String, val magnet: String)

    class CollectionPreview(items: List<Preview>, val digest: String) : Iterable<Preview> by items {
        val size = items.size
        fun accepts(expected: String) = expected.isEmpty() ||
            (expected.matches(Regex("[0-9a-fA-F]{64}")) && expected.equals(digest, ignoreCase = true))
    }

    companion object {
        const val MAX_INPUT = 256 * 1024

        fun previews(text: String): CollectionPreview? {
            val items = parseItems(text) ?: return null
            val bytes = try { text.encodeToByteArray(throwOnInvalidSequence = true) }
                catch (_: java.nio.charset.CharacterCodingException) { return null }
            return CollectionPreview(items, sha256(bytes))
        }

        /** Read the exact source bytes. An immutable hosted address must match before parsing. */
        fun previews(bytes: ByteArray, expectedDigest: String? = null, atomOnly: Boolean = false): CollectionPreview? {
            if (bytes.size !in 1..MAX_INPUT) return null
            val pinnedDigest = expectedDigest?.let {
                sha256(bytes).takeIf { digest -> digest == it } ?: return null
            }
            val text = try { bytes.decodeToString(throwOnInvalidSequence = true) }
                catch (_: java.nio.charset.CharacterCodingException) { return null }
            if (atomOnly && !text.startsWith("<?xml")) return null
            val items = parseItems(text) ?: return null
            return CollectionPreview(items, pinnedDigest ?: sha256(bytes))
        }

        private fun parseItems(text: String): List<Preview>? {
            if (text.length !in 1..MAX_INPUT) return null
            return try {
                if (text.startsWith("<?xml")) return atomEntries(text).map { Preview(it.title, it.description, it.magnet) }
                val root = ExactRpcJson.objectBody(text)
                check(root.opt("version") == 1L)
                decodeCollection(root).ifEmpty { return null }.map {
                    check((it.title + it.description).none { c -> Character.getType(c) == Character.FORMAT.toInt() })
                    Preview(it.title, it.description, it.magnet)
                }
            } catch (_: Exception) { null }
        }

        /** Reconstruct the complete Chunks export before accepting any topic. No generic feed links. */
        internal fun atomEntries(text: String): List<PublicShareManifest> {
            require(text.length in 1..MAX_INPUT)
            require("<!" !in text && '\u0000' !in text)
            val parser = android.util.Xml.newPullParser()
            parser.setInput(text.reader())
            val items = mutableListOf<PublicShareManifest>()
            fun field(name: String): String {
                require(parser.nextTag() == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == name)
                return parser.nextText()
            }
            while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                require(parser.depth <= 4)
                if (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG || parser.name != "entry") continue
                require(parser.depth == 2 && items.size < MAX_ENTRIES)
                val id = field("id")
                val identity = requireNotNull(TorrentIdentity.decode(id.removePrefix(ID_PREFIX)))
                val title = field("title")
                val updated = Instant.parse(field("updated"))
                val description = field("summary")
                require((title + description).none { Character.getType(it) == Character.FORMAT.toInt() })
                items += checkedEntry(identity, title, description, updated)
            }
            // Includes the feed membership ID, exact magnet parameters, order and visibility metadata.
            require(PublicShareAtom.text(items) == text)
            return items
        }

        const val MAX_TITLE = 256
        const val MAX_DESCRIPTION = 1024
        const val FILE_NAME = "chunks-public-share.json"
        const val MAX_ENTRIES = 32
        private const val FORMAT = "chunks-public-share-manifest"
        private const val ID_PREFIX = "urn:chunks:share:"
        private val ENTRY_KEYS = setOf("id", "reviewedAt", "title", "description", "magnet",
            "visibility", "provenance", "publication", "availability")

        /** Empty collections can be stored, but must never be handed off as a reviewed export. */
        fun collectionBytes(entries: List<PublicShareManifest>,
                            format: PublicShareExportFormat = PublicShareExportFormat.JSON): ByteArray {
            require(entries.isNotEmpty())
            return when (format) {
                PublicShareExportFormat.JSON -> collectionJson(entries).toString(2).toByteArray(Charsets.UTF_8)
                PublicShareExportFormat.ATOM -> PublicShareAtom.encode(entries)
            }
        }

        internal fun collectionJson(entries: List<PublicShareManifest>): JSONObject {
            require(entries.size <= MAX_ENTRIES && entries.map { it.shareId }.distinct().size == entries.size)
            return JSONObject().put("format", FORMAT).put("version", 1)
                .put("entries", JSONArray().apply { entries.forEach { put(it.json()) } })
        }

        /** Private store decoding only. No import or arbitrary magnet grants public-share authority. */
        internal fun decodeStoredCollection(json: JSONObject): List<PublicShareManifest> {
            check(json.opt("version") == 1)
            return decodeCollection(json)
        }

        private fun decodeCollection(json: JSONObject): List<PublicShareManifest> {
            check(json.keys().asSequence().toSet() == setOf("format", "version", "entries"))
            check(json.opt("format") == FORMAT)
            val entries = json.opt("entries") as? JSONArray ?: error(tr("create.public_share_manifest.invalid_collection",
                "Invalid collection"))
            check(entries.length() <= MAX_ENTRIES)
            return List(entries.length()) { index ->
                val item = entries.opt(index) as? JSONObject ?: error(tr("create.public_share_manifest.invalid_public_entry",
                    "Invalid public entry"))
                check(item.keys().asSequence().toSet() == ENTRY_KEYS)
                fun field(key: String): String = item.opt(key) as? String ?: error(tr("create.public_share_manifest.invalid_public_entry",
                    "Invalid public entry"))
                val id = field("id")
                check(id.startsWith(ID_PREFIX))
                val identity = checkNotNull(TorrentIdentity.decode(id.removePrefix(ID_PREFIX)))
                val time = field("reviewedAt")
                val entry = checkedEntry(identity, field("title"), field("description"), Instant.parse(time))
                check(entry.shareId == id && entry.magnet == field("magnet") &&
                    entry.title == field("title") && entry.description == field("description") &&
                    entry.reviewedAt.toString() == time &&
                    field("visibility") == "public" && field("provenance") == "chunks-create" &&
                    field("publication") == "export-only" && field("availability") == "unverified")
                entry
            }.also { check(it.map(PublicShareManifest::shareId).distinct().size == it.size) }
        }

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
                tr("create.public_share_manifest.only_a_current_public_creation_with_complete",
                    "Only a current public creation with complete torrent topics can be exported.")
            }
            return checkedEntry(identity, title, description, reviewedAt)
        }

        private fun checkedEntry(
            identity: TorrentIdentity, title: String, description: String, reviewedAt: Instant
        ): PublicShareManifest {
            val name = title.trim()
            val detail = description.trim()
            require(name.isNotEmpty() && title.length <= MAX_TITLE && validText(title, false)) {
                tr("create.public_share_manifest.enter_a_public_title_of_1_to",
                    "Enter a public title of 1 to 256 characters without control characters.")
            }
            require(description.length <= MAX_DESCRIPTION && validText(description, true)) {
                tr("create.public_share_manifest.enter_a_description_of_up_to_1",
                    "Enter a description of up to 1,024 characters without control characters.")
            }
            return PublicShareManifest(identity, name, detail, reviewedAt)
        }

        private fun validText(value: String, multiline: Boolean): Boolean {
            var index = 0
            while (index < value.length) {
                val point = value.codePointAt(index)
                val valid = when (point) {
                    9, 10 -> multiline
                    in 0x20..0x7e, in 0xa0..0xd7ff, in 0xe000..0xfffd, in 0x10000..0x10ffff -> true
                    else -> false
                }
                if (!valid) return false
                index += Character.charCount(point)
            }
            return true
        }
    }
}

internal enum class PublicShareExportFormat(val fileName: String, val mime: String, private val labelMessage: Message) {
    JSON(PublicShareManifest.FILE_NAME, "application/json", message("create.public_share_manifest.public_share_manifest",
        "public share manifest")),
    ATOM(PublicShareAtom.FILE_NAME, PublicShareAtom.MIME, message("create.public_share_manifest.public_atom_feed", "public Atom feed"));
    val label: String get() = labelMessage.text
}
