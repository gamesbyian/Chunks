package io.github.gamesbyian.chunks

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

internal sealed interface PortableTextInput {
    data class Text(val value: String) : PortableTextInput
    data object TooLarge : PortableTextInput
    data object NoProgress : PortableTextInput
    data object InvalidUtf8 : PortableTextInput
}

/** Owns the selected stream through EOF or refusal. Formats still apply their own exact schema. */
internal fun readPortableUtf8(input: InputStream, maxChars: Int, checkActive: () -> Unit): PortableTextInput =
    input.use { stream ->
        val maxBytes = maxChars * 4
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var emptyReads = 0
        while (true) {
            checkActive()
            val requested = minOf(buffer.size, maxBytes - bytes.size() + 1)
            val count = stream.read(buffer, 0, requested)
            when {
                count == -1 -> break
                count == 0 -> {
                    if (++emptyReads > 16) return PortableTextInput.NoProgress
                    continue
                }
                count !in 1..requested -> return PortableTextInput.NoProgress
                count > maxBytes - bytes.size() -> return PortableTextInput.TooLarge
            }
            emptyReads = 0
            bytes.write(buffer, 0, count)
        }
        checkActive()
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: CharacterCodingException) { return PortableTextInput.InvalidUtf8 }
        if (text.length > maxChars) PortableTextInput.TooLarge else PortableTextInput.Text(text)
    }
