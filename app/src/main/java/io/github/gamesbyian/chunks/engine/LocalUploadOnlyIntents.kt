package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * O216: the person's own per-transfer "upload only" choice, kept apart from libtorrent's
 * UPLOAD_MODE flag. The engine also sets that flag itself to hold magnets until their paths
 * are checked, and libtorrent can set it after a write failure, so the flag alone never says
 * who wants it. This record is the person's intent; the engine applies the flag from it.
 *
 * With engine state, each choice is one small file written atomically and synced before the
 * flag is set, and deleted only before the flag is cleared: a crash in between leaves the job
 * upload-only (the conservative side), never downloading against the choice. Without engine
 * state (tests, previews) the choice lives only in memory and is not kept after a restart.
 */
internal class LocalUploadOnlyIntents(private val directory: File?) {
    private val memory = ConcurrentHashMap<String, String>()

    val durable: Boolean get() = directory != null

    // One slot per native locator. An unreadable or foreign record keeps the
    // conservative download hold, but is never this transfer's switch to clear.
    private fun read(key: String): String? {
        require(KEY.matches(key))
        val dir = directory ?: return memory[key]
        val slot = file(dir, key).toPath()
        return try {
            if (Files.notExists(slot, java.nio.file.LinkOption.NOFOLLOW_LINKS)) null
            else if (!Files.isRegularFile(slot, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                Files.size(slot) !in 1L..160L) ""
            else Files.newInputStream(slot, java.nio.file.LinkOption.NOFOLLOW_LINKS).use {
                val bytes = ByteArray(161)
                var count = 0
                while (count < bytes.size) {
                    val n = it.read(bytes, count, bytes.size - count)
                    if (n < 0) break
                    if (n == 0) return ""
                    count += n
                }
                String(bytes, 0, count, Charsets.UTF_8)
            }
        } catch (_: Exception) { "" }
    }

    fun present(key: String): Boolean = read(key) != null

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
        when (chosen(identity)) {
            true -> return true
            null -> return false
            false -> Unit
        }
        val content = value(identity)
        val dir = directory ?: return memory.putIfAbsent(key, content) == null
        val staged = File(dir, "$key.tmp")
        return try {
            dir.mkdirs()
            staged.delete()
            FileOutputStream(staged).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(staged.toPath(), file(dir, key).toPath(), StandardCopyOption.ATOMIC_MOVE)
            syncDirectory(dir)
            chosen(identity) == true
        } catch (_: Exception) {
            staged.delete()
            false
        }
    }

    @Synchronized
    fun clear(identity: TorrentIdentity): Boolean {
        val key = identity.legacyLocator()
        when (chosen(identity)) {
            false -> return true
            null -> return false
            true -> Unit
        }
        val dir = directory ?: return memory.remove(key, value(identity))
        return try {
            Files.delete(file(dir, key).toPath())
            syncDirectory(dir)
            !present(key)
        } catch (_: Exception) { false }
    }

    private fun syncDirectory(dir: File) {
        try { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } } catch (_: Exception) { }
    }

    private fun file(dir: File, key: String) = File(dir, "$key.upload-only")

    private companion object {
        const val VERSION = "chunks-upload-only-v1\n"
        val KEY = Regex("[0-9a-f]{40}")
    }
}
