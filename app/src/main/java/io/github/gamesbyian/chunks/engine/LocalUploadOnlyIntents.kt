package io.github.gamesbyian.chunks.engine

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
    private val memory = ConcurrentHashMap.newKeySet<String>()

    val durable: Boolean get() = directory != null

    fun present(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return memory.contains(key)
        return try { file(dir, key).readText(Charsets.UTF_8) == VERSION } catch (_: Exception) { file(dir, key).exists() }
    }

    /** False when the choice could not be made durable; then nothing was recorded. */
    fun record(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return memory.add(key).let { true }
        val staged = File(dir, "$key.tmp")
        return try {
            dir.mkdirs()
            staged.delete()
            FileOutputStream(staged).use { out ->
                out.write(VERSION.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(staged.toPath(), file(dir, key).toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            syncDirectory(dir)
            present(key)
        } catch (_: Exception) {
            staged.delete()
            false
        }
    }

    /** False when the record could not be removed; then the choice is still in force. */
    fun clear(key: String): Boolean {
        require(KEY.matches(key))
        val dir = directory ?: return memory.remove(key).let { true }
        return try {
            Files.deleteIfExists(file(dir, key).toPath())
            syncDirectory(dir)
            !file(dir, key).exists()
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
