package io.github.gamesbyian.chunks.snapshots

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The bounded transport container for portable .chunksnap archives.
 *
 * This owns ZIP members, order, checksums, traversal and decompression
 * guards, NOT the higher-level schema/metadata trust decision. Consumers
 * MUST separately validate the manifest, exact torrent metainfo identity
 * and intended destination BEFORE applying any transfer mutations.
 *
 * No archive entry is ever extracted into the filesystem by this type.
 */
internal object SnapshotArchiveV1 {
    private const val MAX_ARCHIVE_BYTES = 64 * 1024 * 1024
    private const val MAX_TOTAL_UNCOMPRESSED = 64 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 512 * 1024
    /** Per-definition transport limit also used to classify remote capture failures. */
    internal const val MAX_TORRENT_BYTES = 10 * 1024 * 1024
    private const val MAX_TORRENTS = 512
    private const val CHECKSUM_NAME = "checksums.json"
    private const val MANIFEST_NAME = "manifest.json"
    private val torrentPath = Regex("torrents/(?:[a-f0-9]{40}|[a-f0-9]{64})\\.torrent")
    private val identity = Regex("(?:[a-f0-9]{40}|[a-f0-9]{64})")

    data class Contents(
        val manifestJson: ByteArray,
        /** Keys are lower-case v1 or v2 candidates, not proof of metainfo identity. */
        val metainfoByHash: Map<String, ByteArray>,
        val metainfoDigests: Map<String, String>
    )

    private fun text(bytes: ByteArray): String {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Archive metadata is not valid UTF-8")
        }
    }

    private fun checkManifest(bytes: ByteArray) {
        require(bytes.isNotEmpty() && bytes.size <= MAX_MANIFEST_BYTES) {
            "Missing or oversized snapshot manifest"
        }
        val body = text(bytes).trim()
        // Canonical JSON parsing/schema validation is deliberately a distinct
        // gate at the importer, not claimed by this container transport.
        require(body.startsWith("{") && body.endsWith("}")) {
            "Snapshot manifest must be JSON-object-shaped"
        }
    }

    internal fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    /** Deterministic checksum receipt covers manifest AND every metainfo file. */
    private fun receipt(members: Map<String, ByteArray>, digests: Map<String, String>): ByteArray {
        val files = members.entries.sortedBy { it.key }.joinToString(",") { (name, bytes) ->
            """{"name":"$name","bytes":${bytes.size},"sha256":"${digests.getValue(name)}"}"""
        }
        return """{"format":"chunksnap-v1","files":[$files]}""".toByteArray(StandardCharsets.UTF_8)
    }

    fun encode(manifestJson: ByteArray, metainfoByHash: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        writeArchive(manifestJson, metainfoByHash, output)
        return output.toByteArray()
    }

    /** Compute the historical archive digest without retaining the compressed ZIP. */
    fun encodedFingerprint(manifestJson: ByteArray, metainfoByHash: Map<String, ByteArray>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val output = object : OutputStream() {
            override fun write(value: Int) = digest.update(value.toByte())
            override fun write(bytes: ByteArray, offset: Int, length: Int) = digest.update(bytes, offset, length)
        }
        writeArchive(manifestJson, metainfoByHash, output)
        return digest.digest().toHexString()
    }

    private fun writeArchive(manifestJson: ByteArray, metainfoByHash: Map<String, ByteArray>, output: OutputStream) {
        checkManifest(manifestJson)
        require(metainfoByHash.size <= MAX_TORRENTS) { "Too many torrent definitions" }
        val inputMembers = linkedMapOf(MANIFEST_NAME to manifestJson)
        var remaining = MAX_TOTAL_UNCOMPRESSED - manifestJson.size
        for ((hash, bytes) in metainfoByHash.entries.sortedBy { it.key }) {
            require(identity.matches(hash)) { "Noncanonical torrent identity" }
            require(bytes.isNotEmpty() && bytes.size <= MAX_TORRENT_BYTES) {
                "Torrent metadata is empty or too large"
            }
            remaining -= bytes.size
            require(remaining >= 0) { "Snapshot payload is too large" }
            require(inputMembers.put("torrents/$hash.torrent", bytes) == null) {
                "Duplicate metainfo identity"
            }
        }
        // Own the bytes used by both the receipt and the ZIP writer after admitting the total size.
        val members = inputMembers.mapValues { (_, bytes) -> bytes.copyOf() }
        val checksums = receipt(members, members.mapValues { (_, bytes) -> digest(bytes) })
        require(checksums.size <= remaining) { "Snapshot payload is too large" }
        ZipOutputStream(BoundedArchiveOutput(output)).use { zip ->
            for ((path, bytes) in members) writeMember(zip, path, bytes)
            writeMember(zip, CHECKSUM_NAME, checksums)
        }
    }

    private fun writeMember(zip: ZipOutputStream, path: String, bytes: ByteArray) {
        val entry = ZipEntry(path).apply { time = 0L }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private class BoundedArchiveOutput(private val output: OutputStream) : OutputStream() {
        private var remaining = MAX_ARCHIVE_BYTES

        private fun reserve(count: Int) {
            require(count <= remaining) { "Compressed snapshot is too large" }
            remaining -= count
        }

        override fun write(value: Int) {
            reserve(1)
            output.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            reserve(length)
            output.write(bytes, offset, length)
        }

        override fun close() = output.close()
    }

    /**
     * The ZIP entry reader must make forward progress. Even a malicious or
     * broken provider that repeatedly returns zero cannot spin on the UI/IO
     * coroutine indefinitely. Does not depend on the ZIP stream's length
     * claim, and never materializes more than the remaining byte budget.
     */
    internal fun readBoundedMember(
        input: InputStream,
        individualLimit: Int,
        remainingTotal: Long,
        buffer: ByteArray
    ): ByteArray {
        require(individualLimit in 1..MAX_TORRENT_BYTES &&
            remainingTotal in 0L..MAX_TOTAL_UNCOMPRESSED) {
            "Invalid snapshot member read budget"
        }
        val output = ByteArrayOutputStream()
        var noProgress = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) {
                require(++noProgress <= 16) {
                    "Snapshot ZIP member provider made no progress"
                }
                continue
            }
            noProgress = 0
            require(output.size().toLong() + read <= individualLimit &&
                output.size().toLong() + read <= remainingTotal) {
                "Snapshot member decompression limit exceeded"
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    fun decode(archive: ByteArray): Contents {
        require(archive.isNotEmpty() && archive.size <= MAX_ARCHIVE_BYTES) {
            "Snapshot archive is empty or too large"
        }
        return readContents(ByteArrayInputStream(archive)) {}
    }

    fun decode(stream: InputStream, checkActive: () -> Unit): Contents {
        val bounded = BoundedArchiveInput(stream, checkActive)
        return readContents(bounded, bounded::finish)
    }

    /** Accounts for compressed bytes, including data following the last local ZIP entry. */
    private class BoundedArchiveInput(input: InputStream, private val checkActive: () -> Unit) : FilterInputStream(input) {
        private var remaining = MAX_ARCHIVE_BYTES

        private fun consume(count: Int) {
            require(count <= remaining) { "This backup exceeds the 64 MiB limit" }
            remaining -= count
        }

        override fun read(): Int {
            checkActive()
            return super.read().also { if (it >= 0) consume(1) }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            checkActive()
            val count = super.read(buffer, offset, minOf(length, remaining + 1))
            if (count == 0) throw IOException("Snapshot input made no progress")
            if (count > 0) consume(count)
            return count
        }

        fun finish() {
            val buffer = ByteArray(8192)
            while (read(buffer) != -1) {
                // ZipInputStream has already consumed the entries and buffered input is counted.
            }
            checkActive()
            require(remaining < MAX_ARCHIVE_BYTES) { "Snapshot archive is empty or too large" }
        }
    }

    private fun readContents(input: InputStream, finishInput: () -> Unit): Contents {
        val members = linkedMapOf<String, ByteArray>()
        var expandedBytes = 0L
        val memberBuffer = ByteArray(8192)
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                require(!entry.isDirectory && (name == MANIFEST_NAME ||
                    name == CHECKSUM_NAME || torrentPath.matches(name))) {
                    "Unexpected or unsafe snapshot member"
                }
                require(name !in members && members.size < MAX_TORRENTS + 2) {
                    "Duplicate or excessive snapshot members"
                }
                val individualLimit = when (name) {
                    MANIFEST_NAME -> MAX_MANIFEST_BYTES
                    CHECKSUM_NAME -> MAX_MANIFEST_BYTES
                    else -> MAX_TORRENT_BYTES
                }
                val bytes = readBoundedMember(zip, individualLimit,
                    MAX_TOTAL_UNCOMPRESSED - expandedBytes, memberBuffer)
                expandedBytes += bytes.size.toLong()
                members[name] = bytes
                zip.closeEntry()
            }
            finishInput()
        }
        val manifest = members[MANIFEST_NAME] ?: throw IllegalArgumentException("Missing manifest")
        checkManifest(manifest)
        val actualReceipt = members.remove(CHECKSUM_NAME)
            ?: throw IllegalArgumentException("Missing snapshot checksums")
        val digests = members.mapValues { (_, bytes) -> digest(bytes) }
        require(actualReceipt.contentEquals(receipt(members, digests))) {
            "Snapshot archive checksum or membership mismatch"
        }
        val torrents = linkedMapOf<String, ByteArray>()
        val torrentDigests = linkedMapOf<String, String>()
        for ((name, bytes) in members) {
            if (name == MANIFEST_NAME) continue
            require(bytes.isNotEmpty()) { "Empty torrent metadata" }
            val hash = name.removePrefix("torrents/").removeSuffix(".torrent")
            require(identity.matches(hash) && torrents.put(hash, bytes) == null) {
                "Untrusted torrent entry"
            }
            torrentDigests[hash] = digests.getValue(name)
        }
        return Contents(manifest, torrents, torrentDigests)
    }
}
