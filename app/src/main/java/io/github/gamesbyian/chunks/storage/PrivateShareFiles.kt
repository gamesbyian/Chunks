package io.github.gamesbyian.chunks.storage

import android.net.Uri
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Common filesystem and URI operations for non-exported app-private cache shares. */
internal object PrivateShareFiles {
    fun prepare(folder: File): Path {
        val path = folder.toPath()
        val created = try {
            Files.createDirectory(path)
            true
        } catch (_: FileAlreadyExistsException) {
            false
        }
        check(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            "Cache share root is not a plain private directory"
        }
        if (created) syncDirectory(path.parent)
        return path
    }

    /** Write through the caller's exclusively created descriptor. */
    fun writeAndSync(channel: FileChannel, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) <= 0) throw IOException("Share write made no progress")
        }
        channel.force(true)
    }

    fun syncDirectory(path: Path) {
        FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
    }

    fun uri(authority: String, name: String): Uri =
        Uri.Builder().scheme("content").authority(authority).appendPath(name).build()

    /** The returned file still requires descriptor validation before it can be served. */
    fun file(uri: Uri, authority: String, folder: File, permitsName: (String) -> Boolean): File {
        val name = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        if (uri.scheme != "content" || uri.authority != authority || uri.query != null ||
            uri.fragment != null || !permitsName(name)) throw FileNotFoundException()
        val file = File(folder, name)
        if (file.parentFile != folder || !Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS))
            throw FileNotFoundException()
        return file
    }
}
