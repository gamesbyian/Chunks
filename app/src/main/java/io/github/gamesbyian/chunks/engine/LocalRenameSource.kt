package io.github.gamesbyian.chunks.engine

import android.os.Build
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant

/** The file displayed before the person confirms a rename. Ephemeral, never a
 * recovery instruction. The stopped piece check still owns byte verification. */
internal class LocalRenameSource private constructor(
    val owner: LocalFolderOwner,
    val index: Int,
    val path: String,
    val folder: LocalExclusiveRename.Folder,
    val observed: LocalExclusiveRename.Observed,
    val changed: Instant
) {
    override fun toString() = "Reviewed Local rename source"

    companion object {
        fun changeTime(path: Path): Instant? = try {
            if (Build.VERSION.SDK_INT == 0)
                (Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS) as FileTime).toInstant()
            else Os.lstat(path.toString()).st_ctim.let { Instant.ofEpochSecond(it.tv_sec, it.tv_nsec) }
        } catch (_: Exception) { null }

        fun capture(owner: LocalFolderOwner, file: LocalTransferFile): LocalRenameSource? {
            if (owner.token.isBlank() || file.index < 0 || file.sizeBytes <= 0 ||
                file.path.split('/').any { it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it }) return null
            val dir = file.path.substringBeforeLast('/', "")
            val root = File(owner.place).toPath()
            val parent = LocalExclusiveRename.exactFolder(root, dir) ?: return null
            val folder = LocalExclusiveRename.folder(parent) ?: return null
            val source = parent.resolve(file.path.substringAfterLast('/'))
            val stamp = changeTime(source) ?: return null
            val observed = LocalExclusiveRename.observe(source) ?: return null
            if (observed.links != 1 || observed.identity.backing.size != file.sizeBytes ||
                changeTime(source) != stamp || LocalExclusiveRename.exactFolder(root, dir, folder) != parent) return null
            return LocalRenameSource(owner, file.index, file.path, folder, observed, stamp)
        }
    }
}

/** One file of a rename about to start: its durable intent, reviewed observation and change time. */
internal class LocalRenameMove(
    val entry: LocalRenameJournal.Entry, val observed: LocalExclusiveRename.Observed, val changed: Instant
)
