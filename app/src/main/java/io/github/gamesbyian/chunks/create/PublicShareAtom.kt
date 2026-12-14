package io.github.gamesbyian.chunks.create

import java.security.MessageDigest
import java.time.Instant

/** Offline RFC 4287 output. No network, tracker, host URL or publication claim. */
internal object PublicShareAtom {
    const val FILE_NAME = "chunks-public-share.atom"
    const val MIME = "application/atom+xml"
    private const val PREFIX = "urn:chunks:share:1:"

    data class Entry(val id: String, val title: String, val description: String,
                     val magnet: String, val reviewedAt: Instant)

    fun encode(entries: List<Entry>): ByteArray {
        require(entries.size in 1..32 && entries.map { it.id }.distinct().size == entries.size)
        entries.forEach(::validate)
        // Stable for the exact selected membership, independent of ordering and text revisions.
        val members = entries.map { it.id }.sorted().joinToString("\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(members.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<feed xmlns=\"http://www.w3.org/2005/Atom\">\n")
            element("id", "urn:chunks:public-share-feed:$digest")
            element("title", "Chunks public shares")
            element("updated", entries.maxOf { it.reviewedAt }.toString())
            append("<author><name>Chunks</name></author>\n")
            element("subtitle", "Reviewed public entries; export only. Availability unverified.")
            for (entry in entries) {
                append("<entry>\n")
                element("id", entry.id)
                element("title", entry.title)
                element("updated", entry.reviewedAt.toString())
                element("summary", entry.description)
                append("<link rel=\"alternate\" href=\"")
                append(escape(entry.magnet))
                append("\"/>\n")
                append("<category term=\"public\"/><category term=\"export-only\"/>")
                append("<category term=\"availability-unverified\"/>\n")
                append("</entry>\n")
            }
            append("</feed>\n")
        }.toByteArray(Charsets.UTF_8)
    }

    private fun validate(entry: Entry) {
        require(entry.id.startsWith(PREFIX))
        val fields = entry.id.removePrefix(PREFIX).split(':')
        require(fields.size == 2)
        val v1 = fields[0]
        val v2 = fields[1]
        require(v1.isNotEmpty() || v2.isNotEmpty())
        require(v1.isEmpty() || v1.matches(Regex("[0-9a-f]{40}")))
        require(v2.isEmpty() || v2.matches(Regex("[0-9a-f]{64}")))
        val expected = buildList {
            if (v1.isNotEmpty()) add("xt=urn:btih:$v1")
            if (v2.isNotEmpty()) add("xt=urn:btmh:1220$v2")
        }.joinToString("&", prefix = "magnet:?")
        // No additional URL parameters, even for a public tracker.
        require(entry.magnet == expected)
        require(entry.title.isNotBlank() && entry.title.length <= 256 && entry.description.length <= 1024)
        require(xmlText(entry.title) && xmlText(entry.description))
    }

    internal fun xmlText(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (!(cp == 9 || cp == 10 || cp == 13 || cp in 0x20..0xD7FF ||
                    cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun StringBuilder.element(tag: String, value: String) {
        append('<').append(tag).append('>').append(escape(value)).append("</").append(tag).append(">\n")
    }

    private fun escape(value: String): String = buildString {
        value.forEach { c ->
            append(when (c) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&apos;"
                else -> c.toString()
            })
        }
    }
}
