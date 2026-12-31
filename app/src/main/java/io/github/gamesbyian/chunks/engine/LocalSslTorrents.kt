package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.swig.byte_vector

/**
 * O223: certificate-authenticated (SSL) torrents. libtorrent accepts a peer
 * only when its certificate chains to the root in the info dictionary's
 * `ssl-cert`. The person's own certificate and private key are given to the
 * native handle in memory only; Chunks never writes them unencrypted.
 */
class LocalSslCredential(val certificatePem: ByteArray, val privateKeyPem: ByteArray) {
    fun wipe() {
        certificatePem.fill(0)
        privateKeyPem.fill(0)
    }
    override fun toString() = "LocalSslCredential(private)"
}

enum class LocalSslOutcome { INSTALLED, NOT_SSL, NOT_FOUND, CHANGED, NOT_LISTENING, UNAVAILABLE }

/**
 * [rootPem] is the torrent's own root certificate. [needsCertificate] means the
 * engine reported this transfer had no certificate; [installed] means one was
 * given to it in this engine session. libtorrent offers no certificate readback.
 */
data class LocalSslStatus(val rootPem: String, val needsCertificate: Boolean, val installed: Boolean,
                          val listening: Boolean, val sslPort: Int)

internal object LocalSslTorrents {
    /** Adds an SSL listener (kernel-chosen port) beside each plain one; nothing when nothing listens. */
    fun withSslListeners(listen: String): String {
        val plain = listen.split(',').map { it.trim() }.filter { it.isNotEmpty() && !it.endsWith("s") }
        if (plain.isEmpty()) return listen
        val ssl = plain.map { it.substringBeforeLast(':') + ":0s" }
        return (plain + ssl).joinToString(",")
    }

    /** The pinned wrapper copies the vectors into native strings before it returns. */
    fun giveCredential(handle: TorrentHandle, credential: LocalSslCredential) {
        val certificate = byte_vector(credential.certificatePem)
        try {
            val key = byte_vector(credential.privateKeyPem)
            try {
                val dh = byte_vector()
                try { handle.swig().set_ssl_certificate_buffer_ex(certificate, key, dh) }
                finally { dh.delete() }
            } finally { key.delete() }
        } finally { certificate.delete() }
    }

    /** The info dictionary's root certificate, or null when this is an ordinary torrent. */
    fun rootCertificate(info: org.libtorrent4j.TorrentInfo?): String? = try {
        info?.info("ssl-cert")?.takeIf { it.type() == org.libtorrent4j.swig.bdecode_node.type_t.string_t }
            ?.string_value_ex()?.takeIf { it.length in 1..65_536 && it.contains("BEGIN CERTIFICATE") }
    } catch (_: Exception) { null }
}
