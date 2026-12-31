package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.storage.sha256

/** Offline RFC 4287 output. No network, tracker, host URL or publication claim. */
internal object PublicShareAtom {
    const val FILE_NAME = "chunks-public-share.atom"
    const val MIME = "application/atom+xml"

    fun encode(entries: List<PublicShareManifest>): ByteArray = text(entries).encodeToByteArray()

    fun text(entries: List<PublicShareManifest>): String {
        // Stable for the exact selected membership, independent of ordering and text revisions.
        require(entries.size in 1..PublicShareManifest.MAX_ENTRIES)
        val members = entries.map { it.shareId }.sorted()
        require((1 until members.size).none { members[it - 1] == members[it] })
        val digest = sha256(members.joinToString("\n").encodeToByteArray())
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
                element("id", entry.shareId)
                element("title", entry.title)
                element("updated", entry.reviewedAt.toString())
                element("summary", entry.description)
                append("<link rel=\"alternate\" href=\"")
                appendEscaped(entry.magnet)
                append("\"/>\n")
                append("<category term=\"public\"/><category term=\"export-only\"/>")
                append("<category term=\"availability-unverified\"/>\n")
                append("</entry>\n")
            }
            append("</feed>\n")
        }
    }

    private fun StringBuilder.element(tag: String, value: String) {
        append('<').append(tag).append('>')
        appendEscaped(value)
        append("</").append(tag).append(">\n")
    }

    private fun StringBuilder.appendEscaped(value: String) {
        for (character in value) {
            when (character) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(character)
            }
        }
    }
}
