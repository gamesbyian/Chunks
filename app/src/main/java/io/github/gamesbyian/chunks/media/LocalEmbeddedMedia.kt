package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.ComicArchiveReader
import io.github.gamesbyian.chunks.media.inspection.EmbeddedMediaTags
import io.github.gamesbyian.chunks.media.inspection.EmbeddedTagReader
import io.github.gamesbyian.chunks.media.inspection.EpubReader
import io.github.gamesbyian.chunks.media.inspection.MatroskaAttachmentReader
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource

/** Separate parser choices share the same priority and dispatch decision. */
internal enum class LocalEmbeddedMedia {
    AUDIO, COMIC, BOOK, MATROSKA, M4V;

    fun read(source: MediaByteSource): EmbeddedMediaTags? = when (this) {
        AUDIO -> EmbeddedTagReader.read(source)
        COMIC -> ComicArchiveReader.read(source)
        BOOK -> EpubReader.read(source)
        MATROSKA -> MatroskaAttachmentReader.read(source)
        // A video's tags cannot identify an album.
        M4V -> EmbeddedTagReader.read(source)?.takeIf { it.picture != null }?.let {
            EmbeddedMediaTags(it.format, title = it.title, picture = it.picture, pictureMime = it.pictureMime, video = true)
        }
    }
}

internal fun pickEmbeddedMediaFile(files: List<MediaFileHint>): Pair<MediaFileHint, LocalEmbeddedMedia>? {
    var bestFile: MediaFileHint? = null
    var bestFormat: LocalEmbeddedMedia? = null
    var bestDepth = Int.MAX_VALUE
    for (file in files) {
        val format = when (file.path.substringAfterLast('.').lowercase()) {
            "mp3", "flac", "m4a", "m4b", "mp4", "aac", "ogg", "opus", "oga" -> LocalEmbeddedMedia.AUDIO
            "cbz" -> LocalEmbeddedMedia.COMIC
            "epub" -> LocalEmbeddedMedia.BOOK
            "mkv" -> LocalEmbeddedMedia.MATROSKA
            "m4v" -> LocalEmbeddedMedia.M4V
            else -> continue
        }
        val previous = bestFile
        val previousFormat = bestFormat
        if (previousFormat != null && format > previousFormat) continue
        val depth = file.path.count { it == '/' }
        if (format == previousFormat && previous != null &&
            (depth > bestDepth || depth == bestDepth && file.path >= previous.path)) continue
        bestFile = file
        bestFormat = format
        bestDepth = depth
    }
    return bestFile?.let { it to checkNotNull(bestFormat) }
}
