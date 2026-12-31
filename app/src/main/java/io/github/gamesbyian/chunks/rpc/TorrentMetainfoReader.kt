package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import io.github.gamesbyian.chunks.l10n.tr

/** Reviewed metainfo may have no v1 digest. Never fabricate one from a wire locator. */
sealed interface LocalMetainfoPreview {
    val name: String
    val infoHashV1: String?
    val v2InfoHash: String?
    val fileCount: Int
    val sizeBytes: Long
    val pieceLength: Long
    val trackerCount: Int
    val trackerHosts: List<String>
    /** O212: distinct ws/wss (WebTorrent) tracker URLs, which the native engine never uses. */
    val browserTrackerCount: Int get() = 0
    val isPrivate: Boolean
    val files: List<TorrentMetainfoFile>
    val identity: TorrentIdentity get() = TorrentIdentity(infoHashV1, v2InfoHash)
    val expectedHash: String get() = infoHashV1 ?: requireNotNull(v2InfoHash)
}

private data class V2LocalPreview(
    override val name: String, override val v2InfoHash: String, override val sizeBytes: Long,
    override val pieceLength: Long, override val trackerCount: Int, override val trackerHosts: List<String>,
    override val isPrivate: Boolean, override val files: List<TorrentMetainfoFile>,
    override val browserTrackerCount: Int = 0
) : LocalMetainfoPreview {
    override val infoHashV1: String? get() = null
    override val fileCount: Int get() = files.size
    override fun toString() = "Local v2 definition"
}

/** Immutable, content-verified local .torrent preview; never starts a transfer. */
data class TorrentMetainfoPreview(
    override val name: String,
    override val infoHashV1: String,
    override val fileCount: Int,
    override val sizeBytes: Long,
    override val pieceLength: Long,
    /** Distinct http(s)/udp tracker URLs in `announce` and `announce-list`; 0 = tracker-less. */
    override val trackerCount: Int = 0,
    /** Lower-case tracker host names only (no paths, passkeys or ports), for rule matching. */
    override val trackerHosts: List<String> = emptyList(),
    /** The info dictionary's private flag. */
    override val isPrivate: Boolean = false,
    /** Multi-file layout in metainfo order (the engine's file index); empty for a single file. */
    override val files: List<TorrentMetainfoFile> = emptyList(),
    /**
     * Full 64-hex BEP 52 digest of a hybrid whose v2 definition and v1 layout were
     * independently verified to agree ([TorrentMetainfoReader.reviewForAdd] only).
     * Null for v1 metainfo. [infoHashV1] is always a genuine v1 digest, never a v2 locator.
     */
    override val v2InfoHash: String? = null,
    override val browserTrackerCount: Int = 0
) : LocalMetainfoPreview {
    /** Both exact digests the person reviewed; null for v1 metainfo. */
    internal fun hybridIdentity(): TorrentIdentity? = v2InfoHash?.let { TorrentIdentity(infoHashV1, it) }
}

/** One declared file: "name/sub/file" path, byte length, and BEP 47 padding flag. */
data class TorrentMetainfoFile(val path: String, val sizeBytes: Long, val padding: Boolean)

/**
 * Bounded bencode reader for BitTorrent v1 metainfo. Computes infohash from
 * the ORIGINAL on-disk info dictionary bytes, not re-encoded values.
 *
 * The importer intentionally refuses v2/hybrid and noncanonical/path-unsafe
 * metainfo until those formats have separate acceptance. It never opens
 * remote URLs, creates server directories or sends RPC commands.
 */
object TorrentMetainfoReader {
    /** The size libtorrent itself accepts by default. Holds about 500,000 v1 piece hashes. */
    const val MAX_BYTES = 10 * 1024 * 1024
    val TOO_LARGE: String get() = tr("rpc.torrent_metainfo_reader.torrent_metadata_must_be_at_most_10", "Torrent metadata must be at most 10 MiB")
    const val MAX_FILES = 20_000
    // Five elements for each of 20,000 files, twice over in a hybrid, and v2 piece layers.
    private const val MAX_NODES = 500_000
    private val INTEGER = Regex("(0|-?[1-9][0-9]*)")
    private const val MAX_DEPTH = 32

    /**
     * A NEW remote Add imports metainfo, not another client's resume settings.
     * Match ruTorrent's ordinary new-Add behavior: drop only its top-level
     * session/resume dictionaries (which can carry all-files-OFF priorities).
     * Copy every retained entry verbatim, especially the original info bytes,
     * trackers and private flag. The source document itself is never modified.
     */
    internal fun forNewRemoteAdd(bytes: ByteArray): ByteArray {
        val reader = Reader(bytes)
        reader.previewV1(reader.readRoot())
        val omitted = setOf("rtorrent", "libtorrent_resume")
        if (reader.rootEntries.keys.none { it in omitted }) return bytes.copyOf()
        return java.io.ByteArrayOutputStream(bytes.size).apply {
            write('d'.code)
            reader.rootEntries.forEach { (key, range) ->
                if (key !in omitted) write(bytes, range.first, range.last - range.first + 1)
            }
            write('e'.code)
        }.toByteArray()
    }

    /**
     * F08.13 share copy: a NEW document holding only this definition's `info` dictionary, copied byte for byte, so
     * the v1 info hash is unchanged. Every other top-level entry (announce, announce-list, comment, created by,
     * url-list web seeds, nodes and any client resume data) is dropped, because those are where tracker addresses,
     * passkeys and other personal links live. The `info` dictionary itself is never edited.
     */
    internal fun infoOnlyCopy(bytes: ByteArray): InfoOnlyCopy {
        val reader = Reader(bytes)
        val root = reader.readRoot()
        reader.previewV1(root)
        val info = root["info"] as Map<*, *>
        val copy = java.io.ByteArrayOutputStream(reader.infoEnd - reader.infoStart + 8).apply {
            write("d4:info".toByteArray(Charsets.US_ASCII))
            write(bytes, reader.infoStart, reader.infoEnd - reader.infoStart)
            write('e'.code)
        }.toByteArray()
        return InfoOnlyCopy(copy, reader.rootEntries.keys.filter { it != "info" }.sorted(), info.containsKey("source"))
    }

    /** BEP 52 needs both original binary dictionaries. Never re-encode the info dictionary
     * or retain arbitrary outer fields from the tracker-bearing source. */
    internal fun trackerlessV2Copy(bytes: ByteArray, expected: TorrentIdentity): ByteArray =
        checkedV2Copy(bytes, expected, forRegistration = false)

    /** The same proven definition with its tracker and web seed addresses; every other outer field is dropped. */
    internal fun addressedV2Copy(bytes: ByteArray, expected: TorrentIdentity): ByteArray =
        checkedV2Copy(bytes, expected, forRegistration = false, addresses = true)

    /** Keep original tracker tiers for registration. Never forward resume state or path overrides. */
    internal fun checkedRemoteV2Document(bytes: ByteArray, expected: TorrentIdentity): ByteArray =
        checkedV2Copy(bytes, expected, forRegistration = true)

    /** Folder timers admit one literal layout. No alternate encodings, links, attributes or hidden members. */
    internal fun checkScheduledV1Folder(bytes: ByteArray) {
        checkScheduledV1Folder(Reader(bytes).readRoot()["info"] as Map<*, *>)
    }

    private fun checkScheduledV1Folder(info: Map<*, *>) {
        require(info.keys == setOf("files", "name", "piece length", "pieces"))
        for (file in info["files"] as List<*>) {
            val fields = file as Map<*, *>
            require(fields.keys == setOf("length", "path") && (fields["path"] as List<*>).size == 1)
        }
    }

    /** Scheduled intake submits the original, so even ignored discovery fields must be absent. */
    internal fun checkScheduledV2(bytes: ByteArray, expected: TorrentIdentity) {
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        checkV2CopySource(reader, reader.readRoot(), expected, forRegistration = true, scheduled = true)
    }

    private fun checkV2CopySource(reader: Reader, root: Map<String, Any>, expected: TorrentIdentity,
                                  forRegistration: Boolean, scheduled: Boolean = false) {
        val definition = inspectV2(reader, root)
        require(expected.v2 != null && definition.identity == expected)
        val info = root["info"] as Map<*, *>
        // An extension inside info cannot be stripped without changing the identity.
        // Decline unreviewed extensions, including private source labels and collections.
        require(info.keys.all { it in setOf("file tree", "files", "length", "meta version", "name",
            "piece length", "pieces", "private") })
        (info["files"] as? List<*>)?.forEach { file ->
            require((file as Map<*, *>).keys.all { it in setOf("path", "length", "attr") })
        }
        fun checkLeaves(tree: Map<*, *>) {
            for ((name, child) in tree) {
                val fields = child as Map<*, *>
                if (name == "") {
                    require(fields.keys.all { it in setOf("length", "pieces root", "attr") })
                    if (scheduled && definition.files.size > 1) require("attr" !in fields)
                }
                else checkLeaves(fields)
            }
        }
        checkLeaves(info["file tree"] as Map<*, *>)
        if (scheduled) {
            require(reader.rootEntries.keys.all { it in setOf("info", "piece layers", "created by",
                "creation date", "comment", "encoding") })
            if (definition.files.size == 1) {
                require(definition.declaredBackingPath(definition.files.single()) == definition.name)
            } else {
                require(definition.files.size in 2..32 && definition.files.none { '/' in it.path })
                for (file in (info["files"] as? List<*>).orEmpty()) {
                    val attr = (file as Map<*, *>)["attr"] ?: continue
                    require(attr is ByteArray && attr.contentEquals("p".toByteArray()))
                }
            }
        }
        if (forRegistration) {
            require(reader.rootEntries.keys.all { it in setOf("announce", "announce-list", "created by",
                "creation date", "comment", "encoding", "info", "piece layers") })
            require(definition.files.size in 1..256 && definition.files.all { it.length > 0L })
            require(definition.files.sumOf { 1L + (it.length - 1) / definition.pieceLength } <= ReportedPieceMap.MAX_PIECES)
        }
    }

    private fun checkedV2Copy(bytes: ByteArray, expected: TorrentIdentity, forRegistration: Boolean,
                              addresses: Boolean = false): ByteArray {
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        checkV2CopySource(reader, reader.readRoot(), expected, forRegistration)
        if (forRegistration) return bytes.copyOf()
        val copy = java.io.ByteArrayOutputStream(bytes.size).apply {
            write('d'.code)
            // Bencoded dictionary order.
            for (key in listOf("announce", "announce-list", "info", "piece layers", "url-list")) {
                val outer = key == "announce" || key == "announce-list" || key == "url-list"
                if (outer && (!addresses || key !in reader.rootEntries)) continue
                val range = reader.rootEntries.getValue(key)
                write(bytes, range.first, range.last - range.first + 1)
            }
            write('e'.code)
        }.toByteArray()
        val checked = reviewLocalFile(copy)
        require(checked.identity == expected)
        if (addresses) require(shareAddresses(copy) != null)
        else require(checked.trackerCount == 0 && checked.trackerHosts.isEmpty())
        return copy
    }

    /** [bytes] is the share copy; [droppedKeys] the top-level entries left out; [namesSource] an info `source` field. */
    internal class InfoOnlyCopy(val bytes: ByteArray, val droppedKeys: List<String>, val namesSource: Boolean)

    internal class PublicLinks(val similar: Set<String>, val collections: Set<String>)

    /** Only fields covered by the reviewed topics can guide a local search.
     * Ignore unauthenticated outer links and malformed hints. Never return collection labels. */
    internal fun publicLinks(bytes: ByteArray, expected: TorrentIdentity): PublicLinks? {
        if (bytes.size !in 1..MAX_BYTES) return null
        return try {
            val reader = Reader(bytes, canonicalBinaryKeys = expected.v2 != null)
            val info = reader.readRoot()["info"] as? Map<*, *> ?: return null
            if (info["private"] != null && info["private"] != 0L) return null
            val v2 = info["meta version"] == 2L
            val v1 = !v2 || info.containsKey("pieces")
            if (reader.identity(v1, v2) != expected) return null
            fun fields(key: String): List<ByteArray> {
                val items = info[key] ?: return emptyList()
                require(items is List<*> && items.size <= 20)
                return items.map { it as ByteArray }
            }
            val similar = fields("similar").mapTo(mutableSetOf()) {
                require(it.size == 20 && it.any { byte -> byte.toInt() != 0 })
                it.toHexString()
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val collections = fields("collections").mapTo(mutableSetOf()) {
                require(it.size in 1..128)
                val value = it.decodeToString(throwOnInvalidSequence = true)
                require(value.isNotBlank() && value == value.trim() &&
                    value.none { c -> c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() })
                digest.digest(it).toHexString()
            }
            PublicLinks(similar, collections)
        } catch (_: Exception) { null }
    }

    internal class V1PieceLayout(val preview: TorrentMetainfoPreview, val digests: ByteArray)

    /** Return the layout and its piece sequence from the same validated v1 dictionary. */
    internal fun v1PieceLayout(bytes: ByteArray): V1PieceLayout {
        val reader = Reader(bytes)
        val root = reader.readRoot()
        return V1PieceLayout(reader.previewV1(root), pieceDigests(root))
    }

    /** Piece signatures from an exact reviewed definition. Hybrids also validate the complete BEP 52 layout. */
    internal fun reviewedPieceHashes(bytes: ByteArray, expected: TorrentMetainfoPreview): ByteArray {
        val hybrid = expected.v2InfoHash != null
        val reader = Reader(bytes, canonicalBinaryKeys = hybrid)
        val root = reader.readRoot()
        val observed = if (hybrid) reader.previewHybridForAdd(root) else reader.previewV1(root)
        require(observed == expected)
        return pieceDigests(root)
    }

    private fun pieceDigests(root: Map<String, Any>): ByteArray = (root["info"] as Map<*, *>)["pieces"] as ByteArray

    // XMWebUI also accepts Vuze components through torrent-add. Only forward
    // ordinary v1 dictionaries, never client state or alternate instructions.
    internal fun ordinaryBiglyDocument(bytes: ByteArray): Boolean {
        val root = Reader(bytes).readRoot()
        // Descriptions and web seeds are ordinary. Anything BiglyBT reads as its own instruction is not.
        if (!setOf("info", "announce", "announce-list", "comment", "created by", "creation date", "encoding", "url-list",
                "publisher", "publisher-url", "website", "title", "locale").containsAll(root.keys)) return false
        val info = root["info"] as? Map<*, *> ?: return false
        if (info.keys.any { it !in setOf("name", "length", "files", "piece length", "pieces", "private",
                "source", "collections", "md5sum") }) return false
        return (info["files"] as? List<*>)?.all {
            it is Map<*, *> && it.keys.containsAll(setOf("length", "path")) &&
                (it.keys - setOf("length", "path", "md5sum", "md5", "sha1", "crc32", "mtime")).isEmpty()
        } ?: true
    }

    /** Same literal, info-only v1 layout as scheduled folders, with canonical keys and bounded names. */
    internal fun routingFolder(bytes: ByteArray): TorrentMetainfoPreview {
        require(bytes.size in 1..100_000)
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        val root = reader.readRoot()
        require(root.keys == setOf("info"))
        val info = root["info"] as Map<*, *>
        checkScheduledV1Folder(info)
        val plan = v1Preview(root, info, reader.identity(v1 = true, v2 = false))
        require(plan.files.size in 2..32 && plan.sizeBytes in 1L..67_108_864L &&
            plan.pieceLength in 16_384L..16_777_216L && (plan.pieceLength and (plan.pieceLength - 1)) == 0L)
        val portable = Regex("[a-zA-Z0-9][a-zA-Z0-9 ._-]{0,99}")
        val reserved = Regex("con|prn|aux|nul|com[0-9]|lpt[0-9]", RegexOption.IGNORE_CASE)
        fun safe(name: String) = portable.matches(name) && !name.endsWith('.') && !name.endsWith(' ') &&
            !reserved.matches(name.substringBefore('.').trimEnd())
        require(safe(plan.name))
        val names = HashSet<String>()
        for (file in plan.files) {
            val name = file.path.removePrefix(plan.name + "/")
            require(name != file.path && file.sizeBytes > 0 && !file.padding && safe(name) && names.add(name.lowercase()))
        }
        return plan
    }

    /**
     * O153: the info-only definition an approved metadata-late Copy may send, for one file or a folder of any size.
     * The result always lists every file, unlike [preview].
     * Only the plain v1 dictionary is accepted: a private flag, an alternate path or any other extension is refused.
     */
    internal fun routedDefinition(bytes: ByteArray): TorrentMetainfoPreview {
        require(bytes.size in 1..MAX_BYTES)
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        val root = reader.readRoot()
        require(root.keys == setOf("info"))
        val info = root["info"] as Map<*, *>
        val members = info["files"] as? List<*>
        require(info.keys == setOf(if (members == null) "length" else "files", "name", "piece length", "pieces"))
        members?.forEach { file ->
            val fields = file as Map<*, *>
            require(fields.keys == setOf("length", "path") && (fields["path"] as List<*>).size in 1..MAX_ROUTED_DEPTH)
        }
        val plan = v1Preview(root, info, reader.identity(v1 = true, v2 = false))
        require(plan.fileCount in 1..MAX_ROUTED_FILES && plan.sizeBytes > 0 &&
            plan.pieceLength >= 16_384L && (plan.pieceLength and (plan.pieceLength - 1)) == 0L)
        if (members == null) {
            checkRoutedPaths(plan.name, null)
            return plan.copy(files = listOf(TorrentMetainfoFile(plan.name, plan.sizeBytes, false)))
        }
        checkRoutedPaths(plan.name, plan.files)
        return plan
    }

    /**
     * The v2 or hybrid counterpart of [routedDefinition]: a public definition without trackers, web seeds or other outer
     * fields, and every file of it as a client lays it out. Throws for anything that cannot be routed without review.
     */
    internal fun routedV2Definition(bytes: ByteArray, expected: TorrentIdentity): RoutedV2 {
        require(bytes.size in 1..MAX_BYTES)
        val copy = trackerlessV2Copy(bytes, expected)
        val info = Reader(copy, canonicalBinaryKeys = true).readRoot()["info"] as Map<*, *>
        require("private" !in info)
        val definition = inspectV2(copy)
        val files = definition.files.map { TorrentMetainfoFile(definition.declaredBackingPath(it), it.length, false) }
        require(files.size in 1..MAX_ROUTED_FILES && files.all { it.sizeBytes > 0 })
        val single = files.singleOrNull()?.path == definition.name
        checkRoutedPaths(definition.name, files.takeUnless { single })
        return RoutedV2(copy, definition.name, files)
    }

    internal class RoutedV2(val bytes: ByteArray, val name: String, val files: List<TorrentMetainfoFile>)

    /** One plain path per file on every server. [files] is null for a single file that is named like the torrent. */
    private fun checkRoutedPaths(root: String, files: List<TorrentMetainfoFile>?) {
        fun safe(name: String) = name.isNotBlank() && name != "." && name != ".." && name.toByteArray().size <= 255 &&
            name.indices.none { name[it].isISOControl() || name[it] == '/' || name[it] == '\\' ||
                Character.getType(name.codePointAt(it)) == Character.FORMAT.toInt() }
        require(safe(root))
        val names = HashSet<String>()
        val folders = mutableMapOf<String, String>()
        for (file in files.orEmpty()) {
            val relative = file.path.removePrefix("$root/")
            val parts = relative.split('/')
            require(relative != file.path && !file.padding && parts.size <= MAX_ROUTED_DEPTH && parts.all(::safe))
            // Two names that differ only in case, or a file and a folder of one name, are one path on some servers.
            require(names.add(relative.lowercase()))
            var parent = relative.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                require(folders.getOrPut(parent.lowercase()) { parent } == parent)
                parent = parent.substringBeforeLast('/', "")
            }
        }
        require(folders.keys.none { it in names })
    }

    const val MAX_ROUTED_FILES = 2_000
    private const val MAX_ROUTED_DEPTH = 8

    /** Only the canonical dictionary understood by the browser peer. No other client directives. */
    internal fun browserDefinition(bytes: ByteArray): TorrentMetainfoPreview {
        require(bytes.size in 1..100_000)
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        val root = reader.readRoot()
        require(root.keys == setOf("info"))
        val info = root["info"] as Map<*, *>
        require(info.keys == setOf("length", "name", "piece length", "pieces"))
        val plan = v1Preview(root, info, reader.identity(v1 = true, v2 = false))
        require(plan.sizeBytes in 1L..67_108_864L && plan.pieceLength in 16_384L..16_777_216L &&
            (plan.pieceLength and (plan.pieceLength - 1)) == 0L)
        require(plan.name.length <= 255 && plan.name.isNotBlank() &&
            plan.name.indices.none { plan.name[it].isISOControl() ||
                Character.getType(plan.name.codePointAt(it)) == Character.FORMAT.toInt() })
        return plan
    }

    fun preview(bytes: ByteArray): TorrentMetainfoPreview =
        Reader(bytes).let { it.previewV1(it.readRoot()) }

    /** Observe the independently bounded share fields beside the validated v1 preview. */
    internal fun previewWithShareAddresses(bytes: ByteArray): Pair<TorrentMetainfoPreview, ShareAddresses?> {
        val reader = Reader(bytes)
        val root = reader.readRoot()
        return reader.previewV1(root) to shareAddresses(root)
    }

    private fun Reader.previewV1(root: Map<String, Any>): TorrentMetainfoPreview {
        val info = root["info"] as? Map<*, *> ?: error(tr("rpc.torrent_metainfo_reader.missing_torrent_info_dictionary",
            "Missing torrent info dictionary"))
        require(info["meta version"] == null) { tr("rpc.torrent_metainfo_reader.bittorrent_v2_hybrid_not_yet_supported",
            "BitTorrent v2/hybrid not yet supported") }
        return v1Preview(root, info, identity(v1 = true, v2 = false))
    }

    val V2_ONLY_ADD_REFUSED: String get() =
        tr("rpc.torrent_metainfo_reader.this_torrent_is_bittorrent_v2_only_choose",
            "This .torrent is BitTorrent v2 only. Choose the file in Local Add on this device. Nothing was added.")

    /** Whether the info dictionary declares BEP 52 metainfo. Bounded; validates nothing else. */
    internal fun declaresV2(bytes: ByteArray): Boolean {
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { TOO_LARGE }
        val info = Reader(bytes).readRoot()["info"] as? Map<*, *> ?: error(tr("rpc.torrent_metainfo_reader.missing_torrent_info_dictionary",
            "Missing torrent info dictionary"))
        return info["meta version"] != null
    }

    /**
     * Source review for Universal Add. v1 metainfo is exactly [preview]. A hybrid is
     * admitted only after its complete BEP 52 definition (file tree, piece layers,
     * Merkle roots, padding and offsets) validates and agrees with its v1 layout;
     * the result then carries both full digests. A v2-only definition is refused here.
     *
     * Only the Local engine's verified registration accepts a hybrid. Every remote
     * submission boundary re-runs the strict v1 [preview], which still refuses it.
     */
    fun reviewForAdd(bytes: ByteArray): TorrentMetainfoPreview {
        previewForV1Intake(bytes)?.let { return it }
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        return reader.previewHybridForAdd(reader.readRoot())
    }

    private fun Reader.previewHybridForAdd(root: Map<String, Any>): TorrentMetainfoPreview {
        val checked = inspectCheckedV2(this, root)
        val hybrid = requireNotNull(checked.hybrid) { V2_ONLY_ADD_REFUSED }
        return hybrid.copy(v2InfoHash = checked.layout.identity.v2)
    }

    private fun previewForV1Intake(bytes: ByteArray): TorrentMetainfoPreview? {
        val reader = Reader(bytes)
        val root = reader.readRoot()
        val info = root["info"] as? Map<*, *> ?: error(tr("rpc.torrent_metainfo_reader.missing_torrent_info_dictionary",
            "Missing torrent info dictionary"))
        return if (info["meta version"] == null) reader.previewV1(root) else null
    }

    /** Only explicit Local file intake can mint a pure-v2 review. */
    internal fun reviewLocalFile(bytes: ByteArray): LocalMetainfoPreview {
        previewForV1Intake(bytes)?.let { return it }
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        val root = reader.readRoot()
        val (definition, hybrid) = inspectCheckedV2(reader, root)
        if (hybrid != null) return hybrid.copy(v2InfoHash = definition.identity.v2)
        val info = root["info"] as Map<*, *>
        val files = definition.files.map { TorrentMetainfoFile(definition.declaredBackingPath(it), it.length, false) }
        val size = files.fold(0L) { sum, file -> Math.addExact(sum, file.sizeBytes) }
        require(size > 0) { tr("rpc.torrent_metainfo_reader.torrent_has_no_payload_bytes", "Torrent has no payload bytes") }
        return V2LocalPreview(definition.name, requireNotNull(definition.identity.v2), size, definition.pieceLength,
            trackerCount(root), trackerHosts(root), info["private"] == 1L, files, trackerCount(root, browser = true))
    }

    /** Untrusted inputs for offline layer reconstruction only. Never a preview or Add authority. */
    internal class LayerInput(val identity: TorrentIdentity, val raw: ByteArray, val pieceSize: Int,
                              val layers: Map<String, ByteArray>)

    internal fun layerInput(bytes: ByteArray): LayerInput {
        require(bytes.size in 1..MAX_BYTES)
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        val root = reader.readRoot()
        val info = root["info"] as Map<*, *>
        require(info["meta version"] == 2L && (info["private"] == null || info["private"] == 0L))
        val width = positive(info["piece length"])
        require(width in 16_384L..64L * 1024 * 1024 && width.countOneBits() == 1)
        val id = reader.identity(v1 = listOf("pieces", "files", "length").any(info::containsKey), v2 = true)
        val supplied = (root["piece layers"] ?: emptyMap<String, ByteArray>()) as Map<*, *>
        val layers = supplied.entries.associate { (key, value) ->
            require(key is String && key.length == 32 && value is ByteArray && value.isNotEmpty() && value.size % 32 == 0)
            key.toByteArray(Charsets.ISO_8859_1).toHexString() to value
        }
        return LayerInput(id, bytes.copyOfRange(reader.infoStart, reader.infoEnd), width.toInt(), layers)
    }

    /** Independently inspect BEP 52 before enabling any adapter or storage operation. */
    internal fun inspectV2(bytes: ByteArray): TorrentV2Definition {
        val reader = Reader(bytes, canonicalBinaryKeys = true)
        return inspectV2(reader, reader.readRoot())
    }

    private fun inspectV2(reader: Reader, root: Map<String, Any>): TorrentV2Definition =
        inspectCheckedV2(reader, root).layout

    private data class CheckedV2(val layout: TorrentV2Definition, val hybrid: TorrentMetainfoPreview?)

    private fun inspectCheckedV2(reader: Reader, root: Map<String, Any>): CheckedV2 {
        val info = root["info"] as? Map<*, *> ?: error(tr("rpc.torrent_metainfo_reader.missing_torrent_info_dictionary",
            "Missing torrent info dictionary"))
        require(info["meta version"] == 2L) { tr("rpc.torrent_metainfo_reader.expected_bittorrent_metainfo_version_2",
            "Expected BitTorrent metainfo version 2") }
        val name = cleanPart(info["name"])
        val alternateName = info["name.utf-8"]
        require(alternateName == null || cleanPart(alternateName) == name) { tr("rpc.torrent_metainfo_reader.conflicting_v2_torrent_names",
            "Conflicting v2 torrent names") }
        val pieceLength = positive(info["piece length"])
        require(pieceLength in 16_384..64L * 1024 * 1024 && (pieceLength and (pieceLength - 1)) == 0L) {
            tr("rpc.torrent_metainfo_reader.unsupported_v2_piece_length", "Unsupported v2 piece length")
        }
        val hasV1 = listOf("pieces", "files", "length").any(info::containsKey)
        val identity = reader.identity(v1 = hasV1, v2 = true)
        val v1 = if (hasV1) v1Preview(root, info, identity) else null
        val hybridPieces = v1?.let { HybridV1Pieces(it.sizeBytes, info["pieces"] as ByteArray) }
        val definition = TorrentV2Layout.read(
            identity, name, info["file tree"], root["piece layers"], pieceLength,
            info["files"] != null, hybridPieces, ::cleanPart
        )
        if (v1 != null) {
            TorrentV2Layout.requireHybridMatch(name, v1, info, definition.files)
        }
        return CheckedV2(definition, v1)
    }

    private fun v1Preview(root: Map<*, *>, info: Map<*, *>, identity: TorrentIdentity): TorrentMetainfoPreview {
        val name = cleanPart(info["name.utf-8"] ?: info["name"])
        val pieceLength = positive(info["piece length"])
        require(pieceLength <= 64 * 1024 * 1024L) { tr("rpc.torrent_metainfo_reader.unsupported_piece_length", "Unsupported piece length") }
        val pieces = info["pieces"] as? ByteArray ?: error(tr("rpc.torrent_metainfo_reader.missing_v1_piece_hashes",
            "Missing v1 piece hashes"))
        require(pieces.size >= 20 && pieces.size % 20 == 0) { tr("rpc.torrent_metainfo_reader.invalid_v1_piece_hashes",
            "Invalid v1 piece hashes") }

        // BEP 3 requires one layout. Both lengths may imply the same piece count
        // while disagreeing about the bytes a remote client will allocate.
        require(("length" in info) != ("files" in info)) { tr("rpc.torrent_metainfo_reader.expected_one_v1_payload_layout",
            "Expected one v1 payload layout") }
        val files = info["files"]
        val fileCount: Int
        val total: Long
        val layout = ArrayList<TorrentMetainfoFile>()
        if (files == null) {
            fileCount = 1
            total = nonnegative(info["length"])
        } else {
            val list = files as? List<*> ?: error(tr("rpc.torrent_metainfo_reader.invalid_file_list", "Invalid file list"))
            require(list.isNotEmpty() && list.size <= MAX_FILES) { tr("rpc.torrent_metainfo_reader.unsupported_torrent_file_count",
                "Unsupported torrent file count") }
            var sum = 0L
            // Repeated files or a file that is also another file's parent
            // cannot map to a unique safe backing-file layout. Refuse such
            // torrent metainfo before any remote Add, without writing bytes.
            val seenFilePaths = HashSet<List<String>>()
            val seenParentPaths = HashSet<List<String>>()
            val virtualPads = HashSet<List<String>>()
            for (item in list) {
                val row = item as? Map<*, *> ?: error(tr("rpc.torrent_metainfo_reader.invalid_file_entry", "Invalid file entry"))
                val path = (row["path.utf-8"] ?: row["path"]) as? List<*>
                    ?: error(tr("common.invalid_file_path", "Invalid file path"))
                require(path.isNotEmpty() && path.size <= 64) { tr("common.invalid_file_path_depth", "Invalid file path depth") }
                val components = path.map { cleanPart(it) }
                val length = nonnegative(row["length"])
                val attr = (row["attr"] as? ByteArray)?.toString(Charsets.UTF_8).orEmpty()
                // libtorrent repeats .pad/<length> for equal alignment gaps. These rows
                // have no physical backing. Both occurrences must be virtual and the
                // complete hybrid layout still has to prove each gap and file offset.
                val virtual = identity.v2 != null && attr == "p" && length > 0 &&
                    components == listOf(".pad", length.toString())
                require(components !in seenFilePaths || virtual && components in virtualPads) {
                    tr("rpc.torrent_metainfo_reader.duplicate_torrent_file_path", "Duplicate torrent file path")
                }
                if (virtual) virtualPads += components
                require(components !in seenParentPaths) {
                    tr("rpc.torrent_metainfo_reader.torrent_file_path_conflicts_with_a_directory",
                        "Torrent file path conflicts with a directory")
                }
                for (i in 1 until components.size) {
                    val parent = components.take(i)
                    require(parent !in seenFilePaths) {
                        tr("rpc.torrent_metainfo_reader.torrent_file_path_conflicts_with_a_directory",
                            "Torrent file path conflicts with a directory")
                    }
                    seenParentPaths += parent
                }
                seenFilePaths += components
                layout += TorrentMetainfoFile((listOf(name) + components).joinToString("/"), length,
                    padding = 'p' in attr)
                require(sum <= Long.MAX_VALUE - length) { tr("rpc.torrent_metainfo_reader.torrent_size_overflow", "Torrent size overflow") }
                sum += length
            }
            fileCount = list.size
            total = sum
        }
        // Every v1 piece has one 20-byte SHA-1 digest. A syntactically valid
        // bencoded file with a contradictory count must not be sent to a real
        // server. Divide before rounding upward so huge payloads cannot overflow.
        val expectedPieces = total / pieceLength +
            if (total % pieceLength == 0L) 0L else 1L
        require(expectedPieces == pieces.size.toLong() / 20L) {
            tr("rpc.torrent_metainfo_reader.torrent_piece_hashes_do_not_match_payload",
                "Torrent piece hashes do not match payload size and piece length")
        }
        return TorrentMetainfoPreview(name, requireNotNull(identity.v1), fileCount, total, pieceLength, trackerCount(root),
            trackerHosts(root), info["private"] == 1L, layout, browserTrackerCount = trackerCount(root, browser = true))
    }

    /**
     * Tracker presence is advisory for hosts that discard trackerless Adds.
     * Never let an untrusted tracker URL crash the confirmation screen or
     * count arbitrary text as a usable tracker.
     */
    internal class ShareAddresses(val trackers: List<String>, val seeds: List<String>)

    /** The same review for addresses that a client reports itself. Null when any of them cannot be reviewed. */
    internal fun shareAddresses(trackers: List<String>, seeds: List<String>): ShareAddresses? = try {
        val all = ShareAddresses(trackers.distinct(), seeds.distinct())
        require(all.trackers.size + all.seeds.size <= 16)
        (all.trackers + all.seeds).forEach { url -> require(plausibleTrackerUrl(url) && url.all { it.code in 33..126 }) }
        all.seeds.forEach { require(java.net.URI(it).scheme.lowercase(java.util.Locale.ROOT) in setOf("https", "http")) }
        all
    } catch (_: Exception) { null }

    /** Only explicit BEP 19 web seeds and ordinary tracker URLs. Reject partial or ambiguous lists. */
    internal fun shareAddresses(bytes: ByteArray): ShareAddresses? =
        try { shareAddresses(Reader(bytes).readRoot()) } catch (_: Exception) { null }

    private fun shareAddresses(root: Map<String, Any>): ShareAddresses? = try {
        val trackers = mutableListOf<String>()
        val seeds = mutableListOf<String>()
        fun add(value: Any?, seed: Boolean) {
            (if (seed) seeds else trackers).add((value as ByteArray).decodeToString(throwOnInvalidSequence = true))
        }
        root["announce"]?.let { add(it, false) }
        root["announce-list"]?.let { tiers ->
            (tiers as List<*>).forEach { tier -> (tier as List<*>).forEach { add(it, false) } }
        }
        require("httpseeds" !in root)
        root["url-list"]?.let { urls ->
            if (urls is List<*>) urls.forEach { add(it, true) } else add(urls, true)
        }
        requireNotNull(shareAddresses(trackers, seeds))
    } catch (_: Exception) { null }

    private fun trackerUri(value: String): java.net.URI? {
        if (value.length !in 1..2048 || value.any { it.code < 32 || it.code == 127 }) return null
        val uri = try { java.net.URI(value) } catch (_: java.net.URISyntaxException) { return null }
        return uri.takeIf { !it.isOpaque && !it.host.isNullOrBlank() }
    }

    private fun nativeTracker(uri: java.net.URI): Boolean {
        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT)
        if (scheme != "http" && scheme != "https" && scheme != "udp") return false
        if (uri.rawUserInfo != null || uri.rawFragment != null || uri.port > 65535 || uri.port == 0) return false
        return scheme != "udp" || uri.port in 1..65535
    }

    private fun browserTracker(uri: java.net.URI): Boolean =
        uri.scheme.equals("ws", ignoreCase = true) || uri.scheme.equals("wss", ignoreCase = true)

    private fun plausibleTrackerUrl(value: String): Boolean = trackerUri(value)?.let(::nativeTracker) == true

    /** Every tracker and web-seed address the document declares, or null if any entry cannot be read. */
    internal fun declaredAddresses(bytes: ByteArray): List<String>? = try {
        require(bytes.size in 1..MAX_BYTES)
        val root = Reader(bytes).readRoot()
        val addresses = ArrayList<String>()
        fun add(value: Any?) {
            when (value) {
                null -> Unit
                is List<*> -> value.forEach(::add)
                else -> addresses += (value as ByteArray).decodeToString(throwOnInvalidSequence = true)
            }
        }
        listOf("announce", "announce-list", "url-list", "httpseeds").forEach { add(root[it]) }
        addresses.filter { it.isNotEmpty() }
    } catch (_: Exception) { null }

    /** Whether the document has any tracker entry at all, usable here or not. */
    internal fun namesTracker(bytes: ByteArray): Boolean {
        val root = Reader(bytes).readRoot()
        return (root["announce"] as? ByteArray)?.isNotEmpty() == true || (root["announce-list"] as? List<*>)?.isNotEmpty() == true
    }

    private fun trackerHosts(root: Map<*, *>): List<String> {
        val hosts = LinkedHashSet<String>()
        fun add(value: Any?) {
            val text = (value as? ByteArray)?.toString(Charsets.UTF_8)?.trim() ?: return
            trackerUri(text)?.takeIf(::nativeTracker)?.host?.lowercase(java.util.Locale.ROOT)?.trimEnd('.')?.let(hosts::add)
        }
        add(root["announce"])
        (root["announce-list"] as? List<*>)?.forEach { tier -> (tier as? List<*>)?.forEach(::add) }
        return hosts.toList()
    }

    private fun trackerCount(root: Map<*, *>, browser: Boolean = false): Int {
        val urls = HashSet<String>()
        fun add(value: Any?) {
            val text = (value as? ByteArray)?.toString(Charsets.UTF_8)?.trim() ?: return
            if (if (browser) browserTrackerUrl(text) else plausibleTrackerUrl(text)) urls += text.lowercase(java.util.Locale.ROOT)
        }
        add(root["announce"])
        (root["announce-list"] as? List<*>)?.forEach { tier -> (tier as? List<*>)?.forEach(::add) }
        return urls.size
    }

    /** Only well-formed native tracker URLs count toward the ordinary tracker warning. */
    fun magnetTrackerCount(magnet: String): Int {
        val native = HashSet<String>()
        visitMagnetTrackers(magnetTrackerParameters(magnet)) { value, uri ->
            if (nativeTracker(uri)) native += value.lowercase(java.util.Locale.ROOT)
        }
        return native.size
    }

    internal data class MagnetTrackerCounts(val native: Int, val browser: Int)

    /** The Add draft already has the raw query fields. Review each tracker once, keeping its protocol distinct. */
    internal fun magnetTrackerCounts(fields: List<String>): MagnetTrackerCounts {
        val native = HashSet<String>()
        val browser = HashSet<String>()
        visitMagnetTrackers(fields.asSequence()) { value, uri ->
            when {
                nativeTracker(uri) -> native += value.lowercase(java.util.Locale.ROOT)
                browserTracker(uri) -> browser += value.lowercase(java.util.Locale.ROOT)
                else -> Unit
            }
        }
        return MagnetTrackerCounts(native.size, browser.size)
    }

    /** Routing receives hostnames only. Never retain the original tracker path or query. */
    fun magnetTrackerHosts(magnet: String): List<String> {
        val hosts = linkedSetOf<String>()
        visitMagnetTrackers(magnetTrackerParameters(magnet)) { _, uri ->
            if (nativeTracker(uri)) hosts += uri.host.lowercase(java.util.Locale.ROOT).trimEnd('.')
        }
        return hosts.toList()
    }

    private fun browserTrackerUrl(value: String): Boolean = trackerUri(value)?.let(::browserTracker) == true

    private fun magnetTrackerParameters(magnet: String): Sequence<String> =
        if (magnet.length <= 8192 && magnet.startsWith("magnet:?", ignoreCase = true))
            magnet.substring(8).splitToSequence('&') else emptySequence()

    private inline fun visitMagnetTrackers(fields: Sequence<String>, visit: (String, java.net.URI) -> Unit) {
        for (field in fields) {
            val separator = field.indexOf('=')
            if (separator != 2 || !field.regionMatches(0, "tr", 0, 2, ignoreCase = true)) continue
            val value = try {
                java.net.URLDecoder.decode(field.substring(separator + 1), "UTF-8")
            } catch (_: IllegalArgumentException) { continue }
            val uri = trackerUri(value) ?: continue
            visit(value, uri)
        }
    }

    private fun positive(value: Any?): Long {
        val number = value as? Long ?: error(tr("rpc.torrent_metainfo_reader.invalid_positive_torrent_integer",
            "Invalid positive torrent integer"))
        require(number > 0) { tr("rpc.torrent_metainfo_reader.torrent_piece_length_must_be_positive",
            "Torrent piece length must be positive") }
        return number
    }

    private fun nonnegative(value: Any?): Long {
        val number = value as? Long ?: error(tr("rpc.torrent_metainfo_reader.missing_or_invalid_file_size", "Missing or invalid file size"))
        require(number >= 0) { tr("rpc.torrent_metainfo_reader.negative_torrent_file_length", "Negative torrent file length") }
        return number
    }

    private fun cleanPart(value: Any?): String {
        val raw = value as? ByteArray ?: error(tr("rpc.torrent_metainfo_reader.missing_torrent_filename", "Missing torrent filename"))
        require(raw.size in 1..1024) { tr("rpc.torrent_metainfo_reader.invalid_torrent_filename_length", "Invalid torrent filename length") }
        val name = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(raw)).toString()
        require(name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }) {
            tr("rpc.torrent_metainfo_reader.unsafe_path_inside_torrent", "Unsafe path inside torrent")
        }
        return name
    }

    private class Reader(private val source: ByteArray, private val canonicalBinaryKeys: Boolean = false) {
        var index = 0
        var infoStart = -1
        var infoEnd = -1
        var nodes = 0
        val rootEntries = LinkedHashMap<String, IntRange>()
        fun identity(v1: Boolean, v2: Boolean): TorrentIdentity =
            TorrentIdentity.fromInfoBytes(source, infoStart, infoEnd, v1, v2)
        fun readRoot(): Map<String, Any> {
            require(source.size in 1..MAX_BYTES) { TOO_LARGE }
            val root = parse(0, true) as? Map<String, Any> ?: error(tr("rpc.torrent_metainfo_reader.torrent_root_is_not_a_dictionary",
                "Torrent root is not a dictionary"))
            require(index == source.size) { tr("rpc.torrent_metainfo_reader.extra_bytes_after_torrent_metadata",
                "Extra bytes after torrent metadata") }
            require(infoStart >= 0 && infoEnd > infoStart) { tr("rpc.torrent_metainfo_reader.missing_info_dictionary",
                "Missing info dictionary") }
            return root
        }
        private fun parse(depth: Int, root: Boolean = false): Any {
            require(++nodes <= MAX_NODES && depth <= MAX_DEPTH && index < source.size) {
                tr("rpc.torrent_metainfo_reader.torrent_bencode_nesting_or_element_limit_exceeded",
                    "Torrent bencode nesting or element limit exceeded")
            }
            return when (source[index].toInt().toChar()) {
                'i' -> {
                    index++
                    val start = index
                    while (index < source.size && source[index].toInt().toChar() != 'e') index++
                    require(index < source.size) { tr("rpc.torrent_metainfo_reader.unterminated_torrent_integer",
                        "Unterminated torrent integer") }
                    val raw = source.copyOfRange(start, index).toString(Charsets.US_ASCII)
                    require(INTEGER.matches(raw) && raw != "-0") {
                        tr("rpc.torrent_metainfo_reader.noncanonical_torrent_integer", "Noncanonical torrent integer")
                    }
                    index++
                    raw.toLongOrNull() ?: error(tr("rpc.torrent_metainfo_reader.torrent_integer_outside_long_range",
                        "Torrent integer outside Long range"))
                }
                'l' -> {
                    index++
                    val values = ArrayList<Any>()
                    while (index < source.size && source[index].toInt().toChar() != 'e') {
                        require(values.size < MAX_NODES) { tr("rpc.torrent_metainfo_reader.too_many_torrent_elements",
                            "Too many torrent elements") }
                        values += parse(depth + 1)
                    }
                    require(index < source.size) { tr("rpc.torrent_metainfo_reader.unterminated_torrent_list", "Unterminated torrent list") }
                    index++
                    values
                }
                'd' -> {
                    index++
                    val values = LinkedHashMap<String, Any>()
                    var previousKey: String? = null
                    while (index < source.size && source[index].toInt().toChar() != 'e') {
                        val entryStart = index
                        val keyBytes = readBytes()
                        val key = if (canonicalBinaryKeys) {
                            // ISO-8859-1 is a reversible byte mapping and preserves unsigned byte order.
                            keyBytes.toString(Charsets.ISO_8859_1).also {
                                require(previousKey == null || previousKey < it) { tr("rpc.torrent_metainfo_reader.noncanonical_v2_dictionary_keys",
                                    "Noncanonical v2 dictionary keys") }
                            }
                        } else keyBytes.toString(Charsets.UTF_8)
                        require(key !in values) { tr("rpc.torrent_metainfo_reader.duplicate_torrent_dictionary_key",
                            "Duplicate torrent dictionary key") }
                        previousKey = key
                        val valueStart = index
                        val value = parse(depth + 1)
                        if (root && key == "info") {
                            infoStart = valueStart
                            infoEnd = index
                        }
                        values[key] = value
                        if (root) rootEntries[key] = entryStart until index
                    }
                    require(index < source.size) { tr("rpc.torrent_metainfo_reader.unterminated_torrent_dictionary",
                        "Unterminated torrent dictionary") }
                    index++
                    values
                }
                in '0'..'9' -> readBytes()
                else -> error(tr("rpc.torrent_metainfo_reader.invalid_bencode_value", "Invalid bencode value"))
            }
        }
        private fun readBytes(): ByteArray {
            val start = index
            while (index < source.size && source[index].toInt().toChar() in '0'..'9') index++
            require(index < source.size && source[index].toInt().toChar() == ':') {
                tr("rpc.torrent_metainfo_reader.malformed_torrent_byte_string", "Malformed torrent byte string")
            }
            val text = source.copyOfRange(start, index).toString(Charsets.US_ASCII)
            require(text.isNotEmpty() && (text == "0" || !text.startsWith("0"))) {
                tr("rpc.torrent_metainfo_reader.noncanonical_byte_string_length", "Noncanonical byte-string length")
            }
            val length = text.toIntOrNull() ?: error(tr("rpc.torrent_metainfo_reader.torrent_byte_string_length_overflow",
                "Torrent byte-string length overflow"))
            index++
            require(length >= 0 && length <= source.size - index) { tr("rpc.torrent_metainfo_reader.truncated_torrent_byte_string",
                "Truncated torrent byte string") }
            val bytes = source.copyOfRange(index, index + length)
            index += length
            return bytes
        }
    }
}
