package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.model.TransferDisplayNames
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * Strict v1 inventory and v2 settings manifests on the unchanged v1 archive transport.
 *
 * The archive checksum proves transport integrity only. This parser separately
 * rejects duplicate JSON keys, unknown fields, unsupported formats and lying
 * infohash/file labels, BEFORE the importer considers an Add mutation.
 *
 * Schema 3 separates BEP 52 inventory from definition-bearing records.
 * Schema 6 stores complete Local BEP 52 priority vectors in payload order.
 * Schema 5 adds optional aliases only for verified definitions.
 * Schema 4 can retain original BEP 52 definitions for manual extraction or a separately authorized stopped restore.
 * Imported inventory never grants Add, settings or journal authority.
 */
internal object SnapshotManifestV1 {
    private val v1Hash = Regex("[0-9a-f]{40}")
    private const val MAX_ITEMS = 512
    private const val MAX_MANIFEST_BYTES = 512 * 1024
    private const val MAX_NAME = 1024
    private const val MAX_DIRECTORY_HINT = 4096
    private const val MAX_MAGNET = 8192

    enum class Source(val wire: String) {
        LOCAL("local"), RTORRENT("rtorrent"), ARIA2("aria2"), BIGLYBT("biglybt"), QBITTORRENT("qbittorrent"),
        TRANSMISSION("transmission"), DELUGE("deluge"), BIGLYBT_MAGNET("biglybt-magnet");

        val publicMagnetOnly get() = this == TRANSMISSION || this == DELUGE || this == BIGLYBT_MAGNET

        val inventoryOnly get() = this == ARIA2 || this == BIGLYBT

        /** These can record names and proven v1 hashes of many transfers. */
        val listsInventory get() = this == TRANSMISSION || this == DELUGE || inventoryOnly
    }

    enum class Recovery(val wire: String) {
        METAINFO("complete-metainfo"),
        MAGNET("magnet-fallback"),
        INVENTORY("inventory-only"),
        FAILED("failed")
    }

    data class Settings(
        val displayAlias: String? = null,
        /** Full selection in original metainfo order, excluding padding. */
        val filePriorities: List<SnapshotFilePriorities.Level>? = null
    )

    data class Item(
        val infoHashV1: String,
        val originalName: String,
        val recovery: Recovery,
        val magnet: String? = null,
        /** Historical, untrusted display hint. Never submit as a destination. */
        val sourceDirectoryHint: String? = null,
        val settings: Settings? = null
    )

    data class Bep52Inventory(
        val identity: TorrentIdentity,
        val originalName: String,
        val sourceDirectoryHint: String? = null,
        val hasDefinition: Boolean = false,
        val displayAlias: String? = null,
        val filePriorities: List<SnapshotFilePriorities.Level>? = null
    )

    data class Manifest(
        val producer: String,
        val createdAtUtc: String,
        val source: Source,
        val items: List<Item>,
        val bep52: List<Bep52Inventory> = emptyList()
    ) {
        val size get() = items.size + bep52.size
    }

    data class Verified(
        val manifest: Manifest,
        val metainfoByHash: Map<String, ByteArray>,
        /** May include tracker context or a private user-entered label. */
        val requiresSensitiveExportWarning: Boolean,
        private val originalMetainfoDigests: Map<String, String>,
        val fileMappings: Map<String, List<SnapshotFilePriorities.Mapping>>
    ) {
        fun verifiedMetainfo(hash: String): ByteArray? = metainfoByHash[hash]?.copyOf()?.also { bytes ->
            require(SnapshotArchiveV1.digest(bytes) == originalMetainfoDigests[hash]) {
                "Original torrent bytes changed after verifying the snapshot"
            }
        }

        val restorableCount: Int get() = manifest.items.count {
            it.recovery == Recovery.METAINFO || it.recovery == Recovery.MAGNET
        }
        fun originalDefinition(row: Bep52Inventory): ByteArray = checkedDefinition(row).second

        fun checkedDefinition(row: Bep52Inventory): Pair<LocalMetainfoPreview, ByteArray> {
            require(row.hasDefinition && manifest.bep52.singleOrNull { it.identity == row.identity } == row)
            val bytes = requireNotNull(verifiedMetainfo(requireNotNull(row.identity.v2)))
            return verifyDefinition(row, bytes) to bytes
        }

        val inventoryOnlyCount: Int get() = manifest.bep52.count { !it.hasDefinition } + manifest.items.count {
            it.recovery == Recovery.INVENTORY || it.recovery == Recovery.FAILED
        }
    }

    /** Export-side entry point. No filesystem or network writes. */
    fun encode(manifest: Manifest, metainfoByHash: Map<String, ByteArray>): ByteArray =
        SnapshotArchiveV1.encode(verifiedManifestJson(manifest, metainfoByHash), metainfoByHash)

    /** Check schema, exact definitions and manifest size before an export preview. */
    internal fun verifyExport(manifest: Manifest, metainfoByHash: Map<String, ByteArray>) {
        verifiedManifestJson(manifest, metainfoByHash)
    }

    internal fun archiveFingerprint(manifest: Manifest, metainfoByHash: Map<String, ByteArray>): String =
        SnapshotArchiveV1.encodedFingerprint(verifiedManifestJson(manifest, metainfoByHash), metainfoByHash)

    private fun verifiedManifestJson(manifest: Manifest, metainfoByHash: Map<String, ByteArray>): ByteArray {
        verify(manifest, metainfoByHash)
        return manifestJson(manifest).also { require(it.size <= MAX_MANIFEST_BYTES) { "Snapshot manifest too large" } }
    }

    /**
     * The stopped-Add journal identifies the original definitions. Advisory
     * settings cannot unlock a second Add, and existing v1 keys stay valid.
     */
    fun definitionArchiveFingerprint(source: Verified): String {
        val manifest = source.manifest
        val projection = manifest.copy(bep52 = emptyList(), items = manifest.items.map { it.copy(settings = null) })
        return archiveFingerprint(projection, source.metainfoByHash.filterKeys(v1Hash::matches))
    }

    internal fun remainingManifestBytes(manifest: Manifest): Int =
        MAX_MANIFEST_BYTES - manifestJson(manifest).size

    internal fun encodeSettings(settings: Settings): String {
        val fields = listOfNotNull(
            settings.displayAlias?.let { "\"displayAlias\":" + quote(it) },
            settings.filePriorities?.let { levels ->
                "\"filePriorities\":" + quote(levels.joinToString("") { it.wire.toString() })
            }
        )
        return ",\"settings\":{" + fields.joinToString(",") + "}"
    }

    private fun manifestJson(manifest: Manifest): ByteArray {
        val itemsJson = manifest.items.sortedBy { it.infoHashV1 }.joinToString(",") { item ->
            buildString {
                append("{\"infoHashV1\":").append(quote(item.infoHashV1))
                append(",\"originalName\":").append(quote(item.originalName))
                append(",\"recovery\":").append(quote(item.recovery.wire))
                item.magnet?.let { append(",\"magnet\":").append(quote(it)) }
                item.sourceDirectoryHint?.let {
                    append(",\"sourceDirectoryHint\":").append(quote(it))
                }
                item.settings?.let { append(encodeSettings(it)) }
                append('}')
            }
        }
        val inventory = manifest.bep52.sortedBy { it.identity.encode() }.joinToString(",") { row ->
            buildString {
                append("{\"identity\":").append(quote(row.identity.encode()))
                append(",\"originalName\":").append(quote(row.originalName))
                if (row.hasDefinition) append(",\"definition\":\"complete-metainfo\"")
                row.filePriorities?.let { levels ->
                    append(",\"filePriorities\":").append(quote(levels.joinToString("") { it.wire.toString() }))
                }
                row.displayAlias?.let { append(",\"displayAlias\":").append(quote(it)) }
                row.sourceDirectoryHint?.let { append(",\"sourceDirectoryHint\":").append(quote(it)) }
                append('}')
            }
        }
        val version = when {
            manifest.bep52.any { it.filePriorities != null } -> 6
            manifest.bep52.any { it.displayAlias != null } -> 5
            manifest.bep52.any { it.hasDefinition } -> 4
            manifest.bep52.isNotEmpty() -> 3
            manifest.items.any { it.settings != null } -> 2
            else -> 1
        }
        val extension = if (version >= 3) ",\"bep52\":[" + inventory + "]" else ""
        val json = "{\"schemaVersion\":$version,\"producer\":" + quote(manifest.producer) +
            ",\"createdAtUtc\":" + quote(manifest.createdAtUtc) +
            ",\"source\":" + quote(manifest.source.wire) +
            ",\"items\":[" + itemsJson + "]" + extension + "}"
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        return bytes
    }

    /** Import-side trust boundary. Call this, not raw transport decode, before preview. */
    fun decode(archive: ByteArray): Verified = verifyContents(SnapshotArchiveV1.decode(archive))

    fun decode(archive: InputStream, checkActive: () -> Unit): Verified =
        verifyContents(SnapshotArchiveV1.decode(archive, checkActive))

    private fun verifyContents(contents: SnapshotArchiveV1.Contents): Verified {
        val json = strictUtf8(contents.manifestJson)
        val reader = Json(json)
        val root = reader.parse() as? Map<*, *>
            ?: throw IllegalArgumentException("Snapshot manifest must be an object")
        val version = root["schemaVersion"] as? Long ?: throw IllegalArgumentException("Missing schema version")
        val common = setOf("schemaVersion", "producer", "createdAtUtc", "source", "items")
        fields(root, if (version in 3L..6L) common + "bep52" else common)
        require(version in 1L..6L) { "Unsupported snapshot schema version" }
        require(version != 1L || reader.nodes <= 4096) { "Snapshot JSON size limit" }
        val source = Source.entries.singleOrNull { it.wire == root["source"] }
            ?: throw IllegalArgumentException("Unsupported snapshot source kind")
        require(!source.inventoryOnly || version == 1L) { "Unsupported client inventory schema" }
        require(!source.publicMagnetOnly || version <= 2L) { "Unsupported magnet snapshot schema" }
        require(source != Source.QBITTORRENT || version <= 2L || version in 4L..6L) { "Unsupported qBittorrent schema" }
        val entries = root["items"] as? List<*>
            ?: throw IllegalArgumentException("Missing snapshot items")
        require(entries.size <= MAX_ITEMS) { "Too many snapshot items" }
        val items = entries.map { entry ->
            val obj = entry as? Map<*, *>
                ?: throw IllegalArgumentException("Invalid snapshot item")
            val itemFields = setOf("infoHashV1", "originalName", "recovery",
                "magnet", "sourceDirectoryHint")
            fields(obj, if (version != 1L) itemFields + "settings" else itemFields)
            val recovery = Recovery.entries.singleOrNull { it.wire == obj["recovery"] }
                ?: throw IllegalArgumentException("Unknown snapshot recovery category")
            Item(
                string(obj, "infoHashV1"),
                string(obj, "originalName"),
                recovery,
                optionalString(obj, "magnet"),
                optionalString(obj, "sourceDirectoryHint"),
                if ("settings" in obj) readSettings(obj["settings"]) else null
            )
        }
        if (source.publicMagnetOnly && version == 2L) require(items.singleOrNull()?.settings?.displayAlias != null)
        val inventory = if (version < 3L) emptyList() else {
            val rows = root["bep52"] as? List<*> ?: throw IllegalArgumentException("Invalid BEP 52 inventory")
            require(rows.isNotEmpty() && rows.size + items.size <= MAX_ITEMS)
            rows.map { value ->
                val row = value as? Map<*, *> ?: throw IllegalArgumentException("Invalid BEP 52 inventory")
                require(row.keys.all {
                    it in setOf("identity", "originalName", "sourceDirectoryHint") ||
                        version >= 4L && it == "definition" ||
                        version >= 5L && it == "displayAlias" || version == 6L && it == "filePriorities"
                })
                if ("definition" in row) require(row["definition"] == Recovery.METAINFO.wire)
                Bep52Inventory(requireNotNull(TorrentIdentity.decode(string(row, "identity"))),
                    string(row, "originalName"), optionalString(row, "sourceDirectoryHint"), "definition" in row,
                    optionalString(row, "displayAlias"), readPriorities(row))
            }
        }
        val manifest = Manifest(string(root, "producer"), string(root, "createdAtUtc"), source, items, inventory)
        require(version != 2L || items.any { it.settings != null }) { "Missing v2 snapshot settings" }
        require(version != 4L || inventory.any { it.hasDefinition }) { "Missing BEP 52 definition" }
        require(version != 5L || inventory.any { it.displayAlias != null }) { "Missing BEP 52 alias" }
        require(version != 6L || inventory.any { it.filePriorities != null }) { "Missing BEP 52 file priorities" }
        val originals = contents.metainfoByHash
        val mappings = verify(manifest, originals)
        return Verified(manifest, originals,
            source.inventoryOnly || originals.isNotEmpty() || manifest.items.any {
                it.recovery == Recovery.MAGNET || it.settings?.displayAlias != null
            },
            contents.metainfoDigests, mappings)
    }

    private fun readSettings(value: Any?): Settings {
        val fields = value as? Map<*, *>
            ?: throw IllegalArgumentException("Invalid snapshot settings")
        require(fields.keys.all { it == "displayAlias" || it == "filePriorities" }) {
            "Unknown snapshot setting"
        }
        return Settings(optionalString(fields, "displayAlias"), readPriorities(fields))
    }

    private fun readPriorities(fields: Map<*, *>) =
        optionalString(fields, "filePriorities")?.let { codes ->
            require(codes.length in 1..SnapshotFilePriorities.MAX_FILES) {
                "Invalid snapshot file priority count"
            }
            codes.map { code ->
                SnapshotFilePriorities.Level.entries.singleOrNull { it.wire == code }
                    ?: throw IllegalArgumentException("Unknown snapshot file priority")
            }
        }

    internal fun validateAlias(alias: String): String {
        safeText(alias, TransferDisplayNames.MAX_ALIAS_LENGTH, "display alias")
        require(TransferDisplayNames.validateAlias(alias) == alias) { "Noncanonical display alias" }
        return alias
    }

    private fun verifyDefinition(row: Bep52Inventory, bytes: ByteArray): LocalMetainfoPreview {
        val preview = try { TorrentMetainfoReader.reviewLocalFile(bytes) }
        catch (failure: Exception) { throw IllegalArgumentException("Invalid BEP 52 definition", failure) }
        require(preview.identity == row.identity && preview.name == row.originalName) {
            "Snapshot BEP 52 identity or original name mismatch"
        }
        return preview
    }

    private fun verify(
        manifest: Manifest, metainfo: Map<String, ByteArray>
    ): Map<String, List<SnapshotFilePriorities.Mapping>> {
        val listed = manifest.source.listsInventory && manifest.items.none { it.recovery == Recovery.MAGNET }
        if (manifest.source.inventoryOnly || listed) {
            require(metainfo.isEmpty() && manifest.bep52.isEmpty() &&
                manifest.items.isNotEmpty() &&
                manifest.items.all { it.infoHashV1 != "0".repeat(40) &&
                    it.recovery == Recovery.INVENTORY && it.settings == null &&
                    it.magnet == null && it.sourceDirectoryHint == null }) {
                "This client supports only names and verified v1 inventory identifiers"
            }
        }
        if (manifest.source.publicMagnetOnly && !listed) {
            val item = requireNotNull(manifest.items.singleOrNull())
            require(manifest.bep52.isEmpty() && metainfo.isEmpty() && item.recovery == Recovery.MAGNET &&
                item.infoHashV1 != "0".repeat(40) && item.settings?.filePriorities == null && item.sourceDirectoryHint == null &&
                usablePublicTrackerMagnet(requireNotNull(item.magnet)))
        }
        if (manifest.source == Source.QBITTORRENT) {
            val identifiers = mutableSetOf<String>()
            if (manifest.bep52.isNotEmpty()) require(manifest.items.isEmpty() && manifest.bep52.all {
                it.hasDefinition && it.sourceDirectoryHint == null &&
                    it.filePriorities?.let { levels -> levels.size < 2 || SnapshotFilePriorities.Level.LOW in levels ||
                        levels.all { level -> level == SnapshotFilePriorities.Level.SKIP } } != true &&
                    identifiers.add(requireNotNull(it.identity.v2).take(40)) &&
                    it.identity.v1?.let(identifiers::add) != false
            }) { "Expected distinct verified qBittorrent definitions" }
            require(manifest.items.all {
                (it.settings == null || it.recovery == Recovery.METAINFO) && it.magnet == null && it.sourceDirectoryHint == null &&
                    (it.recovery == Recovery.INVENTORY || it.recovery == Recovery.METAINFO)
            }) { "This client snapshot supports only v1 inventory, verified definitions and their settings" }
        }
        require(manifest.producer == "chunks-android") { "Unknown snapshot producer" }
        require(manifest.createdAtUtc.length in 20..40 &&
            manifest.createdAtUtc.endsWith('Z') &&
            runCatching { Instant.parse(manifest.createdAtUtc) }.isSuccess) {
            "Invalid UTC creation timestamp"
        }
        require(manifest.size <= MAX_ITEMS) { "Too many snapshot entries" }
        val seen = HashSet<String>()
        val digests = HashSet<String>()
        for (row in manifest.bep52) {
            require(manifest.source in setOf(Source.LOCAL, Source.QBITTORRENT) && digests.add(requireNotNull(row.identity.v2)) &&
                seen.add(row.identity.legacyLocator())) { "Ambiguous BEP 52 inventory" }
            safeText(row.originalName, MAX_NAME, "original torrent name")
            require(row.originalName != "." && row.originalName != "..")
            require(row.hasDefinition || row.filePriorities == null)
            row.displayAlias?.let {
                require(row.hasDefinition && validateAlias(it) != row.originalName) { "Invalid BEP 52 alias" }
            }
            row.sourceDirectoryHint?.let { safeText(it, MAX_DIRECTORY_HINT, "historical destination hint") }
        }
        val required = HashSet<String>()
        val itemsByHash = manifest.items.associateBy { it.infoHashV1 }
        var priorityCount = 0
        for (item in manifest.items) {
            require(v1Hash.matches(item.infoHashV1) && seen.add(item.infoHashV1)) {
                "Missing, noncanonical or duplicate snapshot infohash"
            }
            safeText(item.originalName, MAX_NAME, "original torrent name")
            require(item.originalName != "." && item.originalName != "..") {
                "Unsafe original torrent name"
            }
            item.sourceDirectoryHint?.let {
                safeText(it, MAX_DIRECTORY_HINT, "historical destination hint")
            }
            item.settings?.let { settings ->
                require(settings.displayAlias != null || settings.filePriorities != null) {
                    "Empty snapshot settings"
                }
                settings.displayAlias?.let(::validateAlias)
                settings.filePriorities?.let { priorities ->
                    require(item.recovery == Recovery.METAINFO &&
                        priorities.size in 1..SnapshotFilePriorities.MAX_FILES) {
                        "File priorities require a bounded verified metainfo layout"
                    }
                    require(manifest.source !in setOf(Source.RTORRENT, Source.QBITTORRENT) ||
                        SnapshotFilePriorities.Level.LOW !in priorities) {
                        "This client cannot supply Low file priority"
                    }
                    priorityCount += priorities.size
                    require(priorityCount <= SnapshotFilePriorities.MAX_TOTAL_FILES) {
                        "Too many snapshot file priorities"
                    }
                }
            }
            when (item.recovery) {
                Recovery.METAINFO -> {
                    require(item.magnet == null) {
                        "Complete metainfo entry must not claim a second recovery method"
                    }
                    required += item.infoHashV1
                }
                Recovery.MAGNET -> {
                    val magnet = item.magnet
                        ?: throw IllegalArgumentException("Missing fallback magnet")
                    safeText(magnet, MAX_MAGNET, "fallback magnet")
                    require(magnet.startsWith("magnet:?", ignoreCase = true)) {
                        "Invalid fallback magnet"
                    }
                    val xt = magnet.substringAfter('?').split('&')
                        .filter { it.substringBefore('=').equals("xt", ignoreCase = true) }
                        .map { it.substringAfter('=', missingDelimiterValue = "") }
                    require(xt.size == 1 &&
                        xt.single().equals("urn:btih:" + item.infoHashV1, ignoreCase = true)) {
                        "Fallback magnet identity does not match snapshot"
                    }
                }
                Recovery.INVENTORY, Recovery.FAILED -> require(item.magnet == null) {
                    "Inventory-only item must not claim a usable magnet"
                }
            }
        }
        val definitions = manifest.bep52.filter { it.hasDefinition }
        val v2Hashes = definitions.map { requireNotNull(it.identity.v2) }
        require(metainfo.keys == required + v2Hashes) {
            "Snapshot metainfo membership differs from declared complete entries"
        }
        for (row in definitions) {
            val definition = metainfo.getValue(requireNotNull(row.identity.v2))
            verifyDefinition(row, definition)
            row.filePriorities?.let { levels ->
                require(levels.size in 1..SnapshotFilePriorities.MAX_FILES &&
                    levels.size == TorrentMetainfoReader.inspectV2(definition).files.size)
                priorityCount += levels.size
                require(priorityCount <= SnapshotFilePriorities.MAX_TOTAL_FILES)
            }
        }
        val mappings = LinkedHashMap<String, List<SnapshotFilePriorities.Mapping>>()
        for (hash in required) {
            val bytes = metainfo.getValue(hash)
            val preview = try {
                TorrentMetainfoReader.preview(bytes)
            } catch (error: Exception) {
                throw IllegalArgumentException("Unsupported or unsafe torrent metadata for " +
                    hash, error)
            }
            require(preview.infoHashV1 == hash) {
                "Snapshot torrent metainfo identity mismatch for " + hash
            }
            val item = itemsByHash.getValue(hash)
            require(preview.name == item.originalName) {
                "Snapshot original name differs from verified torrent metainfo"
            }
            item.settings?.filePriorities?.let { levels ->
                val files = SnapshotFilePriorities.layout(preview)
                require(files.size == levels.size) { "File priorities do not match metainfo layout" }
                mappings[hash] = files.zip(levels) { file, level ->
                    SnapshotFilePriorities.Mapping(file, level)
                }
            }
        }
        return mappings
    }

    private fun fields(obj: Map<*, *>, allowed: Set<String>) {
        require(obj.keys.all { it is String && it in allowed } && obj.keys.containsAll(
            when {
                allowed.contains("schemaVersion") ->
                    setOf("schemaVersion", "producer", "createdAtUtc", "source", "items")
                else -> setOf("infoHashV1", "originalName", "recovery")
            })) { "Missing or unexpected snapshot manifest fields" }
    }

    private fun string(obj: Map<*, *>, key: String): String =
        obj[key] as? String ?: throw IllegalArgumentException("Invalid snapshot field " + key)

    private fun optionalString(obj: Map<*, *>, key: String): String? {
        if (!obj.containsKey(key)) return null
        return string(obj, key) // Explicit null is not a valid optional value.
    }

    private fun safeText(value: String, maxLength: Int, name: String) {
        require(value.isNotEmpty() && value.length <= maxLength &&
            value.none { it.code < 32 || it.code == 127 } &&
            validSurrogates(value)) { "Unsafe or oversized " + name }
    }

    private fun validSurrogates(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char.isHighSurrogate()) {
                index++
                if (index == value.length || !value[index].isLowSurrogate()) return false
            } else if (char.isLowSurrogate()) return false
            index++
        }
        return true
    }

    private fun strictUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("Snapshot manifest is not UTF-8")
    }

    private fun quote(value: String): String = buildString {
        append('"')
        for (char in value) {
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 32) append("\\u" +
                    char.code.toString(16).padStart(4, '0')) else append(char)
            }
        }
        append('"')
    }

    /** Bounded strict JSON reader, independent of Android's mockable org.json. */
    private class Json(private val source: String) {
        private var at = 0
        var nodes = 0
            private set
        fun parse(): Any {
            val value = read(0)
            whitespace()
            require(at == source.length) { "Trailing snapshot JSON content" }
            return value
        }
        private fun whitespace() {
            while (at < source.length && source[at] in " \t\r\n") at++
        }
        private fun read(depth: Int): Any {
            whitespace()
            require(depth <= 8 && ++nodes <= 4096 + 3 * MAX_ITEMS && at < source.length) {
                "Snapshot JSON nesting or size limit"
            }
            return when (source[at]) {
                '{' -> {
                    at++
                    val map = linkedMapOf<String, Any>()
                    whitespace()
                    if (consume('}')) return map
                    while (true) {
                        whitespace()
                        val key = readString()
                        require(key !in map) { "Duplicate snapshot JSON property" }
                        whitespace()
                        require(consume(':')) { "Missing JSON property separator" }
                        map[key] = read(depth + 1)
                        whitespace()
                        if (consume('}')) break
                        require(consume(',')) { "Missing JSON object separator" }
                    }
                    map
                }
                '[' -> {
                    at++
                    val list = ArrayList<Any>()
                    whitespace()
                    if (consume(']')) return list
                    while (true) {
                        require(list.size <= MAX_ITEMS) { "Excess snapshot JSON items" }
                        list += read(depth + 1)
                        whitespace()
                        if (consume(']')) break
                        require(consume(',')) { "Missing JSON array separator" }
                    }
                    list
                }
                '"' -> readString()
                't' -> { literal("true"); true }
                'f' -> { literal("false"); false }
                'n' -> { literal("null"); Null }
                else -> {
                    val start = at
                    if (source[at] == '-') at++
                    require(at < source.length && source[at] in '0'..'9') {
                        "Invalid snapshot JSON number"
                    }
                    if (source[at] == '0') at++ else {
                        while (at < source.length && source[at] in '0'..'9') at++
                    }
                    // Only integer schema versions use JSON numbers in this contract.
                    source.substring(start, at).toLongOrNull()
                        ?: throw IllegalArgumentException("Invalid JSON integer")
                }
            }
        }
        private fun readString(): String {
            require(consume('"')) { "Expected snapshot JSON string" }
            val result = StringBuilder()
            while (at < source.length) {
                val char = source[at++]
                if (char == '"') {
                    val text = result.toString()
                    require(validSurrogates(text)) { "Unpaired JSON surrogate" }
                    return text
                }
                if (char == '\\') {
                    require(at < source.length) { "Truncated JSON escape" }
                    val escape = source[at++]
                    val decoded = when (escape) {
                        '"' -> '"'
                        '\\' -> '\\'
                        '/' -> '/'
                        'b' -> '\b'
                        'f' -> '\u000c'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> {
                            require(at + 4 <= source.length) { "Truncated JSON unicode escape" }
                            val hex = source.substring(at, at + 4)
                            require(hex.all { it in "0123456789abcdefABCDEF" }) {
                                "Invalid JSON unicode escape"
                            }
                            at += 4
                            val code = hex.toInt(16).toChar()
                            if (code.isHighSurrogate()) {
                                require(at + 6 <= source.length &&
                                    source.substring(at, at + 2) == "\\u") {
                                    "Unpaired JSON high surrogate"
                                }
                                at += 2
                                val lowText = source.substring(at, at + 4)
                                require(lowText.all { it in "0123456789abcdefABCDEF" }) {
                                    "Invalid JSON low surrogate"
                                }
                                at += 4
                                val low = lowText.toInt(16).toChar()
                                require(low.isLowSurrogate()) { "Unpaired JSON high surrogate" }
                                result.append(code)
                                low
                            } else {
                                require(!code.isLowSurrogate()) { "Unpaired JSON low surrogate" }
                                code
                            }
                        }
                        else -> throw IllegalArgumentException("Unsupported JSON escape")
                    }
                    result.append(decoded)
                } else {
                    require(char.code >= 32) { "Unescaped JSON control character" }
                    result.append(char)
                }
                require(result.length <= 16384) { "Snapshot JSON string is too large" }
            }
            throw IllegalArgumentException("Unterminated snapshot JSON string")
        }
        private fun literal(text: String) {
            require(source.regionMatches(at, text, 0, text.length)) {
                "Invalid snapshot JSON literal"
            }
            at += text.length
        }
        private fun consume(c: Char): Boolean {
            if (at >= source.length || source[at] != c) return false
            at++
            return true
        }
        private object Null
    }
}
