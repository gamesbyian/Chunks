package io.github.gamesbyian.chunks.storage

import android.net.Uri
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import io.github.gamesbyian.chunks.l10n.tr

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
            tr("storage.private_share_files.cache_share_root_is_not_a_plain", "Cache share root is not a plain private directory")
        }
        if (created) syncDirectory(path.parent)
        return path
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
