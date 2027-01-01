package io.github.gamesbyian.chunks.l10n

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** What a language does with numbers in a message. */
interface MessageNumbers {
    fun category(value: Number): String
    fun format(value: Number): String

    object English : MessageNumbers {
        override fun category(value: Number) = if (value.toDouble() == 1.0 && value !is Float && value !is Double) "one" else "other"
        override fun format(value: Number) = value.toString()
    }

    /** The plural and digit rules that Android has for [locale]. */
    class Of(locale: Locale) : MessageNumbers {
        private val rules = android.icu.text.PluralRules.forLocale(locale)
        private val digits = android.icu.text.NumberFormat.getInstance(locale)
        override fun category(value: Number): String = rules.select(value.toDouble())
        override fun format(value: Number): String = synchronized(digits) { digits.format(value.toDouble()) }
    }
}

/**
 * A message with named parameters, in the part of ICU MessageFormat that Chunks uses:
 * {name}, {name, plural, =0 {…} one {…} other {…}} with # for the number, and {name, select, yes {…} other {…}}.
 * '{' and '}' in quotation marks are literal braces. Other apostrophes are ordinary text. Nothing here is evaluated.
 */
class MessagePattern private constructor(val source: String, private val parts: List<Part>) {
    internal sealed interface Part {
        class Text(val text: String) : Part
        class Value(val name: String) : Part
        object Count : Part
        class Choice(val name: String, val plural: Boolean, val branches: Map<String, List<Part>>) : Part
    }

    /** What a translation may refer to: how each parameter is used, and the choices of a select. */
    data class Parameter(val kind: Kind, val choices: Set<String> = emptySet())
    enum class Kind { TEXT, PLURAL, SELECT }

    val names: List<String> = ArrayList<String>().also { found ->
        fun walk(list: List<Part>) { for (part in list) when (part) {
            is Part.Value -> if (part.name !in found) found += part.name
            is Part.Choice -> { if (part.name !in found) found += part.name; part.branches.values.forEach(::walk) }
            else -> {}
        } }
        walk(parts)
    }

    val parameters: Map<String, Parameter> = LinkedHashMap<String, Parameter>().also { found ->
        fun walk(list: List<Part>) { for (part in list) when (part) {
            is Part.Value -> found.getOrPut(part.name) { Parameter(Kind.TEXT) }
            is Part.Choice -> {
                val before = found[part.name]
                found[part.name] = if (part.plural) Parameter(Kind.PLURAL)
                    else Parameter(Kind.SELECT, before?.choices.orEmpty() + part.branches.keys)
                part.branches.values.forEach(::walk)
            }
            else -> {}
        } }
        walk(parts)
    }

    /** The values that a reader sees whichever way the choices fall. A choice made by a number stands for that number. */
    val always: Set<String> by lazy {
        fun shown(list: List<Part>, chosen: String?): Set<String> = list.fold(emptySet()) { seen, part -> seen + when (part) {
            is Part.Value -> setOf(part.name)
            Part.Count -> setOfNotNull(chosen)
            is Part.Text -> emptySet()
            is Part.Choice -> part.branches.map { (key, inner) ->
                shown(inner, if (part.plural) part.name else chosen) + if (part.plural && key != "other") setOf(part.name) else emptySet()
            }.reduce(Set<String>::intersect)
        } }
        shown(parts, null)
    }

    /** The most values that one rendering can insert, whichever way the choices fall. */
    val mostValues: Int by lazy {
        fun most(list: List<Part>): Int = list.sumOf { part -> when (part) {
            is Part.Value, Part.Count -> 1
            is Part.Text -> 0
            is Part.Choice -> part.branches.values.maxOf(::most)
        } }
        most(parts)
    }

    /** [order] gives the parameter that each argument stands for. */
    fun format(args: Array<out Any?>, order: List<String> = names, numbers: MessageNumbers = MessageNumbers.English,
               isolate: Boolean = false): String {
        val out = StringBuilder(source.length + 32)
        fun argument(name: String): Any? = args.getOrNull(order.indexOf(name))
        fun write(list: List<Part>, count: Any?) { for (part in list) when (part) {
            is Part.Text -> out.append(part.text)
            is Part.Value -> value(out, argument(part.name), isolate)
            Part.Count -> out.append(if (count is Number) numbers.format(count) else count.toString())
            is Part.Choice -> {
                val given = argument(part.name)
                val key = if (part.plural) (given as? Number)?.let { n -> "=$n".takeIf { it in part.branches } ?: numbers.category(n) }
                    else if (given == true) "yes" else given.toString()
                write(part.branches[key] ?: part.branches.getValue("other"), given)
            }
        } }
        write(parts, null)
        return out.toString()
    }

    /** A name or path keeps its own direction inside a sentence that runs the other way. */
    private fun value(out: StringBuilder, value: Any?, isolate: Boolean) {
        val text = value.toString()
        if (isolate && value !is Number && text.isNotEmpty() && text[0] != FIRST_STRONG) out.append(FIRST_STRONG).append(text).append(POP)
        else out.append(text)
    }

    class Malformed(reason: String) : IllegalArgumentException(reason)

    companion object {
        private const val FIRST_STRONG = '\u2068'
        private const val POP = '\u2069'
        private const val MAX_DEPTH = 4
        private val NAME = Regex("[a-z][A-Za-z0-9]{0,39}")
        private val BRANCH = Regex("=[0-9]{1,9}|[a-zA-Z][A-Za-z0-9_]{0,39}")
        internal val PLURALS = setOf("zero", "one", "two", "few", "many", "other")
        private val english = ConcurrentHashMap<String, MessagePattern>()

        /** The built-in text. The catalog test parses every one. */
        fun english(source: String): MessagePattern = english.getOrPut(source) { parse(source) }

        fun parse(source: String): MessagePattern {
            val reader = Reader(source)
            val parts = reader.list(0, false)
            if (reader.at != source.length) throw Malformed("a closing brace has no opening one")
            return MessagePattern(source, parts)
        }

        private class Reader(val text: String) {
            var at = 0
            fun list(depth: Int, plural: Boolean): List<Part> {
                if (depth > MAX_DEPTH) throw Malformed("choices are nested too deeply")
                val parts = ArrayList<Part>(); val plain = StringBuilder()
                fun flush() { if (plain.isNotEmpty()) { parts += Part.Text(plain.toString()); plain.setLength(0) } }
                while (at < text.length) {
                    val c = text[at]
                    if (c == '\'' && at + 2 < text.length && text[at + 1] in "{}#" && text[at + 2] == '\'') { plain.append(text[at + 1]); at += 3; continue }
                    if (c == '}') break
                    at++
                    when {
                        c == '{' -> { flush(); parts += placeholder(depth) }
                        c == '#' && plural -> { flush(); parts += Part.Count }
                        else -> plain.append(c)
                    }
                }
                flush()
                return parts
            }
            private fun word(): String { space(); val from = at; while (at < text.length && !text[at].isWhitespace() && text[at] !in "{},") at++; val word = text.substring(from, at); space(); return word }
            private fun space() { while (at < text.length && text[at].isWhitespace()) at++ }
            private fun expect(c: Char) { if (at >= text.length || text[at] != c) throw Malformed("“$c” is missing"); at++ }
            private fun placeholder(depth: Int): Part {
                val name = word()
                if (!NAME.matches(name)) throw Malformed("a parameter has no valid name")
                if (at < text.length && text[at] == '}') { at++; return Part.Value(name) }
                expect(',')
                val kind = word()
                if (kind != "plural" && kind != "select") throw Malformed("“$kind” is not a supported format")
                expect(',')
                val branches = LinkedHashMap<String, List<Part>>()
                space()
                while (at < text.length && text[at] != '}') {
                    val key = word()
                    if (!BRANCH.matches(key) || kind == "plural" && key[0] != '=' && key !in PLURALS || kind == "select" && key[0] == '=')
                        throw Malformed("“$key” is not a valid choice")
                    expect('{')
                    if (branches.put(key, list(depth + 1, kind == "plural")) != null) throw Malformed("the choice “$key” appears twice")
                    expect('}'); space()
                }
                expect('}')
                if ("other" !in branches) throw Malformed("a choice has no “other”")
                return Part.Choice(name, kind == "plural", branches)
            }
        }
    }
}
