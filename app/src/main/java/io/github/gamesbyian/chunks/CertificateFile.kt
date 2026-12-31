package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.net.Uri
import io.github.gamesbyian.chunks.rpc.readAtMost
import java.io.ByteArrayInputStream
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The certificates in a PEM or DER file, in order. Common tools write readable text around a PEM certificate. Some
 * Android versions refuse such a file, so each marked block is decoded here and only its own bytes are parsed.
 */
internal object CertificateFile {
    private val BLOCK = Regex("-----BEGIN (?:X509 )?CERTIFICATE-----([A-Za-z0-9+/=\\s]*)-----END (?:X509 )?CERTIFICATE-----")
    private const val BEGIN = "-----BEGIN "
    private val START = Regex("$BEGIN(?:X509 )?CERTIFICATE-----")

    /** Read at most one byte past the certificate's limit so each importer can diagnose an oversized file. */
    suspend fun readDocument(resolver: ContentResolver, uri: Uri, maxBytes: Int): ByteArray? =
        ProviderDocumentRead.read<ByteArray?>(resolver, uri, { null }, { null }) { input, read ->
            input.readAtMost(maxBytes + 1, read.checkActive)
        }

    fun read(file: ByteArray): List<X509Certificate> {
        val text = String(file, Charsets.ISO_8859_1)
        val encoded = if (BEGIN !in text) listOf(file) else {
            val blocks = BLOCK.findAll(text).map { found ->
                try { Base64.getMimeDecoder().decode(found.groupValues[1]) } catch (bad: IllegalArgumentException) { throw CertificateException(bad) }
            }.toList()
            // A block that is cut off or damaged is not skipped as if the file never had it.
            if (blocks.size != START.findAll(text).count()) throw CertificateException(tr("certificate_file.damaged_certificate_block",
                "Damaged certificate block"))
            blocks
        }
        val factory = CertificateFactory.getInstance("X.509")
        return encoded.map { factory.generateCertificate(ByteArrayInputStream(it)) as? X509Certificate ?: throw CertificateException(tr("certificate_file.not_a_certificate",
            "Not a certificate")) }
    }
}
