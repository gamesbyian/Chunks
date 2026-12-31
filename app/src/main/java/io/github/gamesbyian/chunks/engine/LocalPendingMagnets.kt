package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.storage.PrivateStateFileReader

import java.io.File
import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.nio.file.StandardOpenOption
import java.util.Base64
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A Local magnet Add that is still fetching its metadata. libtorrent has nothing restorable for such a
 * job (no info dictionary), so the engine never writes it to the resume store; without this record an
 * engine restart or process death before metadata arrived silently dropped the person's Add.
 *
 * Each record is the exact magnet text the person added (its trackers and BEP 53 `so=` selection
 * included) and the chosen save folder, published exclusively and synced BEFORE the native Add. It is
 * deleted when a snapshot carrying the metadata is durably saved, or BEFORE a Remove is recorded, so a
 * crash never brings back a removed job. Kept in app-private engine state, like resume data, which
 * already holds the same trackers. Without engine state (tests, previews) nothing is recorded.
 */
internal class LocalPendingMagnets(
    private val directory: File?,
    private val sync: (File) -> Unit = { LocalResumeEventStore.syncParent(it) }
) {

    data class Entry(val magnet: String, val saveDirectory: File, val orderId: String? = null) {
        init { require(orderId == null || UUID_PATTERN.matches(orderId)) }
        internal val version get() = if (orderId != null) ORDERED else VERSION
        override fun toString() = "Pending magnet"
    }

    val durable: Boolean get() = directory != null

    /** An incomplete record is preserved for recovery and cannot authorize native Add. */
    fun record(key: String, magnet: String, saveDirectory: File, orderId: String? = null): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return true
        val entry = Entry(magnet, saveDirectory, orderId)
        if (entry.topics(key) == null) return false
        val folder = LocalExclusiveRename.folder(saveDirectory.toPath()) ?: return false
        val bytes = encode(entry, entry.version, folder).toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return false
        val destination = file(dir, key)
        var committing = false
        return try {
            if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(dir.toPath())
                sync(requireNotNull(dir.parentFile))
            }
            if (!ownedDirectory(dir)) return false
            // Android may deny hard links even in private storage. As with the resume
            // event store, a single CREATE_NEW descriptor never opens an existing intent.
            // The final newline is the commit marker. A torn record fails closed.
            FileChannel.open(destination.toPath(), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { out ->
                val body = ByteBuffer.wrap(bytes, 0, bytes.size - 1)
                while (body.hasRemaining()) if (out.write(body) <= 0) return false
                out.force(true)
                committing = true
                check(out.write(ByteBuffer.wrap(bytes, bytes.size - 1, 1)) == 1)
                out.force(true)
            }
            sync(dir)
            check(read(destination) == entry)
            true
        } catch (failure: Exception) {
            if (committing) throw java.io.IOException(tr("engine.local_pending_magnets.pending_magnet_storage_could_not_be_confirmed",
                "Pending magnet storage could not be confirmed. Check after reopening."), failure)
            false
        }
    }

    fun saved(key: String): Entry? {
        val dir = directory ?: return null
        if (!KEY.matches(key)) return null
        return read(file(dir, key))?.takeIf { it.topics(key) != null }
    }

    /** Bind a live metadata fetch to its admitted request without retaining network addresses. */
    internal fun witness(entry: Entry): ByteArray? {
        val folder = LocalExclusiveRename.folder(entry.saveDirectory.toPath()) ?: return null
        return digest(encode(entry, entry.version, folder).toByteArray(Charsets.UTF_8))
    }

    internal fun current(key: String, expected: ByteArray, place: File, identity: TorrentIdentity,
                         metadata: TorrentIdentity? = null, resume: TorrentIdentity? = null): Boolean {
        val dir = directory ?: return false
        if (!KEY.matches(key)) return false
        val record = readRecord(file(dir, key)) ?: return false
        val topics = record.entry.topics(key) ?: return false
        return record.entry.saveDirectory == place && topics.matches(identity) &&
            (metadata == null || topics.matches(metadata)) && (resume == null || topics.matches(resume)) &&
            record.witness()?.contentEquals(expected) == true
    }

    /** A missed cold registration can be reviewed only against its own current, folder-bound record bytes. */
    internal fun returned(key: String, expected: ByteArray): Entry? {
        val dir = directory ?: return null
        if (!KEY.matches(key)) return null
        val record = readRecord(file(dir, key)) ?: return null
        return record.entry.takeIf {
            record.version == it.version && it.topics(key) != null && record.witness()?.contentEquals(expected) == true
        }
    }

    fun present(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return false
        if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        return !ownedDirectory(dir) || !Files.notExists(file(dir, key).toPath(), LinkOption.NOFOLLOW_LINKS)
    }

    private fun Entry.topics(key: String): TorrentMagnetTopics? = try {
        TorrentMagnetTopics.parse(magnet).takeIf { it.btih == key && saveDirectory.isAbsolute }
    } catch (_: IllegalArgumentException) { null }

    /** A matching locator alone never retires a pending intent after restore or save. */
    fun clearMatching(key: String, observed: TorrentIdentity, place: File, expected: ByteArray? = null): Boolean {
        if (!present(key)) return true
        val record = readRecord(file(requireNotNull(directory), key)) ?: return false
        if (record.entry.saveDirectory != place || record.entry.topics(key)?.matches(observed) != true) return false
        if (expected != null && record.witness()?.contentEquals(expected) != true) return false
        return clear(key)
    }

    /** A definite native refusal can retire only the precise intent this call wrote. */
    fun clearRejected(key: String, magnet: String, place: File, orderId: String? = null): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return true
        return read(file(dir, key)) == Entry(magnet, place, orderId) && clear(key)
    }

    /** False when the record could not be removed; then it would come back after a restart. */
    private fun clear(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return true
        return try {
            if (!ownedDirectory(dir)) return false
            Files.deleteIfExists(file(dir, key).toPath())
            sync(dir)
            !present(key)
        } catch (_: Exception) { false }
    }

    /**
     * Every record, sorted by infohash. An unreadable record is listed with a null entry so the caller
     * reports it; it is never deleted here.
     */
    fun all(): List<Pair<String, Entry?>> = checkNotNull(inventory())

    fun inventory(): List<Pair<String, Entry?>>? {
        val dir = directory ?: return emptyList()
        if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (!ownedDirectory(dir)) return null
        val files = dir.listFiles() ?: return null
        return files.asSequence().filter { it.name.endsWith(SUFFIX) }
            .mapNotNull { f ->
                val key = f.name.removeSuffix(SUFFIX).takeIf(KEY::matches) ?: return@mapNotNull null
                key to read(f)?.takeIf { it.topics(key) != null }
            }
            .sortedBy { it.first }.toList()
    }

    private fun ownedDirectory(dir: File) = Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** A failed cold read is only a candidate for later review. Its exact bytes
     * must subsequently pass folder-bound decoding, including directory ownership. */
    fun unopenedDigest(key: String): ByteArray? {
        val dir = directory ?: return null
        if (!KEY.matches(key)) return null
        val bytes = readBytes(file(dir, key)) ?: return null
        return digest(bytes)
    }

    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun readBytes(file: File): ByteArray? = try {
        if (!ownedDirectory(requireNotNull(file.parentFile))) null else PrivateStateFileReader.read(file, MAX_BYTES)
    } catch (_: Exception) { null }

    private inner class ReadRecord(
        val entry: Entry, val version: String, val folder: LocalExclusiveRename.Folder?, val bytes: ByteArray
    ) {
        fun witness(): ByteArray? {
            val now = LocalExclusiveRename.folder(entry.saveDirectory.toPath()) ?: return null
            if (version == entry.version) return if (now == folder) digest(bytes) else null
            return digest(encode(entry, entry.version, now).toByteArray(Charsets.UTF_8))
        }
    }

    private fun read(file: File): Entry? = readRecord(file)?.entry

    private fun readRecord(file: File): ReadRecord? {
        val bytes = readBytes(file) ?: return null
        return try {
            val lines = bytes.toString(Charsets.UTF_8).split('\n')
            val version = lines.first()
            val count = when (version) {
                LEGACY -> 4
                CHECKSUM -> 5
                VERSION -> 6
                ORDERED -> 7
                else -> return null
            }
            if (lines.size != count || lines.last().isNotEmpty()) return null
            val decoder = Base64.getDecoder()
            val entry = Entry(String(decoder.decode(lines[1]), Charsets.UTF_8),
                File(String(decoder.decode(lines[2]), Charsets.UTF_8)), if (version == ORDERED) lines[4] else null)
            // Compare the canonical bytes too. Reject lossy decoding, normalized paths,
            // changed selections, topics and folders. Never rewrite legacy state on read.
            // Recompute the folder witness, never trust a device/inode supplied by the saved text.
            val folder = if (version == VERSION || version == ORDERED)
                LocalExclusiveRename.folder(entry.saveDirectory.toPath()) ?: return null else null
            if (!encode(entry, version, folder).toByteArray(Charsets.UTF_8).contentEquals(bytes)) return null
            ReadRecord(entry, version, folder, bytes)
        } catch (_: Exception) { null }
    }

    private fun encode(entry: Entry, version: String, folder: LocalExclusiveRename.Folder?): String {
        val encoder = Base64.getEncoder()
        val body = version + "\n" +
            encoder.encodeToString(entry.magnet.toByteArray(Charsets.UTF_8)) + "\n" +
            encoder.encodeToString(entry.saveDirectory.path.toByteArray(Charsets.UTF_8)) + "\n" +
            (folder?.let { "${it.device}:${it.inode}\n" } ?: "") +
            (entry.orderId?.let { "$it\n" } ?: "")
        if (version == LEGACY) return body
        val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8))
        return body + encoder.encodeToString(digest) + "\n"
    }

    private fun file(dir: File, key: String) = File(dir, key + SUFFIX)

    private companion object {
        const val LEGACY = "chunks-pending-magnet-v1"
        const val CHECKSUM = "chunks-pending-magnet-v2"
        const val VERSION = "chunks-pending-magnet-v3"
        const val ORDERED = "chunks-pending-magnet-v4"
        val UUID_PATTERN = Regex("[0-9a-f]{32}")
        const val SUFFIX = ".magnet"
        const val MAX_BYTES = 64L * 1024
        val KEY = Regex("[0-9a-f]{40}")
    }
}
