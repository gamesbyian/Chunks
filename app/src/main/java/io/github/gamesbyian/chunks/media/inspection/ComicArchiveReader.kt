package io.github.gamesbyian.chunks.media.inspection

import io.github.gamesbyian.chunks.model.compareNaturalPathRuns

/**
 * Reads a completed local comic book archive (.cbz, a ZIP) without extracting it: the
 * ComicInfo.xml facts (series, issue number, year, writer) and the first page image as the
 * embedded cover. Bounded reads only; ZIP64, encryption and unknown compression are refused.
 * Never writes or changes the archive.
 */
object ComicArchiveReader {
    private const val MAX_INFO_BYTES = 256 * 1024
    private const val MAX_COVER_BYTES = 6 * 1024 * 1024
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp")
    private val issueNumber = Regex("^\\d{1,5}")
    private val infoFields = listOf("Series", "Number", "Volume", "Year", "Writer", "Title", "Publisher")
        .associateWith { field -> Regex("<$field>([^<]{1,300})</$field>") }

    fun read(source: MediaByteSource): EmbeddedMediaTags? = mediaObservation {
        val archive = BoundedMediaZip(source)
        val directory = archive.directory() ?: return@mediaObservation null
        var metadata: BoundedMediaZip.Entry? = null
        var cover: BoundedMediaZip.Entry? = null
        var bestName = ""
        directory.visit { entry ->
            val name = entry.name
            if (metadata == null && name.substringAfterLast('/').equals("ComicInfo.xml", ignoreCase = true))
                metadata = entry
            if (name.substringAfterLast('.', "").lowercase() in imageExtensions && visible(name)) {
                val normalized = name.lowercase()
                if (cover == null || compareNaturalPathRuns(normalized, bestName) < 0) {
                    cover = entry
                    bestName = normalized
                }
            }
        }
        val info = metadata?.let { archive.read(it, MAX_INFO_BYTES) }?.toString(Charsets.UTF_8)
        val picture = cover?.let { archive.read(it, MAX_COVER_BYTES) }
        val mime = cover?.name?.substringAfterLast('.')?.lowercase()?.let { if (it == "jpg") "image/jpeg" else "image/$it" }
        val fields = info?.let(::comicInfo) ?: emptyMap()
        if (fields.isEmpty() && picture == null) return@mediaObservation null
        EmbeddedMediaTags(EmbeddedTagFormat.COMIC_INFO, title = fields["Title"], artist = fields["Writer"]?.substringBefore(',')?.trim(),
            album = fields["Series"], year = fields["Year"]?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2200 },
            track = fields["Number"]?.let { issueNumber.find(it.trim())?.value?.toIntOrNull() },
            picture = picture, pictureMime = mime.takeIf { picture != null })
    }

    private fun visible(name: String) = name.splitToSequence('/').none { it.startsWith(".") || it == "__MACOSX" }

    /** Simple ComicInfo field extraction; values are entity-decoded and length-bounded. */
    internal fun comicInfo(xml: String): Map<String, String> = buildMap {
        for ((field, pattern) in infoFields) {
            val value = pattern.find(xml)?.groupValues?.get(1)?.let(::decodeArchiveXmlText)?.trim()
            if (!value.isNullOrEmpty()) put(field, value)
        }
    }
}
