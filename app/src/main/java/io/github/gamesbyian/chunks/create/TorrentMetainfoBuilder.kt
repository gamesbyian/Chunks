package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/**
 * Builds BitTorrent v1, v2 or hybrid v1 + v2 (BEP 52) metainfo from caller-supplied file streams, without the
 * torrent engine, the network or Android (Create & Share slice 1).
 *
 * Every file is read exactly once, in order, and must deliver exactly its
 * declared size: a file that changes while being hashed fails the build rather
 * than producing metadata that no longer matches the bytes. Paths are checked
 * with the same rules [io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader]
 * applies on import. Nothing here seeds, announces or publishes anything.
 */
object TorrentMetainfoBuilder {
    const val MAX_FILES = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_FILES
    private const val MIN_PIECE = 16 * 1024
    private const val MAX_PIECE = 16 * 1024 * 1024

    class Entry(
        /** Path inside the torrent: one segment for a single-file torrent's file name. */
        val path: List<String>,
        val sizeBytes: Long,
        val open: () -> InputStream
    )

    data class Request(
        /** Torrent name: the single file's name, or the top folder of a multi-file torrent. */
        val name: String,
        val entries: List<Entry>,
        /** Tracker tiers; empty for a trackerless (DHT-only) torrent. */
        val trackerTiers: List<List<String>> = emptyList(),
        val private: Boolean = false,
        /** Zero chooses a size giving roughly 1,000 to 2,000 pieces. */
        val pieceLength: Int = 0,
        val comment: String? = null,
        /** Seconds since the epoch, or null to leave creation date out (deterministic output). */
        val creationDate: Long? = null,
        /** Opt in to virtual BEP 47 padding between payload files in v1 metainfo. */
        val alignFiles: Boolean = false,
        /**
         * O176: also describe the files as BitTorrent v2 (BEP 52 hybrid). Files are put in the
         * canonical v2 file-tree order and piece-aligned with BEP 47 padding, so the v1 and v2
         * layouts agree; v1-only clients can still use the torrent.
         */
        val hybrid: Boolean = false,
        /** Public BEP 19 mirrors for the shared metainfo only. Never included in a magnet. */
        val webSeeds: List<String> = emptyList(),
        /** Explicit public BEP 38 links. Neither is sourced from app collections or history. */
        val similarV1: List<String> = emptyList(),
        val collectionNames: List<String> = emptyList(),
        /** BEP 5 public nodes in trackerless .torrent files. Never populate from a live routing table. */
        val bootstrapNodes: List<String> = emptyList(),
        /** O223: only peers with a certificate from this issuer can exchange the payload. Part of the info hash. */
        val peerRoot: PeerCertificateRoot? = null
    ) {
        override fun toString() = "Torrent creation request"
    }

    sealed class Created(
        val torrent: ByteArray,
        val pieceLength: Int,
        val pieceCount: Int,
        val totalBytes: Long,
        /** Absent for a private torrent, whose trackers stay out of links, and for an SSL torrent, which no link can start. */
        val magnet: String?,
        val paddingBytes: Long,
        val infoHashV2: String?
    )

    /** A v1 or hybrid definition always has the complete v1 digest. */
    class Result(
        torrent: ByteArray, val infoHashV1: String, pieceLength: Int, pieceCount: Int, totalBytes: Long,
        magnet: String?, paddingBytes: Long = 0, infoHashV2: String? = null,
        internal val choices: List<MagnetFile> = emptyList(),
        internal val browserFileSha256: String? = null
    ) : Created(torrent, pieceLength, pieceCount, totalBytes, magnet, paddingBytes, infoHashV2) {
        /** Minimal public topic. No tracker parameters, source names or machine paths leave the review. */
        internal fun selectiveMagnet(selected: Set<Int>): String? {
            if (magnet == null || infoHashV2 != null || selected.isEmpty() || selected.size >= choices.size) return null
            val indices = choices.map { it.index }.filter { it in selected }
            if (indices.size != selected.size) return null
            return "magnet:?xt=urn:btih:$infoHashV1&so=" + indices.joinToString(",")
        }
    }

    class MagnetFile internal constructor(val index: Int, val path: String, val bytes: Long)

    class V2Only internal constructor(
        torrent: ByteArray, pieceLength: Int, pieceCount: Int, totalBytes: Long, magnet: String?, hash: String
    ) : Created(torrent, pieceLength, pieceCount, totalBytes, magnet, 0, hash)

    class Cancelled : Exception("Torrent creation was cancelled")

    fun autoPieceLength(totalBytes: Long): Int {
        var piece = MIN_PIECE.toLong()
        while (piece < MAX_PIECE && totalBytes / piece > 2_000) piece *= 2
        return piece.toInt()
    }

    fun build(
        request: Request,
        /** Bytes hashed so far, after each piece. */
        onProgress: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result = buildForShare(request, false, onProgress, isCancelled) as Result

    internal fun buildForShare(
        request: Request, v2Only: Boolean,
        onProgress: (Long) -> Unit = {}, isCancelled: () -> Boolean = { false }
    ): Created {
        require(!v2Only || (!request.hybrid && !request.alignFiles)) { "v2-only has no v1 layout" }
        val includeV2 = request.hybrid || v2Only
        val name = request.name
        val nameBytes = checkedSegmentBytes(name)
        val requested = request.entries
        require(requested.size in 1..MAX_FILES) { "Choose between 1 and $MAX_FILES files" }
        val encodedSegments = if (includeV2) hashMapOf(name to nameBytes) else null
        val single = requested.size == 1 && requested.single().path == listOf(name)
        val seenFiles = HashSet<List<String>>()
        val seenParents = HashSet<List<String>>()
        var total = 0L
        for (entry in requested) {
            val path = entry.path
            require(path.size in 1..64) { "Invalid file path depth" }
            for (segment in path) {
                if (encodedSegments != null) encodedSegments.getOrPut(segment) { checkedSegmentBytes(segment) }
                else checkedSegmentBytes(segment)
            }
            require(path !in seenFiles && path !in seenParents) { "Duplicate or conflicting file path: ${path.joinToString("/")}" }
            for (i in 1 until path.size) {
                val parent = path.take(i)
                require(parent !in seenFiles) { "File path conflicts with a folder: ${path.joinToString("/")}" }
                seenParents += parent
            }
            seenFiles += path
            require(entry.sizeBytes >= 0) { "Negative file size" }
            require(total <= Long.MAX_VALUE - entry.sizeBytes) { "Total size overflow" }
            total += entry.sizeBytes
        }
        require(total > 0) { "The chosen files are empty" }
        // A hybrid's v1 file list follows the v2 tree's unsigned UTF-8 key order.
        val entries = if (encodedSegments == null) requested else requested.sortedWith { a, b ->
            comparePaths(a.path, b.path, encodedSegments)
        }
        val mirrors = request.webSeeds.toList()
        require(!request.private || mirrors.isEmpty()) { "Remove web seeds before creating a private torrent" }
        require(mirrors.size <= 20 && mirrors.distinct().size == mirrors.size) {
            "Enter up to 20 distinct web seeds"
        }
        mirrors.forEach { validateMirror(it, single) }
        // A web server hands the files to anyone, so it would defeat the certificate.
        require(request.peerRoot == null || mirrors.isEmpty()) { "Remove web seeds from a torrent that needs peer certificates" }
        val similar = request.similarV1.map { it.lowercase(Locale.ROOT) }
        val collections = request.collectionNames.toList()
        require(!request.private || (similar.isEmpty() && collections.isEmpty())) {
            "Remove public torrent links and collection names before creating a private torrent"
        }
        require(similar.size <= 20 && similar.distinct().size == similar.size &&
            similar.all { it.matches(Regex("[0-9a-f]{40}")) && it.any { c -> c != '0' } }) {
            "Enter up to 20 distinct full 40-digit hexadecimal v1 info hashes"
        }
        require(collections.size <= 20 && collections.distinct().size == collections.size &&
            collections.all { text -> text.isNotBlank() && text == text.trim() &&
                text.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
                text.encodeToByteArray().size <= 128 && text.encodeToByteArray().decodeToString() == text }) {
            "Enter up to 20 distinct collection names, each up to 128 UTF-8 bytes"
        }
        val trackers = request.trackerTiers.map { tier -> tier.map(::tracker) }.filter { it.isNotEmpty() }
        val addresses = request.bootstrapNodes.toList()
        require(addresses.isEmpty() || (!request.private && trackers.isEmpty())) {
            "DHT bootstrap nodes require a public trackerless torrent"
        }
        require(addresses.size <= 8 && addresses.distinct().size == addresses.size) {
            "Use at most eight distinct DHT bootstrap nodes"
        }
        val nodes = addresses.map(::bootstrapNode)
        val pieceLength = if (request.pieceLength == 0) autoPieceLength(total) else request.pieceLength
        require(pieceLength in MIN_PIECE..MAX_PIECE && pieceLength and (pieceLength - 1) == 0) {
            "Piece size must be a power of two between 16 KiB and 16 MiB"
        }

        val padding = IntArray(entries.size)
        if ((request.alignFiles || request.hybrid) && entries.size > 1) {
            require(entries.none { it.path.first().equals(".pad", ignoreCase = true) }) {
                "Rename the top-level .pad entry before aligning files"
            }
            val lastPayload = entries.indexOfLast { it.sizeBytes > 0 }
            for (index in 0 until lastPayload) {
                val remainder = (entries[index].sizeBytes % pieceLength).toInt()
                if (remainder != 0) padding[index] = pieceLength - remainder
            }
        }
        require(entries.size + padding.count { it > 0 } <= MAX_FILES) { "File alignment exceeds the metainfo file limit" }
        val paddingBytes = padding.sumOf { it.toLong() }
        require(total <= Long.MAX_VALUE - paddingBytes) { "Aligned torrent size overflow" }
        val v2 = if (includeV2) entries.map { V2FileHasher(pieceLength) } else null
        // Compare the same source bytes with browser peers without reopening the document.
        val browserDigest = if (!request.private && request.peerRoot == null && !includeV2 && entries.size == 1 && total in 1L..67_108_864L)
            MessageDigest.getInstance("SHA-256") else null
        val pieces = hashPieces(entries, padding, pieceLength, total, onProgress, isCancelled, v2, v2Only, browserDigest)
        // Identical files share one binary key. ByteArray equality alone compares references.
        val layers = java.util.TreeMap<ByteArray, ByteArray>(Bencode::compareBytes)
        val fileTree = linkedMapOf<String, Any>()
        if (v2 != null) entries.forEachIndexed { index, entry ->
            val leaf = linkedMapOf<String, Any>("length" to entry.sizeBytes)
            v2[index].finish(entry.sizeBytes)?.let { (root, layer) ->
                leaf["pieces root"] = root
                if (layer != null) layers[root] = layer
            }
            var directory = fileTree
            val path = if (single) listOf(name) else entry.path
            for (segment in path.dropLast(1)) {
                @Suppress("UNCHECKED_CAST")
                directory = directory.getOrPut(segment) { linkedMapOf<String, Any>() } as LinkedHashMap<String, Any>
            }
            directory[path.last()] = mapOf("" to leaf)
        }
        val info = linkedMapOf<String, Any>()
        val choices = mutableListOf<MagnetFile>()
        if (!v2Only && single) info["length"] = total
        else if (!v2Only) info["files"] = buildList<Map<String, Any>> {
            entries.forEachIndexed { index, entry ->
                // The wire index includes all preceding BEP 47 padding and zero-length files.
                if (!request.private && !includeV2 && entries.size <= 256 && entry.sizeBytes > 0L)
                    choices += MagnetFile(size, entry.path.joinToString("/"), entry.sizeBytes)
                add(mapOf("length" to entry.sizeBytes, "path" to entry.path))
                val padBytes = padding[index]
                if (padBytes > 0) add(mapOf("length" to padBytes, "path" to listOf(".pad", "${index + 1}-$padBytes"),
                    "attr" to "p"))
            }
        }
        if (v2 != null) {
            info["file tree"] = fileTree
            info["meta version"] = 2L
        }
        info["name"] = name
        info["piece length"] = pieceLength.toLong()
        if (!v2Only) info["pieces"] = pieces
        if (request.private) info["private"] = 1L
        request.peerRoot?.let { info["ssl-cert"] = it.pem }
        if (similar.isNotEmpty()) info["similar"] = similar.map { hex ->
            ByteArray(20) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
        if (collections.isNotEmpty()) info["collections"] = collections
        val infoBytes = Bencode.encode(info)

        val root = linkedMapOf<String, Any>()
        if (trackers.isNotEmpty()) {
            root["announce"] = trackers[0][0]
            if (trackers.size > 1 || trackers[0].size > 1) root["announce-list"] = trackers
        }
        if (nodes.isNotEmpty()) root["nodes"] = nodes
        if (mirrors.isNotEmpty()) root["url-list"] = mirrors
        request.comment?.trim()?.takeIf { it.isNotEmpty() }?.let {
            require(it.length <= 1024 && it.none { c -> c.code < 32 && c != '\n' }) { "Invalid comment" }
            root["comment"] = it
        }
        root["created by"] = "Chunks"
        request.creationDate?.let { require(it > 0) { "Invalid creation date" }; root["creation date"] = it }
        root["info"] = Bencode.Raw(infoBytes)
        // BEP 52: always present for v2 metainfo, empty when no file is longer than a piece.
        if (v2 != null) root["piece layers"] = layers
        val torrent = Bencode.encode(root)
        val identity = TorrentIdentity.fromInfoBytes(infoBytes, 0, infoBytes.size, !v2Only, includeV2)
        val magnet = if (request.private || request.peerRoot != null) null else buildString {
            append("magnet:?")
            identity.v1?.let { append("xt=urn:btih:").append(it) }
            identity.v2?.let {
                if (identity.v1 != null) append('&')
                append("xt=urn:btmh:1220").append(it)
            }
            append("&dn=").append(encode(name))
            append("&xl=").append(total + paddingBytes)
            for (url in trackers.flatten().distinct()) append("&tr=").append(encode(url))
        }
        if (v2Only) {
            val count = entries.sumOf { if (it.sizeBytes == 0L) 0L else 1L + (it.sizeBytes - 1) / pieceLength }
            return V2Only(torrent, pieceLength, Math.toIntExact(count), total, magnet, requireNotNull(identity.v2))
        }
        return Result(torrent, requireNotNull(identity.v1), pieceLength, pieces.size / 20, total, magnet,
            paddingBytes, identity.v2, choices,
            browserDigest?.digest()?.joinToString("") { "%02x".format(it.toInt() and 255) })
    }

    private fun hashPieces(
        entries: List<Entry>, padding: IntArray, pieceLength: Int, total: Long,
        onProgress: (Long) -> Unit, isCancelled: () -> Boolean, v2: List<V2FileHasher>?, v2Only: Boolean,
        browserDigest: MessageDigest?
    ): ByteArray {
        val digests = ByteArrayOutputStream()
        val sha1 = if (v2Only) null else MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(64 * 1024)
        val zeros by lazy { ByteArray(buffer.size) }
        var inPiece = 0
        var hashed = 0L
        for ((index, entry) in entries.withIndex()) {
            var remaining = entry.sizeBytes
            entry.open().use { input ->
                while (remaining > 0) {
                    if (isCancelled()) throw Cancelled()
                    val want = minOf(buffer.size.toLong(), remaining, (pieceLength - inPiece).toLong()).toInt()
                    val read = input.read(buffer, 0, want)
                    check(read > 0) { "${entry.path.joinToString("/")} is shorter than expected; it may have changed" }
                    sha1?.update(buffer, 0, read)
                    browserDigest?.update(buffer, 0, read)
                    v2?.get(index)?.update(buffer, read)
                    inPiece += read; remaining -= read; hashed += read
                    if (inPiece == pieceLength) {
                        sha1?.let { digests.write(it.digest()) }
                        inPiece = 0
                        onProgress(hashed)
                    }
                }
                check(input.read() == -1) { "${entry.path.joinToString("/")} is longer than expected; it may have changed" }
            }
            if (v2Only) {
                if (inPiece > 0) onProgress(hashed)
                inPiece = 0
                continue
            }
            var virtual = padding[index]
            if (virtual > 0) {
                check(virtual == pieceLength - inPiece)
                while (virtual > 0) {
                    if (isCancelled()) throw Cancelled()
                    val count = minOf(virtual, zeros.size)
                    requireNotNull(sha1).update(zeros, 0, count)
                    virtual -= count
                }
                digests.write(requireNotNull(sha1).digest())
                inPiece = 0
                onProgress(hashed)
            }
        }
        if (inPiece > 0) { digests.write(requireNotNull(sha1).digest()); onProgress(hashed) }
        check(hashed == total)
        return digests.toByteArray()
    }

    private fun comparePaths(a: List<String>, b: List<String>, encoded: Map<String, ByteArray>): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = Bencode.compareBytes(encoded.getValue(a[i]), encoded.getValue(b[i]))
            if (d != 0) return d
        }
        return a.size - b.size
    }

    /**
     * BEP 52 Merkle hashing of one file, streamed: SHA-256 leaves of 16 KiB blocks (the last
     * block hashed as it is), one piece-layer hash per piece over its leaves padded with zero
     * hashes, and the pieces root over the piece layer padded with zero-subtree hashes. A file
     * no longer than a piece has its root over its own leaves and no piece-layer entry.
     */
    internal class V2FileHasher(private val pieceLength: Int) {
        private val sha = MessageDigest.getInstance("SHA-256")
        private val blocksPerPiece = pieceLength / BLOCK
        private var inBlock = 0
        private var length = 0L
        private val leaves = ArrayList<ByteArray>()
        private val pieceHashes = ArrayList<ByteArray>()

        fun update(buffer: ByteArray, count: Int) {
            var offset = 0
            while (offset < count) {
                val take = minOf(count - offset, BLOCK - inBlock)
                sha.update(buffer, offset, take)
                inBlock += take; offset += take; length += take
                if (inBlock == BLOCK) endBlock()
            }
        }

        private fun endBlock() {
            leaves += sha.digest()
            inBlock = 0
            if (leaves.size == blocksPerPiece) { pieceHashes += merkle(leaves, blocksPerPiece, ZERO); leaves.clear() }
        }

        /** The pieces root and (for a file longer than a piece) its piece layer; null for an empty file. */
        fun finish(expectedLength: Long): Pair<ByteArray, ByteArray?>? {
            check(expectedLength == length) { "v2 hashing saw a different file length" }
            if (inBlock > 0) endBlock()
            if (length == 0L) return null
            if (length <= pieceLength) {
                val only = pieceHashes.singleOrNull() ?: merkle(leaves, powerOfTwo(leaves.size), ZERO)
                return only to null
            }
            if (leaves.isNotEmpty()) { pieceHashes += merkle(leaves, blocksPerPiece, ZERO); leaves.clear() }
            val pad = merkle(emptyList(), blocksPerPiece, ZERO)
            val layer = ByteArrayOutputStream(pieceHashes.size * 32).also { out -> pieceHashes.forEach(out::write) }
            return merkle(pieceHashes, powerOfTwo(pieceHashes.size), pad) to layer.toByteArray()
        }

        private companion object {
            const val BLOCK = 16 * 1024
            val ZERO = ByteArray(32)
            fun powerOfTwo(n: Int): Int { var p = 1; while (p < n) p *= 2; return p }
            fun merkle(nodes: List<ByteArray>, width: Int, pad: ByteArray): ByteArray {
                var level = List(width) { nodes.getOrElse(it) { pad } }
                val sha = MessageDigest.getInstance("SHA-256")
                while (level.size > 1) level = level.chunked(2) { (l, r) -> sha.update(l); sha.update(r); sha.digest() }
                return level.single()
            }
        }
    }

    private fun checkedSegmentBytes(value: String): ByteArray {
        require(value.length in 1..1024) { "Unsafe or empty name: $value" }
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 1024 &&
            value != "." && value != ".." &&
            value.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }) {
            "Unsafe or empty name: $value"
        }
        return bytes
    }

    // Publishing credentials or local addresses to everyone who gets the torrent
    // cannot be undone. This offline syntax check never resolves or probes a host.
    internal fun validateMirror(value: String, single: Boolean) {
        val problem = "Use a public HTTPS web seed without login, query, fragment or custom port"
        require(value.length in 1..2048 && value.all { it.code in 33..126 }) { problem }
        val uri = try { URI(value) } catch (_: Exception) { throw IllegalArgumentException(problem) }
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        require(uri.scheme == "https" && uri.rawAuthority == uri.host &&
            uri.rawQuery == null && uri.rawFragment == null &&
            '.' in host && host.substringAfterLast('.').matches(Regex("[a-z]{2,63}")) &&
            host.substringAfterLast('.') !in setOf("localhost", "local", "internal", "lan", "home", "arpa") &&
            uri.rawPath.startsWith("/") && uri.normalize() == uri &&
            uri.path.split('/').none { it == "." || it == ".." } &&
            uri.path.none { it.isISOControl() || it == '\\' }) { problem }
        require(single || value.endsWith('/')) { "Folder web seeds need a base address ending in /" }
    }

    /** Tracker URLs only; a URL with embedded credentials is refused, never silently kept. */
    /** Numeric input only. Never resolve a name, import a local address or contact a node here. */
    internal fun bootstrapNode(value: String): List<Any> {
        val error = "Use a public numeric IPv4 address and UDP port 1024–65535, one per line"
        require(value.length in 12..21) { error }
        val host = value.substringBefore(':')
        fun decimal(text: String, range: IntRange): Int {
            val number = text.toIntOrNull()
            require(number != null && number in range && number.toString() == text) { error }
            return number
        }
        val port = decimal(value.substringAfter(':', ""), 1024..65535)
        val parts = host.split('.').map { decimal(it, 0..255) }
        require(parts.size == 4) { error }
        val (a, b, c) = parts
        require(a in 1..223 && a !in setOf(10, 127) &&
            !(a == 100 && b in 64..127) && !(a == 169 && b == 254) &&
            !(a == 172 && b in 16..31) && !(a == 192 && (b == 168 ||
                b == 0 && c in setOf(0, 2) || b == 88 && c == 99)) &&
            !(a == 198 && (b in 18..19 || b == 51 && c == 100)) &&
            !(a == 203 && b == 0 && c == 113)) { error }
        return listOf(host, port.toLong())
    }

    private fun tracker(value: String): String {
        val url = value.trim()
        val uri = try { URI(url) } catch (_: Exception) { throw IllegalArgumentException("Invalid tracker URL") }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        require(url.length <= 2048 && (scheme == "http" || scheme == "https" || scheme == "udp") &&
            !uri.isOpaque && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null &&
            (scheme != "udp" || uri.port in 1..65535)) { "Invalid tracker URL" }
        return url
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}

/** Minimal canonical bencode writer: dictionary keys sorted by raw bytes. */
internal object Bencode {
    /** Already-encoded bencode, inserted verbatim (the info dictionary). */
    class Raw(val bytes: ByteArray)

    fun encode(value: Any): ByteArray = ByteArrayOutputStream().also { write(it, value) }.toByteArray()

    private fun write(out: ByteArrayOutputStream, value: Any) {
        when (value) {
            is Raw -> out.write(value.bytes)
            is Long -> out.write("i${value}e".toByteArray())
            is Int -> out.write("i${value}e".toByteArray())
            is String -> bytes(out, value.toByteArray(Charsets.UTF_8))
            is ByteArray -> bytes(out, value)
            is List<*> -> { out.write('l'.code); value.forEach { write(out, requireNotNull(it)) }; out.write('e'.code) }
            is Map<*, *> -> {
                out.write('d'.code)
                value.entries.map { entry ->
                    val key = entry.key
                    (if (key is ByteArray) key else (key as String).toByteArray(Charsets.UTF_8)) to requireNotNull(entry.value)
                }
                    .sortedWith { a, b -> compareBytes(a.first, b.first) }
                    .forEach { (key, item) -> bytes(out, key); write(out, item) }
                out.write('e'.code)
            }
            else -> error("Cannot bencode ${value::class}")
        }
    }

    private fun bytes(out: ByteArrayOutputStream, value: ByteArray) {
        out.write("${value.size}:".toByteArray()); out.write(value)
    }

    fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 255) - (b[i].toInt() and 255)
            if (d != 0) return d
        }
        return a.size - b.size
    }
}
