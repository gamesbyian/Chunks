package io.github.gamesbyian.chunks.media.inspection

/**
 * Reads a completed local EPUB in place (it is a ZIP): the package document's title, first
 * creator and date, and the cover image it declares. Uses [ComicArchiveReader]'s bounded ZIP
 * access, so the same budgets and refusals apply. Never writes or changes the book.
 */
object EpubReader {
    private const val MAX_XML_BYTES = 512 * 1024
    private const val MAX_COVER_BYTES = 6 * 1024 * 1024

    fun read(source: MediaByteSource): EmbeddedMediaTags? = mediaObservation {
        val bounded = BudgetedMediaByteSource(source, ComicArchiveReader.READ_BUDGET)
        val entries = ComicArchiveReader.directory(bounded) ?: return@mediaObservation null
        fun entry(path: String) = entries.firstOrNull { it.name == path } ?: entries.firstOrNull { it.name.equals(path, ignoreCase = true) }
        val container = entry("META-INF/container.xml")?.let { ComicArchiveReader.data(bounded, it, MAX_XML_BYTES) }
            ?.toString(Charsets.UTF_8) ?: return@mediaObservation null
        val opfPath = Regex("full-path\\s*=\\s*\"([^\"]{1,300})\"").find(container)?.groupValues?.get(1) ?: return@mediaObservation null
        val opf = entry(opfPath)?.let { ComicArchiveReader.data(bounded, it, MAX_XML_BYTES) }?.toString(Charsets.UTF_8)
            ?: return@mediaObservation null
        val title = element(opf, "title")
        val creator = element(opf, "creator")
        val year = element(opf, "date")?.let { Regex("^(1[5-9]\\d{2}|2[01]\\d{2})").find(it)?.value?.toIntOrNull() }
        val href = coverHref(opf)
        val base = opfPath.substringBeforeLast('/', "")
        val coverPath = href?.let { resolve(base, it) }
        val cover = coverPath?.let { entry(it) }
        val ext = cover?.name?.substringAfterLast('.', "")?.lowercase()
        val picture = cover?.takeIf { ext in setOf("jpg", "jpeg", "png", "webp") }?.let { ComicArchiveReader.data(bounded, it, MAX_COVER_BYTES) }
        if (title == null && picture == null) return@mediaObservation null
        val isbn = Regex("<(?:dc:)?identifier(?:\\s[^>]*)?>([^<]{1,100})</(?:dc:)?identifier>").findAll(opf)
            .firstNotNullOfOrNull { io.github.gamesbyian.chunks.media.Isbn.normalize(it.groupValues[1].removePrefix("urn:isbn:")) }
        EmbeddedMediaTags(EmbeddedTagFormat.EPUB, title = title, artist = creator, album = title, year = year, isbn = isbn,
            picture = picture, pictureMime = picture?.let { if (ext == "jpg") "image/jpeg" else "image/$ext" })
    }

    /** First `dc:<name>` (or unprefixed) element's text, entity-decoded and bounded. */
    internal fun element(xml: String, name: String): String? =
        Regex("<(?:dc:)?$name(?:\\s[^>]*)?>([^<]{1,300})</(?:dc:)?$name>").find(xml)?.groupValues?.get(1)?.let(::decode)?.trim()?.ifEmpty { null }

    /** EPUB 3 `properties="cover-image"`, else EPUB 2 `<meta name="cover" content="id">` → manifest href. */
    internal fun coverHref(opf: String): String? {
        val items = Regex("<item\\s[^>]*>").findAll(opf).map { it.value }.toList()
        fun attr(tag: String, a: String) = Regex("\\s$a\\s*=\\s*\"([^\"]{1,300})\"").find(tag)?.groupValues?.get(1)
        items.firstOrNull { attr(it, "properties")?.split(' ')?.contains("cover-image") == true }?.let { return attr(it, "href")?.let(::decode) }
        val id = Regex("<meta\\s[^>]*>").findAll(opf).map { it.value }.firstOrNull { attr(it, "name") == "cover" }?.let { attr(it, "content") }
            ?: return null
        return items.firstOrNull { attr(it, "id") == id }?.let { attr(it, "href")?.let(::decode) }
    }

    /** Resolves a package-relative href; refuses escapes above the archive root. */
    internal fun resolve(base: String, href: String): String? {
        val parts = ArrayList<String>()
        for (p in ((if (base.isEmpty()) "" else "$base/") + java.net.URLDecoder.decode(href.substringBefore('#'), "UTF-8")).split('/')) when (p) {
            "", "." -> Unit
            ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.size - 1)
            else -> parts += p
        }
        return parts.joinToString("/").ifEmpty { null }
    }

    private fun decode(v: String) = v.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}
