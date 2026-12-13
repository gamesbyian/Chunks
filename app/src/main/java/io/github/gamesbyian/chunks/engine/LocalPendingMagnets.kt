package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.nio.file.StandardOpenOption
import java.util.Base64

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
internal class LocalPendingMagnets(private val directory: File?) {

    data class Entry(val magnet: String, val saveDirectory: File) {
        override fun toString() = "Pending magnet"
    }

    val durable: Boolean get() = directory != null

    /** An incomplete record is preserved for recovery and cannot authorize native Add. */
    fun record(key: String, magnet: String, saveDirectory: File): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return true
        val entry = Entry(magnet, saveDirectory)
        if (entry.topics(key) == null) return false
        val bytes = encode(entry).toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return false
        val destination = file(dir, key)
        return try {
            dir.mkdirs()
            // Android may deny hard links even in private storage. As with the resume
            // event store, a single CREATE_NEW descriptor never opens an existing intent.
            // The final newline is the commit marker. A torn record fails closed.
            FileChannel.open(destination.toPath(), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { out ->
                val body = ByteBuffer.wrap(bytes, 0, bytes.size - 1)
                while (body.hasRemaining()) if (out.write(body) <= 0) return false
                out.force(true)
                if (out.write(ByteBuffer.wrap(bytes, bytes.size - 1, 1)) != 1) return false
                out.force(true)
            }
            syncDirectory(dir)
            read(destination) == entry
        } catch (_: Exception) { false }
    }

    fun present(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return false
        return !Files.notExists(file(dir, key).toPath(), LinkOption.NOFOLLOW_LINKS)
    }

    private fun Entry.topics(key: String): TorrentMagnetTopics? = try {
        TorrentMagnetTopics.parse(magnet).takeIf { it.btih == key && saveDirectory.isAbsolute }
    } catch (_: IllegalArgumentException) { null }

    /** A matching locator alone never retires a pending intent after restore or save. */
    fun clearMatching(key: String, observed: TorrentIdentity, place: File): Boolean {
        if (!present(key)) return true
        val entry = read(file(requireNotNull(directory), key)) ?: return false
        if (entry.saveDirectory != place || entry.topics(key)?.matches(observed) != true) return false
        return clear(key)
    }

    /** False when the record could not be removed; then it would come back after a restart. */
    fun clear(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return true
        return try {
            Files.deleteIfExists(file(dir, key).toPath())
            syncDirectory(dir)
            !file(dir, key).exists()
        } catch (_: Exception) { false }
    }

    /**
     * Every record, sorted by infohash. An unreadable record is listed with a null entry so the caller
     * reports it; it is never deleted here.
     */
    fun all(): List<Pair<String, Entry?>> {
        val dir = directory ?: return emptyList()
        val files = dir.listFiles() ?: return emptyList()
        return files.asSequence().filter { it.isFile && it.name.endsWith(SUFFIX) }
            .mapNotNull { f ->
                val key = f.name.removeSuffix(SUFFIX).takeIf(KEY::matches) ?: return@mapNotNull null
                key to read(f)?.takeIf { it.topics(key) != null }
            }
            .sortedBy { it.first }.toList()
    }

    private fun read(file: File): Entry? = try {
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() > MAX_BYTES) null else {
            val lines = file.readText(Charsets.UTF_8).split('\n')
            if (lines.size != 4 || lines[0] != VERSION || lines[3].isNotEmpty()) null else {
                val decoder = Base64.getDecoder()
                Entry(String(decoder.decode(lines[1]), Charsets.UTF_8),
                    File(String(decoder.decode(lines[2]), Charsets.UTF_8)))
            }
        }
    } catch (_: Exception) { null }

    private fun encode(entry: Entry): String {
        val encoder = Base64.getEncoder()
        return VERSION + "\n" + encoder.encodeToString(entry.magnet.toByteArray(Charsets.UTF_8)) + "\n" +
            encoder.encodeToString(entry.saveDirectory.path.toByteArray(Charsets.UTF_8)) + "\n"
    }

    private fun syncDirectory(dir: File) {
        try { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } } catch (_: Exception) { }
    }

    private fun file(dir: File, key: String) = File(dir, key + SUFFIX)

    private companion object {
        const val VERSION = "chunks-pending-magnet-v1"
        const val SUFFIX = ".magnet"
        const val MAX_BYTES = 64L * 1024
        val KEY = Regex("[0-9a-f]{40}")
    }
}
