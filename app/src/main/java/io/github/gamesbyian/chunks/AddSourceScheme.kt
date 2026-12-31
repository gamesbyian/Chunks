package io.github.gamesbyian.chunks

/** Text intake can normalize the ASCII scheme while keeping the complete private remainder. */
internal enum class AddSourceScheme(val prefix: String) {
    MAGNET("magnet:?"),
    HTTPS("https://"),
    HTTP("http://");

    fun matches(text: String): Boolean =
        text.length >= prefix.length && prefix.indices.all { index ->
            val char = text[index]
            char.code < 128 && char.lowercaseChar() == prefix[index]
        }

    fun canonical(text: String): String =
        if (text.startsWith(prefix)) text else prefix + text.substring(prefix.length)

    companion object {
        fun from(text: String): AddSourceScheme? = entries.firstOrNull { it.matches(text) }

        fun canonical(text: String): String = from(text)?.canonical(text) ?: text
    }
}
