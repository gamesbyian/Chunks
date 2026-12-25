package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication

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
        val alike = named.groupBy { it.outputPath.substringAfterLast('/').lowercase() }
        val names = named.associate { file ->
            val leaf = file.outputPath.substringAfterLast('/')
            file.outputPath to RemoteFileSave.downloadsName(
                if (alike.getValue(leaf.lowercase()).size == 1) leaf else file.outputPath.replace("/", " - "))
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
        else "The copies need ${Units.bytes(bytes)} and this device has ${Units.bytes(free)} free. Nothing was copied."
}
