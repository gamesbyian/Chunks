package io.github.gamesbyian.chunks.model

import java.net.InetAddress
import java.net.UnknownHostException

/** IP literals only, independent of the caller's endpoint, routing and peer policies. */
internal object NumericAddress {
    fun parse(text: String, allowPaddedIpv4: Boolean = false): InetAddress? {
        if (':' in text) {
            if (text.length > 45 || !text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' })
                return null
            // A colon requires IPv6 parsing. The allowed alphabet excludes a DNS name or a zone.
            return try { InetAddress.getByName(text) } catch (_: UnknownHostException) { null }
        }
        val bits = ipv4Bits(text, allowPaddedIpv4) ?: return null
        return InetAddress.getByAddress(byteArrayOf(
            (bits ushr 24).toByte(), (bits ushr 16).toByte(), (bits ushr 8).toByte(), bits.toByte()
        ))
    }

    /** One dotted quad as unsigned bits. Some imported lists permit padded decimal octets. */
    fun ipv4Bits(text: String, allowPadded: Boolean = false): Long? {
        if (text.length !in 7..15) return null
        var bits = 0L
        var octet = 0
        var digits = 0
        var separators = 0
        for (char in text) {
            if (char == '.') {
                if (digits == 0 || ++separators > 3) return null
                bits = (bits shl 8) or octet.toLong()
                octet = 0
                digits = 0
            } else {
                if (char !in '0'..'9' || digits == 3 || (!allowPadded && digits > 0 && octet == 0)) return null
                octet = octet * 10 + (char - '0')
                if (octet > 255) return null
                digits++
            }
        }
        if (separators != 3 || digits == 0) return null
        return (bits shl 8) or octet.toLong()
    }
}
