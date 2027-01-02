package io.github.gamesbyian.chunks

/**
 * Finds the top-level "format" of a JSON object in one pass, before anything builds a document from the text. It keeps
 * no values and refuses deeper nesting than Chunks' importers accept, so a large or hostile file costs one scan. It
 * proves nothing else: the importer that the name belongs to still checks the whole file strictly.
 */
internal object ReturnedFileFormat {
    /** As deep as the strict reader goes, so nothing that it would accept is refused here. */
    const val MAX_DEPTH = 33
    private const val MAX_NAME = 64

    /** Null when there is no such name, when it is given twice, or when the brackets do not match. */
    fun of(text: String): String? = Scan(text).format()

    private class Scan(private val text: String) {
        private var at = 0
        private val open = CharArray(MAX_DEPTH)
        private var depth = 0

        fun format(): String? {
            space()
            if (next() != '{') return null
            open[depth++] = '}'
            var found: String? = null
            /** In the outer object: whether the next string is a member's name. */
            var name = true
            var member: String? = null
            while (depth > 0) {
                val c = next() ?: return null
                when (c) {
                    '{', '[' -> {
                        if (depth == MAX_DEPTH) return null
                        open[depth++] = if (c == '{') '}' else ']'
                    }
                    '}', ']' -> if (open[--depth] != c) return null
                    '"' -> if (depth > 1) { if (!skipString()) return null } else {
                        val value = string() ?: return null
                        if (name) member = value
                        else if (member == FORMAT) { if (found != null) return null else found = value }
                    }
                    ':' -> if (depth == 1) { name = false; if (member == FORMAT && found != null) return null }
                    ',' -> if (depth == 1) { name = true; member = null }
                }
            }
            space()
            return found?.takeIf { at == text.length }
        }

        private fun next(): Char? = if (at < text.length) text[at++] else null
        private fun space() { while (at < text.length && text[at] in " \t\r\n") at++ }

        private fun skipString(): Boolean {
            while (true) when (next() ?: return false) {
                '"' -> return true
                '\\' -> at++
            }
        }

        /** The string's text, or its first characters when it is too long to be a name. A wrong escape gives null. */
        private fun string(): String? {
            val out = StringBuilder()
            while (true) {
                var c = next() ?: return null
                if (c == '"') return out.toString()
                if (c == '\\') c = when (val escaped = next() ?: return null) {
                    '"', '\\', '/' -> escaped
                    'b' -> '\b'
                    'f' -> '\u000C'
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'u' -> {
                        if (at + 4 > text.length) return null
                        val code = text.substring(at, at + 4).toIntOrNull(16) ?: return null
                        at += 4
                        code.toChar()
                    }
                    else -> return null
                }
                if (out.length <= MAX_NAME) out.append(c)
            }
        }
    }

    private const val FORMAT = "format"
}
