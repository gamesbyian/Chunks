package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.net.Uri
import java.io.InputStream

/** Portable settings files use one bounded ASCII read on the provider lane. */
internal object SettingsReportInput {
    const val MAX_CHARS = 4096

    suspend fun <T : Any> readDocument(resolver: ContentResolver, uri: Uri, decode: (String) -> T?): T? =
        ProviderDocumentRead.read<T?>(resolver, uri, { null }, { null }) { input, read ->
            text(input, read.checkActive)?.let(decode)
        }

    fun lines(input: String): Iterator<String> = input.trim().replace("\r\n", "\n").splitToSequence('\n').iterator()

    /** The caller owns the stream. The final byte distinguishes a full report from overflow. */
    fun text(input: InputStream, checkActive: () -> Unit = {}): String? {
        val bytes = ByteArray(MAX_CHARS + 1)
        var size = 0
        while (size < bytes.size) {
            checkActive()
            val count = input.read(bytes, size, bytes.size - size)
            if (count == -1) break
            if (count !in 1..(bytes.size - size)) return null
            size += count
        }
        checkActive()
        if (size == bytes.size || (0 until size).any { i ->
                bytes[i].toInt() !in 32..126 && bytes[i].toInt() != 10 && bytes[i].toInt() != 13
            }) return null
        return String(bytes, 0, size, Charsets.US_ASCII)
    }
}
