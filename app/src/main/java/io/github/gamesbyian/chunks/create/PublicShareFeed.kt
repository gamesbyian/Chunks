package io.github.gamesbyian.chunks.create

import android.content.Context
import android.util.AtomicFile
import android.util.Xml
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Only reviewed public Create results enter this draft. The feed never reads transfer inventory. */
internal object PublicShareFeed {
    const val MAX_ENTRIES = 40
    const val FILE_NAME = "chunks-public-shares.atom"
    const val MIME = "application/atom+xml"
    private const val ATOM = "http://www.w3.org/2005/Atom"
    private const val TITLE = "Chunks public shares"
    private val hash = Regex("[0-9a-f]{40}")
    private val spaces = Regex("\\s+")

    data class Entry(val infoHash: String, val title: String, val sizeBytes: Long) {
        init {
            require(hash.matches(infoHash) && title.length in 1..300 && title == normalizedTitle(title) &&
                title.codePoints().allMatch { it >= 0x20 && it !in 0x7f..0x9f && it !in 0xD800..0xDFFF && it !in 0xFFFE..0xFFFF } &&
                sizeBytes > 0L)
        }

        val magnet: String get() = "magnet:?xt=urn:btih:$infoHash"
        val id: String get() = "urn:btih:$infoHash"
    }

    data class Item(val entry: Entry, val changedAt: Instant)
    data class Draft(val id: UUID, val changedAt: Instant, val items: List<Item>) {
        init {
            require(items.size <= MAX_ENTRIES && items.map { it.entry.id }.distinct().size == items.size &&
                items.all { it.changedAt <= changedAt })
        }
    }

    fun fromCreated(result: TorrentMetainfoBuilder.Result): Entry? = runCatching {
        val parsed = TorrentMetainfoReader.reviewForAdd(result.torrent)
        val bytes = parsed.sizeBytes - parsed.files.filter { it.padding }.sumOf { it.sizeBytes }
        require(result.magnet != null && !parsed.isPrivate && parsed.v2InfoHash == null &&
            parsed.infoHashV1 == result.infoHashV1 && bytes == result.totalBytes)
        // The input magnet and all of its optional parameters stay out of feed storage and output.
        Entry(parsed.infoHashV1, normalizedTitle(parsed.name), bytes)
    }.getOrNull()

    fun encode(draft: Draft): ByteArray {
        val output = ByteArrayOutputStream()
        val xml = Xml.newSerializer().apply {
            setOutput(output, "UTF-8")
            startDocument("UTF-8", null)
            setPrefix("", ATOM)
            startTag(ATOM, "feed")
        }
        fun field(name: String, text: String) {
            xml.startTag(ATOM, name).text(text).endTag(ATOM, name)
        }
        field("id", "urn:uuid:${draft.id}")
        field("title", TITLE)
        field("updated", draft.changedAt.toString())
        xml.startTag(ATOM, "author")
        field("name", "Chunks")
        xml.endTag(ATOM, "author")
        xml.startTag(ATOM, "generator").attribute(null, "version", "1").text("Chunks").endTag(ATOM, "generator")
        for (item in draft.items) {
            val entry = item.entry
            xml.startTag(ATOM, "entry")
            field("id", entry.id)
            field("title", entry.title)
            field("updated", item.changedAt.toString())
            field("summary", "${entry.sizeBytes} bytes")
            xml.startTag(ATOM, "link").attribute(null, "rel", "alternate")
                .attribute(null, "href", entry.magnet).endTag(ATOM, "link")
            xml.endTag(ATOM, "entry")
        }
        xml.endTag(ATOM, "feed")
        xml.endDocument()
        return output.toByteArray()
    }

    private fun normalizedTitle(value: String) = value.trim().replace(spaces, " ")
}

internal class PublicShareFeedStore(context: Context) {
    sealed interface Read {
        data class Ready(val draft: PublicShareFeed.Draft?) : Read
        data object Unavailable : Read
    }

    private val file = AtomicFile(File(context.applicationContext.filesDir, "create-public-feed-v1.json"))

    fun read(): Read = synchronized(lock) {
        try {
            file.openRead().use { input ->
                val size = input.channel.size()
                require(size in 1..MAX_BYTES)
                val bytes = ByteArray(size.toInt())
                val stream = DataInputStream(input)
                stream.readFully(bytes)
                require(stream.read() == -1)
                Read.Ready(decode(JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))))
            }
        } catch (_: FileNotFoundException) {
            if (Files.notExists(file.baseFile.toPath())) Read.Ready(null) else Read.Unavailable
        } catch (_: Exception) {
            Read.Unavailable
        }
    }

    fun add(expected: Read.Ready, entry: PublicShareFeed.Entry, current: () -> Boolean): Boolean =
        change(expected, current) { items, now ->
            if (items.any { it.entry.id == entry.id } || items.size == PublicShareFeed.MAX_ENTRIES) return@change null
            items + PublicShareFeed.Item(entry, now)
        }

    fun remove(expected: Read.Ready, id: String, current: () -> Boolean): Boolean =
        change(expected, current) { items, _ -> items.filterNot { it.entry.id == id }.takeIf { it.size < items.size } }

    private fun change(expected: Read.Ready, current: () -> Boolean,
                       edit: (List<PublicShareFeed.Item>, Instant) -> List<PublicShareFeed.Item>?): Boolean = synchronized(lock) {
        if (read() != expected || !current()) return false
        val previous = expected.draft
        val now = Instant.now().let { wall -> previous?.changedAt?.plusMillis(1)?.let { maxOf(it, wall) } ?: wall }
        val items = edit(previous?.items.orEmpty(), now) ?: return false
        val draft = PublicShareFeed.Draft(previous?.id ?: UUID.randomUUID(), now, items)
        val bytes = encode(draft).toString().encodeToByteArray()
        if (bytes.size > MAX_BYTES || !current()) return false
        val out = try { file.startWrite() } catch (_: Exception) { return false }
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (_: Exception) {
            file.failWrite(out)
            return false
        }
        read() == Read.Ready(draft)
    }

    private fun encode(draft: PublicShareFeed.Draft): JSONObject = JSONObject()
        .put("version", 1).put("id", draft.id.toString()).put("updated", draft.changedAt.toString())
        .put("items", JSONArray().apply {
            for ((entry, changedAt) in draft.items) put(JSONObject().put("hash", entry.infoHash)
                .put("title", entry.title).put("size", entry.sizeBytes).put("updated", changedAt.toString()))
        })

    private fun decode(objectValue: JSONObject): PublicShareFeed.Draft {
        require(objectValue.length() == 4 && objectValue.get("version") == 1)
        val changedAt = Instant.parse(objectValue.get("updated") as String)
        val entries = objectValue.getJSONArray("items")
        require(entries.length() <= PublicShareFeed.MAX_ENTRIES)
        val items = List(entries.length()) { index ->
            val item = entries.getJSONObject(index)
            require(item.length() == 4)
            val size = when (val number = item.get("size")) {
                is Int -> number.toLong()
                is Long -> number
                else -> error("Invalid entry size")
            }
            PublicShareFeed.Item(PublicShareFeed.Entry(item.get("hash") as String, item.get("title") as String, size),
                Instant.parse(item.get("updated") as String))
        }
        return PublicShareFeed.Draft(UUID.fromString(objectValue.get("id") as String), changedAt, items)
    }

    private companion object {
        const val MAX_BYTES = 256 * 1024
        val lock = Any()
    }
}
