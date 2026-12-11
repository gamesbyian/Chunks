package io.github.gamesbyian.chunks.engine

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64

/**
 * A Local magnet Add that is still fetching its metadata. libtorrent has nothing restorable for such a
 * job (no info dictionary), so the engine never writes it to the resume store; without this record an
 * engine restart or process death before metadata arrived silently dropped the person's Add.
 *
 * Each record is the exact magnet text the person added (its trackers and BEP 53 `so=` selection
 * included) and the chosen save folder, written atomically and synced BEFORE the native Add. It is
 * deleted when a snapshot carrying the metadata is durably saved, or BEFORE a Remove is recorded, so a
 * crash never brings back a removed job. Kept in app-private engine state, like resume data, which
 * already holds the same trackers. Without engine state (tests, previews) nothing is recorded.
 */
internal class LocalPendingMagnets(private val directory: File?) {

    data class Entry(val magnet: String, val saveDirectory: File)

    val durable: Boolean get() = directory != null

    /** False when the record could not be made durable; then nothing was recorded. */
    fun record(key: String, magnet: String, saveDirectory: File): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return true
        val staged = File(dir, "$key.tmp")
        return try {
            dir.mkdirs()
            staged.delete()
            FileOutputStream(staged).use { out ->
                out.write(encode(Entry(magnet, saveDirectory)).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(staged.toPath(), file(dir, key).toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            syncDirectory(dir)
            read(file(dir, key)) == Entry(magnet, saveDirectory)
        } catch (_: Exception) {
            staged.delete()
            false
        }
    }

    fun present(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return false
        return file(dir, key).exists()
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
            .mapNotNull { f -> f.name.removeSuffix(SUFFIX).takeIf { KEY.matches(it) }?.let { it to read(f) } }
            .sortedBy { it.first }.toList()
    }

    private fun read(file: File): Entry? = try {
        if (file.length() > MAX_BYTES) null else {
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
