package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.l10n.tr

/** What each completed file would be called in the one Downloads folder that all copies share. */
internal object LocalDownloadsCopyNames {
    private const val MAX_PATH = 512
    private const val SPACE_MARGIN = 64L * 1024 * 1024

    /**
     * A name for every file: its own, or its folders and name when another file has the same one. Where Downloads would
     * not keep that name or type, the plain name that every other copy uses. Empty files and unreadable paths are missing.
     */
    fun plan(files: List<LibraryCopyFile>): Map<String, String> {
        val named = files.filter { file ->
            file.sizeBytes in 1L..OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES && file.outputPath.length <= MAX_PATH &&
                file.outputPath.none { it.isISOControl() || it.category == CharCategory.FORMAT || it == '\\' }
        }
        return planPaths(named.map { it.outputPath })
    }

    /** The same for the paths of an archive's files. */
    fun planPaths(paths: List<String>): Map<String, String> {
        val alike = paths.groupingBy { it.substringAfterLast('/').lowercase() }.eachCount()
        val names = paths.associateWith { path ->
            val leaf = path.substringAfterLast('/')
            RemoteFileSave.downloadsName(if (alike.getValue(leaf.lowercase()) == 1) leaf else path.replace("/", " - "))
        }.filterValues { OwnedMediaStoreDocumentPublication.zipMemberMime(it) != null }
        val taken = names.values.groupingBy { it.lowercase() }.eachCount()
        return names.filterValues { taken.getValue(it.lowercase()) == 1 }
    }

    /** Null when [bytes] fit, or when the free space is not known. */
    fun shortage(context: Context, bytes: Long): String? {
        val free = try { context.getExternalFilesDir(null)?.usableSpace } catch (_: Exception) { null }
        return shortage(free?.takeIf { it > 0 }, bytes)
    }

    fun shortage(free: Long?, bytes: Long): String? = if (free == null || bytes <= free - SPACE_MARGIN) null
        else tr("local_downloads_copy_names.the_copies_need_and_this_device_has",
            "The copies need {bytes} and this device has {free} free. Nothing was copied.",
            Units.bytes(bytes), Units.bytes(free))
}
