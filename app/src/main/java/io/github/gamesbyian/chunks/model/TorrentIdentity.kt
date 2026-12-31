package io.github.gamesbyian.chunks.model

import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/** Full metainfo digests. A 20-byte v2 wire locator never belongs in this type. */
data class TorrentIdentity(val v1: String?, val v2: String?) {
    init {
        require(v1 != null || v2 != null) { tr("model.torrent_identity.missing_torrent_identity", "Missing torrent identity") }
        require(v1 == null || v1.length == 40 && v1.all(::isLowerHex)) { tr("model.torrent_identity.invalid_v1_digest", "Invalid v1 digest") }
        require(v2 == null || v2.length == 64 && v2.all(::isLowerHex)) { tr("model.torrent_identity.invalid_v2_digest", "Invalid v2 digest") }
    }

    /** Retain both digests as one record. Unversioned keys require metainfo-backed migration. */
    fun encode(): String = "1:${v1.orEmpty()}:${v2.orEmpty()}"

    /** One durable record key: the encoded pair for a hybrid, otherwise the single full digest. */
    fun storedIdentity(): String = if (v1 != null && v2 != null) encode() else v2 ?: requireNotNull(v1)

    /** Compatibility with the existing Local resume row key. Keep it out of portable identity. */
    internal fun legacyLocator(): String = v1 ?: requireNotNull(v2).take(40)

    companion object {
        fun decode(encoded: String): TorrentIdentity? {
            if (encoded.length !in 43..107) return null
            val fields = encoded.split(':', limit = 4)
            if (fields.size != 3 || fields[0] != "1") return null
            val v1 = fields[1].ifEmpty { null }
            val v2 = fields[2].ifEmpty { null }
            if (v1 == null && v2 == null ||
                v1 != null && (v1.length != 40 || !v1.all(::isLowerHex)) ||
                v2 != null && (v2.length != 64 || !v2.all(::isLowerHex))) return null
            return TorrentIdentity(v1, v2)
        }

        fun fromInfoBytes(bytes: ByteArray, start: Int, end: Int, v1: Boolean, v2: Boolean): TorrentIdentity {
            fun digest(algorithm: String): String = MessageDigest.getInstance(algorithm).run {
                update(bytes, start, end - start)
                digest().toHexString()
            }
            return TorrentIdentity(
                if (v1) digest("SHA-1") else null,
                if (v2) digest("SHA-256") else null
            )
        }
    }
}

/** A magnet proposes exact topics. Only a verified definition can establish their association. */
internal class TorrentMagnetTopics private constructor(val btih: String?, val btmh: String?) {
    fun matches(identity: TorrentIdentity): Boolean =
        (btih == null || btih == identity.v1) && (btmh == null || btmh == identity.v2)

    companion object {
        fun parse(magnet: String): TorrentMagnetTopics {
            require(magnet.length <= 8192 && magnet.startsWith("magnet:?", ignoreCase = true) &&
                magnet.none { it.isISOControl() || it == '#' }) { tr("common.expected_a_bounded_magnet_link",
                    "Expected a bounded magnet link") }
            var btih: String? = null
            var btmh: String? = null
            for (query in magnet.substring(8).split('&')) {
                val pair = query.split('=', limit = 2)
                if (pair.size != 2 || !URLDecoder.decode(pair[0], "UTF-8").equals("xt", true)) continue
                val topic = URLDecoder.decode(pair[1], "UTF-8")
                when {
                    topic.startsWith("urn:btih:", ignoreCase = true) -> {
                        require(btih == null) { tr("model.torrent_identity.duplicate_v1_magnet_topic", "Duplicate v1 magnet topic") }
                        val hash = topic.substring(9)
                        btih = when (hash.length) {
                            40 -> hash.lowercase(Locale.ROOT)
                                .also { require(it.all(::isLowerHex)) { tr("model.torrent_identity.invalid_v1_magnet_digest",
                                    "Invalid v1 magnet digest") } }
                            32 -> requireNotNull(decodeBase32Btih(hash)) { tr("model.torrent_identity.invalid_base32_magnet_digest",
                                "Invalid base32 magnet digest") }
                            else -> throw IllegalArgumentException(tr("model.torrent_identity.invalid_v1_magnet_digest_length",
                                "Invalid v1 magnet digest length"))
                        }
                    }
                    topic.startsWith("urn:btmh:", ignoreCase = true) -> {
                        require(btmh == null) { tr("model.torrent_identity.duplicate_v2_magnet_topic", "Duplicate v2 magnet topic") }
                        val hash = topic.substring(9).lowercase(Locale.ROOT)
                        require(hash.length == 68 && hash.startsWith("1220") && hash.all(::isLowerHex)) {
                            tr("model.torrent_identity.expected_a_full_sha_256_multihash_magnet",
                                "Expected a full SHA-256 multihash magnet topic")
                        }
                        btmh = hash.substring(4)
                    }
                }
            }
            require(btih != null || btmh != null) { tr("model.torrent_identity.missing_supported_magnet_topic",
                "Missing supported magnet topic") }
            return TorrentMagnetTopics(btih, btmh)
        }

        /** RFC 4648 encoding of the 20-byte v1 identity, without padding. */
        fun decodeBase32Btih(value: String): String? {
            if (value.length != 32) return null
            val bytes = ByteArray(20)
            var buffer = 0
            var bits = 0
            var index = 0
            for (character in value) {
                val digit = when (character) {
                    in 'A'..'Z' -> character - 'A'
                    in 'a'..'z' -> character - 'a'
                    in '2'..'7' -> character - '2' + 26
                    else -> return null
                }
                buffer = (buffer shl 5) or digit
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    bytes[index++] = (buffer ushr bits).toByte()
                }
            }
            return bytes.toHexString()
        }
    }
}

private fun isLowerHex(character: Char): Boolean = character in '0'..'9' || character in 'a'..'f'
