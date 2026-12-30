package io.github.gamesbyian.chunks.media.inspection

/**
 * Reads a completed local EPUB in place (it is a ZIP): the package document's title, first
 * creator and date, and the cover image it declares. Uses [ComicArchiveReader]'s bounded ZIP
 * access, so the same budgets and refusals apply. Never writes or changes the book.
 */
object EpubReader {
    private const val MAX_XML_BYTES = 512 * 1024
    private const val MAX_COVER_BYTES = 6 * 1024 * 1024

    private val rootPath = Regex("full-path\\s*=\\s*\"([^\"]{1,300})\"")
    private val yearPrefix = Regex("^(1[5-9]\\d{2}|2[01]\\d{2})")
    private val identifier = Regex("<(?:dc:)?identifier(?:\\s[^>]*)?>([^<]{1,100})</(?:dc:)?identifier>")
    private val titleField = field("title")
    private val creatorField = field("creator")
    private val dateField = field("date")
    private val itemsPattern = Regex("<item\\s[^>]*>")
    private val metadataPattern = Regex("<meta\\s[^>]*>")
    private val href = attribute("href")
    private val properties = attribute("properties")
    private val id = attribute("id")
    private val name = attribute("name")
    private val content = attribute("content")
    private val coverExtensions = setOf("jpg", "jpeg", "png", "webp")

    fun read(source: MediaByteSource): EmbeddedMediaTags? = mediaObservation {
        val bounded = BudgetedMediaByteSource(source, ComicArchiveReader.READ_BUDGET)
        val entries = ComicArchiveReader.directory(bounded) ?: return@mediaObservation null
        fun entry(path: String) = entries.firstOrNull { it.name == path } ?: entries.firstOrNull { it.name.equals(path, ignoreCase = true) }
        val container = entry("META-INF/container.xml")?.let { ComicArchiveReader.data(bounded, it, MAX_XML_BYTES) }
            ?.toString(Charsets.UTF_8) ?: return@mediaObservation null
        val opfPath = rootPath.find(container)?.groupValues?.get(1) ?: return@mediaObservation null
        val opf = entry(opfPath)?.let { ComicArchiveReader.data(bounded, it, MAX_XML_BYTES) }?.toString(Charsets.UTF_8)
            ?: return@mediaObservation null
        val title = element(opf, titleField)
        val creator = element(opf, creatorField)
        val year = element(opf, dateField)?.let { yearPrefix.find(it)?.value?.toIntOrNull() }
        val href = coverHref(opf)
        val base = opfPath.substringBeforeLast('/', "")
        val coverPath = href?.let { resolve(base, it) }
        val cover = coverPath?.let { entry(it) }
        val ext = cover?.name?.substringAfterLast('.', "")?.lowercase()
        val picture = cover?.takeIf { ext in coverExtensions }?.let { ComicArchiveReader.data(bounded, it, MAX_COVER_BYTES) }
        if (title == null && picture == null) return@mediaObservation null
        val isbn = identifier.findAll(opf)
            .firstNotNullOfOrNull { io.github.gamesbyian.chunks.media.Isbn.normalize(it.groupValues[1].removePrefix("urn:isbn:")) }
        EmbeddedMediaTags(EmbeddedTagFormat.EPUB, title = title, artist = creator, album = title, year = year, isbn = isbn,
            picture = picture, pictureMime = picture?.let { if (ext == "jpg") "image/jpeg" else "image/$ext" })
    }

    private fun field(name: String) = Regex("<(?:dc:)?$name(?:\\s[^>]*)?>([^<]{1,300})</(?:dc:)?$name>")
    private fun attribute(name: String) = Regex("\\s$name\\s*=\\s*\"([^\"]{1,300})\"")
    private fun text(pattern: Regex, value: String): String? = pattern.find(value)?.groupValues?.get(1)

    /** First Dublin Core or unprefixed field, entity-decoded and bounded. */
    private fun element(xml: String, pattern: Regex): String? =
        text(pattern, xml)?.let(::decodeArchiveXmlText)?.trim()?.ifEmpty { null }

    /** EPUB 3 cover-image has precedence over the EPUB 2 meta-to-manifest reference. */
    internal fun coverHref(opf: String): String? {
        val items = itemsPattern.findAll(opf).map { it.value }
        items.firstOrNull { text(properties, it)?.split(' ')?.contains("cover-image") == true }
            ?.let { return text(href, it)?.let(::decodeArchiveXmlText) }
        val coverId = metadataPattern.findAll(opf).map { it.value }.firstOrNull { text(name, it) == "cover" }
            ?.let { text(content, it) } ?: return null
        return items.firstOrNull { text(id, it) == coverId }?.let { text(href, it)?.let(::decodeArchiveXmlText) }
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
}
