package io.github.gamesbyian.chunks.engine

/**
 * Chunks' own exact record of a reviewed per-file backing layout, retained inside the
 * app-private resume snapshot it describes.
 *
 * The pinned libtorrent4j export of `renamed_files` drops the torrent-folder component
 * of a mapped path (LocalNativeFileMapExportContractTest), so a native cold restore of
 * its own export reads the wrong file. The reviewed map is therefore carried under one
 * Chunks-only top-level key that libtorrent ignores, rewritten on every save from the
 * committed in-memory copy, and substituted for the native map before cold admission.
 * A snapshot whose native map is not covered by this record stays refused.
 *
 * The splice touches only the top-level dictionary entry for [KEY]; every other byte of
 * the native snapshot is preserved in order.
 */
internal object LocalRetainedFileMap {
    const val KEY = "chunks-effective-files"
    private const val VERSION = 2L
    // Returning to a declared name must retain a pending identity through verification.
    private const val RETURN_VERSION = 3L
    /** Bound on the retained prior snapshot carried while a layout is pending. */
    const val MAX_PRIOR_BYTES = 32 * 1024 * 1024
    const val MAX_ENTRIES = 4_096
    private const val MAX_DEPTH = 64

    /**
     * [map] is index to Place-relative backing path; [identities] the device, inode and length
     * of each mapped file as reviewed. [verified] means a complete stopped check of exactly those
     * files followed it. Until then the layout is pending and [prior], the snapshot it replaced,
     * is retained for an explicit recovery. A verified record keeps its prior until the files it is
     * bound to have been confirmed again after it was durably saved ([confirmed]); until then its
     * registration claims both layouts, exactly like a pending one.
     */
    class Record(
        val map: Map<Int, String>,
        val verified: Boolean,
        val identities: Map<Int, LocalBackingIdentity>,
        val prior: ByteArray?,
        val returned: Set<Int> = emptySet(),
        val folderCheck: Boolean = false
    ) {
        init {
            require(map.isNotEmpty() && identities.keys == map.keys) { "every mapped file needs its identity" }
            require(map.keys.containsAll(returned))
            require(!folderCheck || (verified && prior == null))
            require(verified || prior != null) { "a pending layout retains its prior snapshot" }
            require(prior == null || prior.size in 1..MAX_PRIOR_BYTES)
        }

        // A returned name remains part of the reviewed byte and ownership
        // proof. It is never a native rename (a single-file self-map exports "").
        val nativeOverrides: Map<Int, String> get() = map - returned

        /** A save path change retains the exact mapped identities but needs fresh piece evidence. */
        fun moved() = Record(map, verified, identities, prior, returned, folderCheck = true)

        /** Verified by a check; still bound to its prior until [confirmed]. */
        fun promoted() = Record(map, true, identities, prior, returned)

        /** Verified, with its exact backing confirmed after the promoted record was durable. */
        fun confirmed() = Record(map, true, identities, null, returned)

        override fun equals(other: Any?): Boolean = other is Record && map == other.map &&
            folderCheck == other.folderCheck && verified == other.verified && identities == other.identities && returned == other.returned &&
            (prior?.contentEquals(other.prior) ?: (other.prior == null))

        override fun hashCode(): Int = map.hashCode() * 31 + identities.hashCode() + if (verified) 1 else 0
    }

    /** Problem with a proposed map against the declared layout, or null. Does not inspect disk. */
    fun problem(map: Map<Int, String>, declared: List<LocalEffectivePayloadRoster.DeclaredFile>,
                returned: Set<Int> = emptySet()): String? {
        if (!map.keys.containsAll(returned)) return "Missing returned file"
        if (map.isEmpty()) return "No file is mapped"
        if (map.size > MAX_ENTRIES) return "Too many mapped files"
        val effective = HashMap<String, Int>()
        for ((index, entry) in declared.withIndex()) {
            if (entry.padding) continue
            val path = map[index] ?: entry.path
            LocalPayloadCollisionSurvey.relativePathProblem(path)?.let { return it }
            if (effective.put(LocalPayloadCollisionSurvey.aliasKey(path), index) != null)
                return "Two files would share one backing path"
        }
        val folder = torrentFolder(declared)
        for ((index, path) in map) {
            val first = path.substringBefore('/')
            if (folder != null && first != folder && first.equals(folder, ignoreCase = true))
                return "A mapped folder differs from the torrent folder only by letter case"
            if (folder != null && path.startsWith("$folder/") && path.removePrefix("$folder/") in map.values)
                return "Two mapped files would share one native layout record"
            val entry = declared.getOrNull(index) ?: return "A mapped file index is not in the torrent"
            if (entry.padding) return "A padding entry cannot be mapped"
            if (entry.symlink) return "A symbolic-link entry cannot be mapped"
            if ((path == entry.path) != (index in returned)) return "Declared and returned file names disagree"
        }
        // Prefix collisions: one effective file may not be a folder of another.
        val keys = effective.keys
        for (key in keys) {
            var slash = key.indexOf('/')
            while (slash > 0) {
                if (key.substring(0, slash) in keys) return "A backing file would contain another file"
                slash = key.indexOf('/', slash + 1)
            }
        }
        return null
    }

    /**
     * The torrent folder of a multi-file layout: the first component shared by every declared
     * path, or null for a single file. The pinned native export strips exactly this prefix.
     */
    fun torrentFolder(declared: List<LocalEffectivePayloadRoster.DeclaredFile>): String? {
        val firsts = declared.filterNot { it.padding }.map { it.path.substringBefore('/', "") }
        val folder = firsts.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return folder.takeIf { firsts.all { it == folder } }
    }

    /**
     * The `renamed_files` form the pinned libtorrent4j export reports for [map]: a path inside
     * the torrent folder loses that component, any other Place-relative path is unchanged.
     * Comparing a native export with this form is a consistency readback, not identity: two
     * different reviewed maps can share one export, which is why the exact map is retained.
     */
    fun nativeExportForm(map: Map<Int, String>, folder: String?): Map<Int, String> =
        if (folder == null) map else map.mapValues { (_, path) -> path.removePrefix("$folder/") }

    fun read(resume: ByteArray): Record? {
        val top = Scanner(resume).topLevel() ?: return null
        val range = top[KEY] ?: return null
        return try { decodeRecord(resume, range) } catch (_: IllegalArgumentException) { null }
    }

    /** True when [resume] parses and carries a Chunks record (valid or not). */
    fun present(resume: ByteArray): Boolean = Scanner(resume).topLevel()?.containsKey(KEY) == true

    /** Replace or insert the record; null when [resume] is not a bencoded dictionary. */
    fun embed(resume: ByteArray, record: Record): ByteArray? {
        require(record.map.size <= MAX_ENTRIES)
        return insert(resume, KEY, encodeRecord(record))
    }

    // A warning only, never a file choice or permission to Start. Do not keep
    // the URI or trust free-form text from a snapshot. Unknown values also warn.
    private const val MAGNET_REQUEST = "chunks-magnet-request"

    // Only the promotion checkpoint needs this. Native saves after retirement drop the digest.
    fun withMagnetRequest(resume: ByteArray, digest: ByteArray): ByteArray? =
        if (digest.size == 32) insert(resume, MAGNET_REQUEST, string(digest)) else null

    fun matchesMagnetRequest(resume: ByteArray, digest: ByteArray, bareLegacy: Boolean): Boolean {
        val fields = Scanner(resume).topLevel() ?: return false
        val range = fields[MAGNET_REQUEST] ?: return bareLegacy
        return digest.size == 32 && range.end - range.valueStart == 35 &&
            resume.copyOfRange(range.valueStart, range.end).contentEquals(string(digest))
    }

    // A random per-Add identifier, never a magnet address or an instruction by itself.
    private const val ORDER_ID = "chunks-order-id"

    fun withOrderId(resume: ByteArray, id: String): ByteArray? =
        insert(resume, ORDER_ID, string(id.toByteArray(Charsets.US_ASCII)))

    fun orderId(resume: ByteArray): String? {
        val field = Scanner(resume).topLevel()?.get(ORDER_ID) ?: return null
        if (field.end - field.valueStart != 35) return null
        val encoded = resume.copyOfRange(field.valueStart, field.end).toString(Charsets.US_ASCII)
        return encoded.removePrefix("32:").takeIf { Regex("[0-9a-f]{32}").matches(it) }
    }

    private const val SELECTION_REVIEW = "chunks-review-selection"

    fun withSelectionReview(resume: ByteArray, requested: java.util.BitSet? = null): ByteArray? {
        val ranges = requested?.let { LocalMagnetSelection.describe(it) }
        val encoded = if (ranges == null) "i1e".toByteArray(Charsets.US_ASCII)
            else string(ranges.toByteArray(Charsets.US_ASCII))
        return insert(resume, SELECTION_REVIEW, encoded)
    }

    fun heldSelection(resume: ByteArray): java.util.BitSet? {
        val field = Scanner(resume).topLevel()?.get(SELECTION_REVIEW) ?: return null
        if (field.end - field.valueStart !in 3..4096) return null
        val encoded = resume.copyOfRange(field.valueStart, field.end)
        val colon = encoded.indexOf(':'.code.toByte())
        if (colon !in 1..4) return null
        val payload = encoded.copyOfRange(colon + 1, encoded.size)
        if (!string(payload).contentEquals(encoded)) return null
        return LocalMagnetSelection.restoredRanges(payload.toString(Charsets.US_ASCII))
    }

    fun needsSelectionReview(resume: ByteArray) = Scanner(resume).topLevel()?.containsKey(SELECTION_REVIEW) == true

    private fun insert(resume: ByteArray, field: String, encoded: ByteArray): ByteArray? {
        val top = Scanner(resume).topLevel() ?: return null
        val out = java.io.ByteArrayOutputStream(resume.size + encoded.size + field.length + 8)
        out.write('d'.code)
        var inserted = false
        // Keys are visited in their stored order; bencode requires sorted keys, so insert at the sorted place.
        for ((key, range) in top) {
            if (key == field) continue
            if (!inserted && key > field) { writeEntry(out, field, encoded); inserted = true }
            out.write(resume, range.keyStart, range.end - range.keyStart)
        }
        if (!inserted) writeEntry(out, field, encoded)
        out.write('e'.code)
        return out.toByteArray()
    }

    /** Remove the record; returns the input unchanged when absent, null when unparseable. */
    fun strip(resume: ByteArray): ByteArray? {
        val top = Scanner(resume).topLevel() ?: return null
        if (KEY !in top) return resume
        val out = java.io.ByteArrayOutputStream(resume.size)
        out.write('d'.code)
        for ((key, range) in top) if (key != KEY) out.write(resume, range.keyStart, range.end - range.keyStart)
        out.write('e'.code)
        return out.toByteArray()
    }

    private fun writeEntry(out: java.io.ByteArrayOutputStream, field: String, value: ByteArray) {
        out.write(string(field.toByteArray(Charsets.UTF_8)))
        out.write(value)
    }

    private fun string(bytes: ByteArray) = "${bytes.size}:".toByteArray(Charsets.US_ASCII) + bytes

    private fun encodeRecord(record: Record): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun ascii(text: String) = out.write(text.toByteArray(Charsets.US_ASCII))
        // Sorted keys: folderCheck, ids, map, prior, returned, v, verified.
        ascii("d")
        if (record.folderCheck) ascii("11:folderChecki1e")
        ascii("3:idsl")
        for ((index, id) in record.identities.toSortedMap())
            ascii("li${index}ei${id.device}ei${id.inode}ei${id.size}ee")
        ascii("e3:mapl")
        for ((index, path) in record.map.toSortedMap()) {
            require(index >= 0)
            ascii("li${index}e")
            out.write(string(path.toByteArray(Charsets.UTF_8)))
            out.write('e'.code)
        }
        ascii("e")
        record.prior?.let { ascii("5:prior"); out.write(string(it)) }
        if (record.returned.isNotEmpty()) {
            ascii("8:returnedl")
            record.returned.sorted().forEach { ascii("i${it}e") }
            ascii("e")
        }
        val version = if (record.returned.isEmpty()) VERSION else RETURN_VERSION
        ascii("1:vi${version}e8:verifiedi${if (record.verified) 1 else 0}ee")
        return out.toByteArray()
    }

    private fun decodeRecord(bytes: ByteArray, range: Scanner.Range): Record {
        val reader = Reader(bytes, range.valueStart, range.end)
        reader.expect('d')
        var map: Map<Int, String>? = null
        var identities: Map<Int, LocalBackingIdentity>? = null
        var prior: ByteArray? = null
        var version: Long? = null
        val returned = linkedSetOf<Int>()
        var folderCheck = false
        var verified: Long? = null
        var previous: String? = null
        while (!reader.peek('e')) {
            val key = reader.string()
            require(previous == null || key > previous) { "unsorted record" }
            previous = key
            when (key) {
                "map" -> {
                    reader.expect('l')
                    val entries = LinkedHashMap<Int, String>()
                    while (!reader.peek('e')) {
                        reader.expect('l')
                        val index = reader.integer()
                        require(index in 0..Int.MAX_VALUE.toLong()) { "bad index" }
                        val path = reader.string()
                        reader.expect('e')
                        require(entries.put(index.toInt(), path) == null && entries.size <= MAX_ENTRIES) { "bad map" }
                    }
                    reader.expect('e')
                    map = entries
                }
                "folderCheck" -> {
                    require(reader.integer() == 1L)
                    folderCheck = true
                }
                "ids" -> {
                    reader.expect('l')
                    val entries = LinkedHashMap<Int, LocalBackingIdentity>()
                    while (!reader.peek('e')) {
                        reader.expect('l')
                        val index = reader.integer()
                        require(index in 0..Int.MAX_VALUE.toLong()) { "bad index" }
                        val id = LocalBackingIdentity(reader.integer(), reader.integer(), reader.integer())
                        reader.expect('e')
                        require(id.size >= 0 && entries.put(index.toInt(), id) == null && entries.size <= MAX_ENTRIES) { "bad ids" }
                    }
                    reader.expect('e')
                    identities = entries
                }
                "prior" -> prior = reader.bytes(MAX_PRIOR_BYTES)
                "returned" -> {
                    reader.expect('l')
                    var last = -1L
                    while (!reader.peek('e')) {
                        val item = reader.integer()
                        require(item > last && item <= Int.MAX_VALUE && returned.size < MAX_ENTRIES)
                        returned.add(item.toInt())
                        last = item
                    }
                    require(returned.isNotEmpty())
                    reader.expect('e')
                }
                "v" -> version = reader.integer()
                "verified" -> verified = reader.integer()
                else -> throw IllegalArgumentException("unknown record field")
            }
        }
        reader.expect('e')
        require(reader.position == range.end) { "trailing record bytes" }
        require(version == (if (returned.isEmpty()) VERSION else RETURN_VERSION) && verified in setOf(0L, 1L) && !map.isNullOrEmpty() && identities != null) { "unsupported record" }
        return Record(map, verified == 1L, identities, prior, returned, folderCheck)
    }

    private class Reader(val bytes: ByteArray, var position: Int, val end: Int) {
        fun peek(c: Char): Boolean {
            require(position < end) { "truncated" }
            return bytes[position].toInt() == c.code
        }

        fun expect(c: Char) { require(peek(c)) { "expected $c" }; position++ }

        fun integer(): Long {
            expect('i')
            val start = position
            while (position < end && bytes[position].toInt() != 'e'.code) position++
            require(position < end && position - start in 1..19) { "bad integer" }
            val text = String(bytes, start, position - start, Charsets.US_ASCII)
            require(text == "0" || text.matches(Regex("-?[1-9][0-9]*"))) { "bad integer" }
            position++
            return text.toLong()
        }

        fun bytes(limit: Int): ByteArray {
            val start = position
            while (position < end && bytes[position] in '0'.code.toByte()..'9'.code.toByte()) position++
            require(position < end && bytes[position].toInt() == ':'.code && position - start in 1..9) { "bad length" }
            val length = String(bytes, start, position - start, Charsets.US_ASCII).toInt()
            position++
            require(length in 1..limit && length <= end - position) { "bad byte string" }
            return bytes.copyOfRange(position, position + length).also { position += length }
        }

        fun string(): String {
            val start = position
            while (position < end && bytes[position] in '0'.code.toByte()..'9'.code.toByte()) position++
            require(position < end && bytes[position].toInt() == ':'.code && position - start in 1..9) { "bad length" }
            val length = String(bytes, start, position - start, Charsets.US_ASCII).toInt()
            position++
            require(length <= end - position) { "truncated string" }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            val text = try { decoder.decode(java.nio.ByteBuffer.wrap(bytes, position, length)).toString() }
                catch (_: java.nio.charset.CharacterCodingException) { throw IllegalArgumentException("not UTF-8") }
            position += length
            return text
        }
    }

    /** Bounded structural scan of the top-level dictionary only. */
    private class Scanner(private val bytes: ByteArray) {
        class Range(val keyStart: Int, val valueStart: Int, val end: Int)

        fun topLevel(): LinkedHashMap<String, Range>? = try {
            require(bytes.isNotEmpty() && bytes[0].toInt() == 'd'.code)
            var position = 1
            val entries = LinkedHashMap<String, Range>()
            while (true) {
                require(position < bytes.size)
                if (bytes[position].toInt() == 'e'.code) { position++; break }
                val keyStart = position
                val (key, valueStart) = key(position)
                val end = skip(valueStart, 0)
                require(entries.put(key, Range(keyStart, valueStart, end)) == null) { "duplicate key" }
                position = end
            }
            require(position == bytes.size)
            entries
        } catch (_: IllegalArgumentException) { null }

        private fun key(start: Int): Pair<String, Int> {
            val (from, to) = stringBounds(start)
            return String(bytes, from, to - from, Charsets.ISO_8859_1) to to
        }

        private fun stringBounds(start: Int): Pair<Int, Int> {
            var position = start
            while (position < bytes.size && bytes[position] in '0'.code.toByte()..'9'.code.toByte()) position++
            require(position < bytes.size && bytes[position].toInt() == ':'.code && position - start in 1..10)
            val length = String(bytes, start, position - start, Charsets.US_ASCII).toLong()
            require(length <= bytes.size - position - 1L)
            return position + 1 to position + 1 + length.toInt()
        }

        private fun skip(start: Int, depth: Int): Int {
            require(depth <= MAX_DEPTH && start < bytes.size)
            return when (bytes[start].toInt()) {
                'i'.code -> {
                    var position = start + 1
                    while (position < bytes.size && bytes[position].toInt() != 'e'.code) position++
                    require(position < bytes.size)
                    position + 1
                }
                'l'.code, 'd'.code -> {
                    var position = start + 1
                    val dictionary = bytes[start].toInt() == 'd'.code
                    while (true) {
                        require(position < bytes.size)
                        if (bytes[position].toInt() == 'e'.code) break
                        if (dictionary) position = stringBounds(position).second
                        position = skip(position, depth + 1)
                    }
                    position + 1
                }
                else -> stringBounds(start).second
            }
        }
    }
}
