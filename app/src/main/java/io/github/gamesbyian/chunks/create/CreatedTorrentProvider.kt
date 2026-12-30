package io.github.gamesbyian.chunks.create

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.gamesbyian.chunks.storage.PinnedReadOnlyShare
import io.github.gamesbyian.chunks.storage.PrivateShareFiles
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/**
 * Read-only, non-exported provider for sharing a just-created .torrent file.
 * It serves only plain file names inside one cache folder, so a granted URI
 * can never reach any other file. Receivers get access per share only.
 */
class CreatedTorrentProvider : ContentProvider() {
    companion object {
        fun authority(context: Context) = context.packageName + ".created-torrents"
        fun folder(context: Context) = File(context.cacheDir, "created-torrents")

        /**
         * Each share creates a NEW owned cache object. Never truncate a prior
         * export or another file with the same requested name. Retain the
         * original file descriptor through the write and force content before
         * returning a URI; ambiguous failures leave a private orphan to review,
         * not a pathname-based cleanup that could destroy substituted bytes.
         */
        fun publish(context: Context, name: String, bytes: ByteArray): Uri {
            check(name.length in 9..220 && name.toByteArray(Charsets.UTF_8).size <= 230 &&
                name.endsWith(".torrent") &&
                !name.startsWith('.') && name.none { it == '/' || it == '\\' ||
                    it.isISOControl() }) { "Unsafe torrent share filename" }
            val path = PrivateShareFiles.prepare(folder(context))
            val stem = name.removeSuffix(".torrent")
            for (attempt in 1..1000) {
                val candidate = if (attempt == 1) name else "${stem} (${attempt}).torrent"
                val outputPath = path.resolve(candidate)
                val output = try {
                    FileChannel.open(outputPath, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                } catch (_: FileAlreadyExistsException) {
                    continue
                }
                output.use { PrivateShareFiles.writeAndSync(it, bytes) }
                PrivateShareFiles.syncDirectory(path)
                return PrivateShareFiles.uri(authority(context), candidate)
            }
            throw java.io.IOException("Could not reserve an exclusive share filename")
        }
    }

    private fun file(uri: Uri): File {
        val context = requireNotNull(context)
        return PrivateShareFiles.file(uri, authority(context), folder(context)) { it.endsWith(".torrent") }
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only")
        return PinnedReadOnlyShare.open(file(uri)).descriptor
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        return PinnedReadOnlyShare.open(file(uri)).query(projection)
    }

    override fun getType(uri: Uri) = "application/x-bittorrent"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
