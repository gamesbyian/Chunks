package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.storage.PrivateStateFileReader

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * O216: the person's own per-transfer "upload only" choice, kept apart from libtorrent's
 * UPLOAD_MODE flag. The engine also sets that flag itself to hold magnets until their paths
 * are checked, and libtorrent can set it after a write failure, so the flag alone never says
 * who wants it. This record is the person's intent; the engine applies the flag from it.
 *
 * With engine state, each choice is one small exclusively created file synced before the
 * flag is set, and deleted only before the flag is cleared: a crash in between leaves the job
 * upload-only (the conservative side), never downloading against the choice. Without engine
 * state (tests, previews) the choice lives only in memory and is not kept after a restart.
 */
internal class LocalUploadOnlyIntents(
    private val directory: File?,
    private val sync: (File) -> Unit = { LocalResumeEventStore.syncParent(it) }
) {
    private val memory = ConcurrentHashMap<String, String>()

    val durable: Boolean get() = directory != null

    // One slot per native locator. An unreadable or foreign record keeps the
    // conservative download hold, but is never this transfer's switch to clear.
    private fun read(key: String): String? {
        require(KEY.matches(key))
        val dir = directory ?: return memory[key]
        val slot = file(dir, key)
        return try {
            if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) return null
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return ""
            if (Files.notExists(slot.toPath(), NOFOLLOW_LINKS)) null
            else PrivateStateFileReader.read(slot, MAX_BYTES)?.toString(Charsets.UTF_8).orEmpty()
        } catch (_: Exception) { "" }
    }

    fun present(key: String): Boolean = read(key) != null

    /**
     * The locators that have a record now, read in one look, so that a whole list does not open a file for every row.
     * Null when the folder cannot be listed. A listed locator still needs [chosen] to prove whose record it is.
     */
    fun recorded(): Set<String>? {
        val dir = directory ?: return memory.keys.toSet()
        return try {
            if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) emptySet()
            else if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) null
            else dir.list()?.mapTo(HashSet()) { it.removeSuffix(SUFFIX) }
        } catch (_: Exception) { null }
    }

    private fun value(identity: TorrentIdentity) =
        if (identity.v2 == null) VERSION else "chunks-upload-only-v2 " + identity.encode() + "\n"

    /** Null means there is a hold whose exact owner cannot be proven. */
    fun chosen(identity: TorrentIdentity): Boolean? {
        val current = read(identity.legacyLocator()) ?: return false
        return true.takeIf { current == value(identity) }
    }

    fun record(key: String) = record(TorrentIdentity(key, null))

    @Synchronized
    fun record(identity: TorrentIdentity): Boolean {
        val key = identity.legacyLocator()
        val existing = chosen(identity) ?: return false
        val content = value(identity)
        val dir = directory ?: return existing || memory.putIfAbsent(key, content) == null
        return try {
            if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(dir.toPath())
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return false
            sync(requireNotNull(dir.parentFile))
            val path = file(dir, key).toPath()
            if (!existing) {
                // A torn marker remains an unowned hold. Never replace another writer or clean up its path.
                FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { out ->
                    val bytes = ByteBuffer.wrap(content.toByteArray(Charsets.UTF_8))
                    while (bytes.hasRemaining()) if (out.write(bytes) <= 0) return false
                    out.force(true)
                }
            } else {
                // Explicit re-confirmation after an uncertain sync must establish durability too.
                FileChannel.open(path, StandardOpenOption.READ, NOFOLLOW_LINKS).use { it.force(true) }
            }
            sync(dir)
            chosen(identity) == true
        } catch (_: Exception) { false }
    }

    @Synchronized
    fun clear(identity: TorrentIdentity): Boolean {
        val key = identity.legacyLocator()
        when (chosen(identity)) {
            false -> return try {
                val dir = directory ?: return true
                if (!Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) sync(dir)
                !present(key)
            } catch (_: Exception) { false }
            null -> return false
            true -> Unit
        }
        val dir = directory ?: return memory.remove(key, value(identity))
        return try {
            Files.delete(file(dir, key).toPath())
            sync(dir)
            !present(key)
        } catch (_: Exception) { false }
    }

    private fun file(dir: File, key: String) = File(dir, key + SUFFIX)

    private companion object {
        const val SUFFIX = ".upload-only"
        const val MAX_BYTES = 160L
        const val VERSION = "chunks-upload-only-v1\n"
        val KEY = Regex("[0-9a-f]{40}")
    }
}
