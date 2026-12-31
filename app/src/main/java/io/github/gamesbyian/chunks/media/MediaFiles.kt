package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.storage.IndependentReadbackWitness
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import io.github.gamesbyian.chunks.l10n.tr

internal object MediaFiles {
    class UnconfirmedReplacement(cause: IOException) : IOException(cause)

    fun atomicWrite(file: File, text: String, durable: Boolean = true) =
        atomicWrite(file, text.toByteArray(Charsets.UTF_8), durable)

    fun atomicWrite(file: File, bytes: ByteArray, durable: Boolean = true) =
        atomicWrite(file, durable) { it.write(bytes) }

    fun writeVerified(file: File, bytes: ByteArray) = replace(file, durable = true, inspect = { path ->
        val verified = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
            IndependentReadbackWitness.matchesBytes(it, bytes)
        }
        if (!verified) throw IOException(tr("media.media_files.media_preferences_could_not_be_read_back",
            "Media preferences could not be read back"))
    }) { it.write(bytes) }

    fun atomicWrite(file: File, durable: Boolean = true, write: (OutputStream) -> Unit) =
        replace(file, durable, inspect = null, write = write)

    /** Replace within the same directory. Sync both staged bytes and the entry for retained decisions. */
    private fun replace(file: File, durable: Boolean, inspect: ((Path) -> Unit)?, write: (OutputStream) -> Unit) {
        val target = file.absoluteFile.toPath()
        val parent = target.parent
        Files.createDirectories(parent)
        val staged = Files.createTempFile(parent, ".media-", ".tmp")
        try {
            val directory = if (durable) FileChannel.open(parent, READ) else null
            directory.use {
                FileOutputStream(staged.toFile()).use { output ->
                    write(output)
                    if (durable) output.fd.sync()
                }
                inspect?.invoke(staged)
                Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
                try {
                    directory?.force(true)
                    inspect?.invoke(target)
                } catch (failure: IOException) {
                    throw UnconfirmedReplacement(failure)
                }
            }
        } finally {
            staged.toFile().delete()
        }
    }
}
