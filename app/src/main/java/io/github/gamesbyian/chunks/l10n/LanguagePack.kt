package io.github.gamesbyian.chunks.l10n

import io.github.gamesbyian.chunks.media.Json
import io.github.gamesbyian.chunks.media.MediaJsonException
import java.util.IllformedLocaleException
import java.util.Locale

/** The complete built-in text by message id, with where it is used. Made by tools/build_language_catalog.py. */
internal class LanguageCatalog(val version: String, val entries: Map<String, Entry>) {
    /** [part] is the [LanguageTemplate.Part] that holds this message. */
    class Entry(val english: String, val area: String, val part: Int = 0) {
        /** Null for text without parameters, which is used exactly as written. */
        val pattern: MessagePattern? by lazy { if (parameterized) MessagePattern.english(english) else null }
        internal var parameterized = false
    }

    companion object {
        const val ASSET = "language/catalog.json"

        fun parse(text: String): LanguageCatalog {
            val root = Json.parseUnique(text, MAX_CHARS, MAX_ENTRIES)
            val entries = LinkedHashMap<String, Entry>()
            for ((id, row) in root["messages"]!!.obj) {
                val fields = row.array
                entries[id] = Entry(fields[0].string!!, fields[1].string!!, fields[2].int!!).also { it.parameterized = fields.size > 3 }
            }
            return LanguageCatalog(root["catalog"]!!.string!!, entries)
        }
        private const val MAX_CHARS = 16_000_000
        private const val MAX_ENTRIES = 400_000
    }
}

/**
 * A community language pack: inert text for some or all of Chunks' own messages. The format is documented in
 * docs/LANGUAGE-PACK-FORMAT.md, and [LanguageTemplate] writes the file that an author starts from.
 */
internal data class LanguagePack(val identity: Identity, val version: String, val catalog: String,
                                 val messages: Map<String, String>, val unknown: Int = 0) {
    /**
     * [tag] is a BCP 47 tag, or null for a language that has none here. [id] then tells custom languages apart.
     * [rightToLeft] is null when the file does not say.
     */
    data class Identity(val name: String?, val tag: String?, val id: String?, val rightToLeft: Boolean?) {
        val key: String? get() = tag?.lowercase(Locale.ROOT) ?: id
        /** Without a tag the direction comes from the pack, then from its letters. */
        fun runsRightToLeft(messages: Map<String, String>): Boolean = rightToLeft ?: tag?.let(::tagRunsRightToLeft)
            ?: rightToLeftLetters(messages.values)
    }

    /** What the pack covers of the text of this Chunks version. */
    fun coverage(catalog: LanguageCatalog): Int = messages.keys.count { it in catalog.entries }

    fun document(): String {
        val language = Json.obj("name" to Json.str(identity.name), "tag" to Json.str(identity.tag), "id" to Json.str(identity.id),
            "direction" to Json.str(identity.rightToLeft?.let { if (it) "rtl" else "ltr" }))
        val out = StringBuilder("{\n  \"format\": \"$FORMAT\",\n  \"schema\": $SCHEMA,\n  \"catalog\": ").append(Json.Str(catalog).encode())
            .append(",\n  \"packVersion\": ").append(Json.Str(version).encode()).append(",\n  \"language\": ").append(language.encode())
            .append(",\n  \"messages\": {")
        messages.entries.sortedBy { it.key }.forEachIndexed { index, (id, text) ->
            out.append(if (index == 0) "\n    " else ",\n    ").append(Json.Str(id).encode()).append(": ").append(Json.Str(text).encode())
        }
        return out.append("\n  }\n}\n").toString()
    }

    sealed interface Parsed {
        data class Ok(val pack: LanguagePack) : Parsed
        /** [problems] names the messages that stop the import, so that the author can correct them. */
        data class Refused(val reason: String, val problems: List<String> = emptyList()) : Parsed
    }

    companion object {
        const val FORMAT = "chunks-language-pack"
        const val SCHEMA = 1
        const val MAX_BYTES = 12 * 1024 * 1024
        const val MAX_MESSAGES = 40_000
        const val MAX_MESSAGE = 8_000
        const val MAX_NAME = 60
        private const val MIN_VALUE_ALLOWANCE = 16
        private const val MAX_PROBLEMS = 20
        private val ID = Regex("[a-z0-9_]{1,60}(?:\\.[a-z0-9_]{1,80}){1,3}")
        private val CUSTOM_ID = Regex("x-[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?")
        private val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9 ._+-]{0,39}")
        private val CATALOG = Regex("[A-Za-z0-9._-]{1,64}")
        private val FIELDS = setOf("format", "schema", "catalog", "packVersion", "language", "messages", "instructions", "example", "source", "about")
        private val LANGUAGE_FIELDS = setOf("name", "tag", "id", "direction")
        private val RTL_LANGUAGES = setOf("ar", "arc", "ckb", "dv", "fa", "he", "iw", "ji", "ks", "nqo", "ps", "sd", "syr", "ug", "ur", "yi")
        private val RTL_SCRIPTS = setOf("Arab", "Hebr", "Syrc", "Thaa", "Nkoo", "Adlm", "Rohg", "Samr", "Mand")

        fun parse(text: String, catalog: LanguageCatalog): Parsed {
            val root = try { Json.parseUnique(text.removePrefix("\uFEFF"), MAX_BYTES, 5 * MAX_MESSAGES) }
                catch (_: MediaJsonException) { return Parsed.Refused(tr("l10n.pack.not_json", "This file is not complete, valid JSON, or it repeats a name")) }
            if (root["format"]?.string != FORMAT) return Parsed.Refused(tr("l10n.pack.not_a_pack", "This is not a Chunks language pack"))
            if (root["schema"]?.long != SCHEMA.toLong())
                return Parsed.Refused(tr("l10n.pack.other_schema", "This language pack uses a format that this version of Chunks does not know"))
            root.obj.keys.firstOrNull { it !in FIELDS }?.let {
                return Parsed.Refused(tr("l10n.pack.unknown_field", "“{field}” is not part of a language pack", it.take(40)))
            }
            val identity = identity(root["language"]) ?: return Parsed.Refused(tr("l10n.pack.bad_language",
                "The language name, tag, id or direction in this file is not valid"))
            val version = root["packVersion"].let { if (it == null) "1" else it.string?.takeIf(VERSION::matches) }
            val made = root["catalog"].let { if (it == null) "" else it.string?.takeIf(CATALOG::matches) }
            if (version == null || made == null) return Parsed.Refused(tr("l10n.pack.bad_version", "The version fields in this file are not valid"))
            val rows = (root["messages"] as? Json.Obj)?.members
                ?: return Parsed.Refused(tr("l10n.pack.no_messages", "This file has no messages"))
            if (rows.size > MAX_MESSAGES) return Parsed.Refused(tr("l10n.pack.too_many", "This language pack holds too many messages"))
            val messages = LinkedHashMap<String, String>(); val problems = ArrayList<String>(); var unknown = 0
            for ((id, value) in rows) {
                val given = value.string
                val problem = when {
                    !ID.matches(id) -> tr("l10n.pack.bad_id", "not a message id")
                    given == null -> tr("l10n.pack.not_text", "not text")
                    given.isBlank() -> continue
                    else -> {
                        val source = catalog.entries[id]
                        if (source == null) unknown++
                        problem(given, source)
                    }
                }
                if (problem == null) messages[id] = given!!
                else if (problems.size < MAX_PROBLEMS) problems += "${id.take(120)}: $problem"
                else break
            }
            if (problems.isNotEmpty()) return Parsed.Refused(tr("l10n.pack.bad_messages",
                "Some messages in this file cannot be used. Correct them, or leave them out to show English"), problems)
            if (messages.isEmpty()) return Parsed.Refused(tr("l10n.pack.nothing", "This file translates nothing yet"))
            if (messages.keys.none { it in catalog.entries })
                return Parsed.Refused(tr("l10n.pack.nothing_known", "Nothing in this file belongs to this version of Chunks"))
            return Parsed.Ok(LanguagePack(identity, version, made, messages, unknown))
        }

        /** Why [text] may not stand for [source], or null. Text for a later version of Chunks is only checked for safe characters. */
        internal fun problem(text: String, source: LanguageCatalog.Entry?): String? {
            if (text.length > MAX_MESSAGE) return tr("l10n.pack.too_long", "too long")
            if (text.any { it < ' ' && it != '\n' || it == '\u007F' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' } ||
                text.indices.any { loneSurrogate(text, it) }) return tr("l10n.pack.control", "contains a control character")
            val expected = source?.pattern ?: return null
            val pattern = try { MessagePattern.parse(text) } catch (bad: MessagePattern.Malformed) { return bad.message }
            for ((name, parameter) in pattern.parameters) {
                val known = expected.parameters[name] ?: return tr("l10n.pack.no_parameter", "{name} is not a parameter of this message", "{$name}")
                val select = MessagePattern.Kind.SELECT
                if (parameter.kind == select && known.kind != select || known.kind == select && parameter.kind != select)
                    return tr("l10n.pack.wrong_kind", "{name} is used in another way than in English", "{$name}")
                if (parameter.kind == select && !known.choices.containsAll(parameter.choices))
                    return tr("l10n.pack.wrong_choice", "{name} has a choice that English does not have", "{$name}")
            }
            // Each value may be long, such as a transfer name, so repeating one many times would swamp the screen.
            if (pattern.mostValues > maxOf(MIN_VALUE_ALLOWANCE, 4 * expected.mostValues))
                return tr("l10n.pack.too_many_parameters", "a parameter is repeated too often")
            // A name, number or state that English always shows cannot disappear from the translation.
            val needed = expected.always + expected.parameters.filterValues { it.kind == MessagePattern.Kind.SELECT }.keys
            val shown = pattern.always + pattern.parameters.filterValues { it.kind == MessagePattern.Kind.SELECT }.keys
            return (needed - shown).firstOrNull()?.let { tr("l10n.pack.missing_parameter", "{name} is missing", "{$it}") }
        }

        private fun loneSurrogate(text: String, at: Int) = when {
            text[at].isHighSurrogate() -> at + 1 >= text.length || !text[at + 1].isLowSurrogate()
            text[at].isLowSurrogate() -> at == 0 || !text[at - 1].isHighSurrogate()
            else -> false
        }

        private fun identity(value: Json?): Identity? {
            if (value == null || value == Json.Null) return Identity(null, null, null, null)
            val fields = (value as? Json.Obj)?.members ?: return null
            if (fields.keys.any { it !in LANGUAGE_FIELDS }) return null
            fun field(name: String, valid: (String) -> String?): Pair<String?, Boolean> {
                val given = fields[name]
                if (given == null || given == Json.Null || given.string == "") return null to true
                val checked = given.string?.let(valid)
                return checked to (checked != null)
            }
            val (name, nameOk) = field("name", ::validName); val (tag, tagOk) = field("tag", ::validTag)
            val (id, idOk) = field("id") { given -> given.takeIf(CUSTOM_ID::matches) }
            val (direction, directionOk) = field("direction") { given -> given.takeIf { it == "ltr" || it == "rtl" } }
            if (!nameOk || !tagOk || !idOk || !directionOk) return null
            return Identity(name, tag, id.takeIf { tag == null }, direction?.let { it == "rtl" })
        }

        /** A name to show: one short line without control or direction characters. */
        fun validName(given: String): String? = given.trim().takeIf { name ->
            name.isNotEmpty() && name.length <= MAX_NAME && name.any(Char::isLetterOrDigit) &&
                name.none { it.isISOControl() || it in '\u200E'..'\u200F' || it in '\u2028'..'\u202E' || it in '\u2066'..'\u2069' } &&
                name.indices.none { loneSurrogate(name, it) }
        }

        fun validTag(given: String): String? = try {
            Locale.Builder().setLanguageTag(given.trim()).build().toLanguageTag().takeIf { it != "und" && it.length <= 60 }
        } catch (_: IllformedLocaleException) { null }

        /** One stable id for a language that has no tag, from the name that its person confirmed. */
        fun customId(name: String): String {
            val plain = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKD).lowercase(Locale.ROOT)
            val slug = plain.map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("").replace(Regex("-+"), "-").trim('-').take(24).trim('-')
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(name.trim().lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
                .take(4).joinToString("") { "%02x".format(Locale.ROOT, it) }
            return if (slug.isEmpty()) "x-$digest" else "x-$slug-$digest"
        }

        internal fun tagRunsRightToLeft(tag: String): Boolean {
            val locale = Locale.forLanguageTag(tag)
            return if (locale.script.isNotEmpty()) locale.script in RTL_SCRIPTS else locale.language in RTL_LANGUAGES
        }

        internal fun rightToLeftLetters(texts: Collection<String>): Boolean {
            var right = 0; var left = 0
            for (text in texts.asSequence().take(400)) for (c in text) when (Character.getDirectionality(c)) {
                Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> right++
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> left++
            }
            // Product names stay in Latin letters, so a right-to-left pack still holds many of those.
            return right > left / 2 && right > 0
        }
    }
}
