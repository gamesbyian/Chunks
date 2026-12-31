package io.github.gamesbyian.chunks.media

/** Recognized raster signatures. Callers still decide which formats and sizes they can admit. */
enum class ImageFormat(val mime: String) {
    JPEG("image/jpeg"), PNG("image/png"), WEBP("image/webp");

    companion object {
        private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val riff = "RIFF".encodeToByteArray()
        private val webp = "WEBP".encodeToByteArray()

        fun sniff(bytes: ByteArray): ImageFormat? = when {
            bytes.matches(jpeg, 0) -> JPEG
            bytes.matches(png, 0) -> PNG
            bytes.matches(riff, 0) && bytes.matches(webp, 8) -> WEBP
            else -> null
        }

        private fun ByteArray.matches(signature: ByteArray, start: Int): Boolean =
            size - start >= signature.size && signature.indices.all { this[start + it] == signature[it] }
    }
}
