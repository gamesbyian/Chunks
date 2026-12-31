package io.github.gamesbyian.chunks.engine

import android.os.Build
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import io.github.gamesbyian.chunks.l10n.tr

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

/**
 * A folder of one transfer as displayed before the person confirms its rename: every regular file
 * in it is a reviewed, complete file of [owner]. A folder that also holds anything else is refused.
 */
internal class LocalRenameFolderSource private constructor(
    val owner: LocalFolderOwner, val path: String, val parent: LocalExclusiveRename.Folder,
    val folder: LocalExclusiveRename.Folder, val files: List<LocalRenameSource>
) {
    override fun toString() = "Reviewed Local folder rename source"

    companion object {
        const val MAX_FILES = 1_000
        val STRANGER: String get() = tr("engine.local_rename_source.the_folder_also_holds_files_that_are",
            "The folder also holds files that are not part of this transfer")

        /** [files] are all of the transfer's files under [path]. Returns the review or why there is none. */
        fun capture(owner: LocalFolderOwner, path: String, files: List<LocalTransferFile>): Pair<LocalRenameFolderSource?, String?> {
            if (files.isEmpty() || files.size > MAX_FILES || files.any { !it.path.startsWith("$path/") })
                return null to tr("engine.local_rename_source.choose_a_folder_with_up_to_files",
                    "Choose a folder with up to {maxFILES} files of this transfer",
                    MAX_FILES)
            val root = File(owner.place).toPath()
            val real = LocalExclusiveRename.exactFolder(root, path) ?: return null to tr("engine.local_rename_source.the_folder_cannot_be_confirmed",
                "The folder cannot be confirmed")
            val folder = LocalExclusiveRename.folder(real) ?: return null to tr("engine.local_rename_source.the_folder_cannot_be_confirmed",
                "The folder cannot be confirmed")
            val parent = real.parent?.let(LocalExclusiveRename::folder) ?: return null to tr("engine.local_rename_source.the_folder_cannot_be_confirmed",
                "The folder cannot be confirmed")
            val sources = files.map { file ->
                LocalRenameSource.capture(owner, file)
                    ?: return null to tr("engine.local_rename_source.a_file_in_the_folder_is_unavailable",
                        "A file in the folder is unavailable or has shared backing")
            }
            if (!holdsOnly(root, path, files.mapTo(HashSet()) { it.path })) return null to STRANGER
            return LocalRenameFolderSource(owner, path, parent, folder, sources) to null
        }

        /** True only when every entry below [path] was read and each non-folder is one of [known]. */
        fun holdsOnly(root: Path, path: String, known: Set<String>): Boolean = try {
            var seen = 0
            Files.walk(root.resolve(path)).use { walk ->
                walk.allMatch { entry ->
                    ++seen <= 4 * MAX_FILES && (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) ||
                        Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) && root.relativize(entry).joinToString("/") in known)
                }
            }
        } catch (_: Exception) { false }
    }
}

/** What a rename changes: the names of [files], or the name of the [folder] that holds all of them. */
internal class LocalRenameRequest(
    val files: List<Pair<LocalRenameSource, String>>, val folder: LocalRenameFolderSource? = null, folderName: String = ""
) {
    /** The folder's path after the rename; empty for a rename of files. */
    val target: String = folder?.path?.let { it.dropLast(it.substringAfterLast('/').length) + folderName }.orEmpty()

    fun renamed(from: String, name: String): String = when {
        folder != null -> target + from.removePrefix(folder.path)
        else -> from.dropLast(from.substringAfterLast('/').length) + name
    }
}
