package io.github.gamesbyian.chunks.l10n

import io.github.gamesbyian.chunks.media.Json

/**
 * The file an author starts from. It explains itself, holds the English text with where it is used, and becomes a pack
 * once some messages are filled in. It is made only from the catalog, so it holds nothing about a person or a device.
 */
internal object LanguageTemplate {
    enum class Part(private val title: Message, val file: String) {
        EVERYDAY(message("l10n.part.everyday", "Everyday screens"), "everyday"),
        DEVICE(message("l10n.part.device", "Downloads on this device"), "device"),
        WORK(message("l10n.part.work", "Engine, storage and snapshots"), "engine"),
        CLIENTS(message("l10n.part.clients", "Remote clients"), "clients"),
        DISCOVER(message("l10n.part.discover", "Discover and artwork"), "discover");
        val label: String get() = title.text
    }

    /** English, because authors and their tools share it and it describes a file format. */
    private val INSTRUCTIONS = listOf(
        "This is a translation template for Chunks, a torrent client for Android. Fill in \"messages\" and import the file in Chunks: Options > Appearance & accessibility > Language > Import a language pack.",
        "For each id in \"messages\", write the translation of the English text with the same id in \"source\". Keep the ids. Leave a message empty, or remove it, to show English for it.",
        "Each entry in \"source\" is [English text, where it is used]. \"(spoken)\" marks text that a screen reader speaks.",
        "Set \"language\": \"name\" is the language's own name, at most 60 characters. \"tag\" is its BCP 47 tag, such as \"pt-BR\". Leave \"tag\" empty if it has none; any language can be used, invented ones too. \"direction\" is \"ltr\", \"rtl\" or empty.",
        "Text in braces is filled in by Chunks. Keep each {name} exactly as written. It can move to another place in the sentence.",
        "{n, plural, one {# file} other {# files}} chooses by number. Use the plural categories of the language (zero, one, two, few, many, other); \"other\" is required. \"#\" is the number.",
        "{flag, select, yes {text} other {}} shows text only in some cases. Translate the text inside, keep the words yes and other.",
        "To write a brace or # as an ordinary character in a message with braces, put it in single quotes, like '{'. An apostrophe is written as usual.",
        "Do not translate product and protocol names (Chunks, qBittorrent, Transmission, Deluge, rTorrent, aria2, BiglyBT, DHT, PEX, SFTP, WebDAV), file names, addresses or units such as MiB.",
        "Remove means: take a transfer off the list. Delete means: erase files. They must stay different, and a warning must stay as clear as in English.",
        "Labels and buttons have little room. Keep them about as short as the English.",
        "Everything in this file is plain text. Chunks checks it on import and names any message it cannot use.")

    fun document(catalog: LanguageCatalog, parts: Set<Part>): String {
        val rows = catalog.entries.entries.filter { Part.entries[it.value.part] in parts }.sortedBy { it.key }
        val out = StringBuilder("{\n  \"format\": \"${LanguagePack.FORMAT}\",\n  \"schema\": ${LanguagePack.SCHEMA},\n  \"catalog\": ")
            .append(quoted(catalog.version)).append(",\n  \"packVersion\": \"1\",\n")
            .append("  \"language\": {\"name\": \"\", \"tag\": \"\", \"direction\": \"\"},\n  \"instructions\": [\n    ")
        INSTRUCTIONS.joinTo(out, ",\n    ") { quoted(it) }
        out.append("\n  ],\n  \"example\": ").append(EXAMPLE).append(",\n  \"source\": {")
        rows.forEachIndexed { i, (id, entry) ->
            out.append(if (i == 0) "\n    " else ",\n    ").append(quoted(id)).append(": [").append(quoted(entry.english)).append(", ")
                .append(quoted(entry.area)).append(']')
        }
        out.append("\n  },\n  \"messages\": {")
        rows.forEachIndexed { i, (id, _) -> out.append(if (i == 0) "\n    " else ",\n    ").append(quoted(id)).append(": \"\"") }
        return out.append("\n  }\n}\n").toString()
    }

    private const val EXAMPLE = "{\"language\": {\"name\": \"Español\", \"tag\": \"es\", \"direction\": \"ltr\"}, " +
        "\"messages\": {\"example.files\": \"{count, plural, one {# archivo} other {# archivos}} en {folder}\"}}"

    private fun quoted(text: String) = Json.Str(text).encode()
}
