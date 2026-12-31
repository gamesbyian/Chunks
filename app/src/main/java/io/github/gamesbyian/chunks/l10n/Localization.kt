package io.github.gamesbyian.chunks.l10n

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.reflect.KProperty

/**
 * The one lookup of Chunks' own text. [english] is the complete built-in catalog entry and the fallback for every message
 * a language pack lacks. [args] fill its {names} in the order in which those first appear. With no [args] the text is
 * used exactly as written, so braces in it mean nothing.
 *
 * tools/build_language_catalog.py reads these calls into the catalog, so [id] and [english] are always literals. An id
 * keeps its meaning for good: new wording keeps the id, and a new meaning gets a new one.
 */
fun tr(id: String, english: String, vararg args: Any?): String {
    val language = ActiveLanguage.current ?: return if (args.isEmpty()) english else MessagePattern.english(english).format(args)
    val translated = language.messages[id]
    if (args.isEmpty()) return translated ?: english
    val source = MessagePattern.english(english)
    val pattern = translated?.let { language.pattern(id, it) } ?: return source.format(args, isolate = language.rightToLeft)
    return pattern.format(args, source.names, language.numbers, language.rightToLeft)
}

/** A message of a value that is made only once, such as an enum entry. It is looked up each time it is read. */
class Message(private val read: () -> String) {
    val text: String get() = read()
    /** The built-in text, whichever language is shown. */
    val english: String get() = ActiveLanguage.inEnglish(read)
    override fun toString() = text
}

fun message(id: String, english: String) = Message { tr(id, english) }

/** Saved records keep the built-in text of these notes, so their meaning survives a change of language. */
fun savedNoteText(saved: String, vararg known: Message): String = known.firstOrNull { it.english == saved }?.text ?: saved

/** A one-time value that contains messages, made again after the language changes. */
class Localized<T>(private val make: () -> T) {
    private class Held<T>(val language: InstalledLanguage?, val value: T)
    @Volatile private var held: Held<T>? = null
    operator fun getValue(owner: Any?, property: KProperty<*>): T {
        val language = ActiveLanguage.current
        held?.let { if (it.language === language) return it.value }
        return make().also { held = Held(language, it) }
    }
}

fun <T> localized(make: () -> T) = Localized(make)

/** The language of this process, or null for built-in English. Only [LanguageStore] chooses it. */
object ActiveLanguage {
    var chosen: InstalledLanguage? by mutableStateOf(null)
        internal set
    /** A person is reading the built-in text of what is on the screen. The choice stays as it is. */
    var showsEnglish: Boolean by mutableStateOf(false)
        internal set
    private val englishHere = ThreadLocal<Boolean>()

    val current: InstalledLanguage? get() = if (chosen == null || showsEnglish || englishHere.get() == true) null else chosen

    fun <T> inEnglish(read: () -> T): T {
        val before = englishHere.get()
        englishHere.set(true)
        return try { read() } finally { englishHere.set(before) }
    }
}

/** A validated pack, ready for rendering. [messages] holds only what the pack translates. */
class InstalledLanguage(val key: String, val name: String, val tag: String?, val rightToLeft: Boolean,
                        val messages: Map<String, String>, val numbers: MessageNumbers) {
    private val patterns = java.util.concurrent.ConcurrentHashMap<String, MessagePattern>()
    /** Null when the text is damaged, so that the built-in text is shown. Import has already refused such a pack. */
    internal fun pattern(id: String, text: String): MessagePattern? =
        patterns[id] ?: try { MessagePattern.parse(text).also { patterns[id] = it } } catch (_: MessagePattern.Malformed) { null }
}
