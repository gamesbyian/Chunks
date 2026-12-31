package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalSslCredential
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Base64
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O223: the person's own certificate for one SSL torrent, read from a PKCS#12 file they choose.
 * It is accepted only when its certificate is issued by the torrent's own root, names the torrent
 * (or "*"), is currently valid and matches its private key. Nothing here touches the network.
 */
internal object LocalSslCredentialImport {
    sealed interface Result {
        class Accepted(val credential: LocalSslCredential, val subject: String, val notAfter: java.util.Date) : Result {
            override fun toString() = "Accepted(private)"
        }
        data class Refused(val reason: String) : Result
    }

    const val MAX_BYTES = 64 * 1024

    fun certificate(pem: String): X509Certificate =
        CertificateFile.read(pem.toByteArray()).first()

    fun fingerprint(pem: String): String = fingerprint(certificate(pem))

    fun fingerprint(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded).toHexString()

    fun read(pkcs12: ByteArray, password: CharArray, rootPem: String, torrentName: String,
             now: java.util.Date = java.util.Date()): Result {
        if (pkcs12.size !in 1..MAX_BYTES) return Result.Refused(tr("common.choose_a_certificate_file_of_at_most",
            "Choose a certificate file of at most 64 KB."))
        val store = try {
            KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(pkcs12), password) }
        } catch (_: Exception) {
            return Result.Refused(tr("local_ssl_credentials.the_file_could_not_be_opened_check",
                "The file could not be opened. Check that it is a PKCS #12 file and the password."))
        }
        val aliases = store.aliases().toList().filter { store.isKeyEntry(it) }
        if (aliases.size != 1) return Result.Refused(tr("local_ssl_credentials.the_file_must_hold_exactly_one_certificate",
            "The file must hold exactly one certificate with its private key."))
        val key = try { store.getKey(aliases.single(), password) as? PrivateKey } catch (_: Exception) { null }
            ?: return Result.Refused(tr("local_ssl_credentials.the_private_key_could_not_be_read", "The private key could not be read."))
        val leaf = store.getCertificateChain(aliases.single())?.firstOrNull() as? X509Certificate
            ?: return Result.Refused(tr("local_ssl_credentials.the_file_has_no_certificate_for_its",
                "The file has no certificate for its key."))
        val root = try { certificate(rootPem) } catch (_: Exception) {
            return Result.Refused(tr("local_ssl_credentials.this_torrents_root_certificate_could_not_be",
                "This torrent's root certificate could not be read."))
        }
        try { leaf.verify(root.publicKey) } catch (_: Exception) {
            return Result.Refused(tr("local_ssl_credentials.this_certificate_was_not_issued_by_this",
                "This certificate was not issued by this torrent's root certificate."))
        }
        try { leaf.checkValidity(now) } catch (_: Exception) {
            return Result.Refused(tr("common.this_certificate_is_expired_or_not_yet", "This certificate is expired or not yet valid."))
        }
        if (!names(leaf).any { it == "*" || it == torrentName })
            return Result.Refused(tr("local_ssl_credentials.this_certificate_is_for_a_different_torrent",
                "This certificate is for a different torrent name."))
        if (!matches(key, leaf)) return Result.Refused(tr("local_ssl_credentials.the_private_key_does_not_belong_to",
            "The private key does not belong to this certificate."))
        val certificatePem = pem("CERTIFICATE", leaf.encoded)
        val keyPem = pem("PRIVATE KEY", key.encoded ?: return Result.Refused(tr("local_ssl_credentials.the_private_key_cannot_be_used",
            "The private key cannot be used.")))
        return Result.Accepted(LocalSslCredential(certificatePem, keyPem), leaf.subjectX500Principal.name, leaf.notAfter)
    }

    /** The DNS names and common name libtorrent compares with the torrent name. */
    internal fun names(certificate: X509Certificate): List<String> {
        val alternative = try {
            certificate.subjectAlternativeNames?.filter { it[0] == 2 }?.mapNotNull { it[1] as? String }
        } catch (_: Exception) { null }.orEmpty()
        val common = Regex("(?:^|,)CN=([^,]+)").findAll(certificate.subjectX500Principal.getName("RFC2253"))
            .map { it.groupValues[1] }.toList()
        return alternative + common
    }

    private fun matches(key: PrivateKey, certificate: X509Certificate): Boolean = try {
        val algorithm = when (key.algorithm) {
            "EC" -> "SHA256withECDSA"
            "RSA" -> "SHA256withRSA"
            else -> return false
        }
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val signature = Signature.getInstance(algorithm).run { initSign(key); update(challenge); sign() }
        Signature.getInstance(algorithm).run { initVerify(certificate.publicKey); update(challenge); verify(signature) }
    } catch (_: Exception) { false }

    private fun pem(type: String, der: ByteArray): ByteArray {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN $type-----\n$body\n-----END $type-----\n".toByteArray(Charsets.US_ASCII)
    }
}

/**
 * O223: stored certificates, one sealed file per transfer key in app-private, no-backup storage.
 * [sealer] encrypts with a key that never leaves Android's keystore; a record is used only for the
 * exact root it was imported for.
 */
internal class LocalSslCredentialStore(private val directory: File, private val sealer: Sealer) {
    interface Sealer {
        fun seal(plain: ByteArray): ByteArray
        fun open(sealed: ByteArray): ByteArray
    }

    private val locator = Regex("[0-9a-f]{40}|[0-9a-f]{64}")

    private fun file(key: String): File {
        require(locator.matches(key))
        return File(directory, "$key.cred")
    }

    fun any(): Boolean = directory.listFiles()?.any { it.name.endsWith(".cred") } == true

    fun has(key: String): Boolean = locator.matches(key) && file(key).isFile

    /** The stored certificate for [key], bound to [rootPem] when given; null when absent or unreadable. */
    fun read(key: String, rootPem: String? = null): LocalSslCredential? = readFile(file(key), key, rootPem)

    private fun staged(key: String) = File(directory, "${file(key).name}.new")

    private fun readFile(source: File, key: String, rootPem: String?): LocalSslCredential? = try {
        val sealed = source.takeIf { it.isFile && it.length() in 1..LocalSslCredentialImport.MAX_BYTES * 4L }
            ?.readBytes() ?: return null
        val plain = sealer.open(sealed)
        try {
            val text = String(plain, Charsets.US_ASCII)
            val lines = text.split('\n', limit = 4)
            if (lines.size != 4 || lines[0] != HEADER || lines[1] != key) null
            else if (rootPem != null && lines[2] != LocalSslCredentialImport.fingerprint(rootPem)) null
            else {
                val split = lines[3].indexOf("-----BEGIN PRIVATE KEY-----")
                if (split <= 0) null
                else LocalSslCredential(lines[3].substring(0, split).toByteArray(Charsets.US_ASCII),
                    lines[3].substring(split).toByteArray(Charsets.US_ASCII))
            }
        } finally { plain.fill(0) }
    } catch (_: Exception) { null }

    /** Stage then replace; a failure leaves any earlier stored certificate in place. */
    fun write(key: String, rootPem: String, credential: LocalSslCredential): Boolean =
        stage(key, rootPem, credential) && commit(key, rootPem, credential)

    /** Replace the stored record with the staged one only when it still holds exactly [credential]. */
    fun commit(key: String, rootPem: String, credential: LocalSslCredential): Boolean = try {
        val ready = readFile(staged(key), key, rootPem)?.let { stored ->
            (stored.certificatePem.contentEquals(credential.certificatePem) &&
                stored.privateKeyPem.contentEquals(credential.privateKeyPem)).also { stored.wipe() }
        } == true
        if (!ready) false else {
            Files.move(staged(key).toPath(), file(key).toPath(), StandardCopyOption.ATOMIC_MOVE)
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            true
        }
    } catch (_: Exception) { false }

    fun discard(key: String): Boolean = try { Files.deleteIfExists(staged(key).toPath()); true } catch (_: Exception) { false }

    /** Exclusive temporary file, fsync, atomic rename to a staged name, then an exact readback. */
    fun stage(key: String, rootPem: String, credential: LocalSslCredential): Boolean = try {
        require(locator.matches(key))
        if (!directory.isDirectory && !directory.mkdirs()) false else {
            val head = "$HEADER\n$key\n${LocalSslCredentialImport.fingerprint(rootPem)}\n".toByteArray(Charsets.US_ASCII)
            val plain = head + credential.certificatePem + credential.privateKeyPem
            val sealed = try { sealer.seal(plain) } finally { plain.fill(0) }
            val temp = File(directory, "$key.cred.tmp")
            temp.delete()
            FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                val remaining = java.nio.ByteBuffer.wrap(sealed)
                while (remaining.hasRemaining()) if (channel.write(remaining) <= 0) return false
                channel.force(true)
            }
            Files.move(temp.toPath(), staged(key).toPath(), StandardCopyOption.ATOMIC_MOVE)
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            readFile(staged(key), key, rootPem)?.let { stored ->
                (stored.certificatePem.contentEquals(credential.certificatePem) &&
                    stored.privateKeyPem.contentEquals(credential.privateKeyPem)).also { stored.wipe() }
            } == true
        }
    } catch (_: Exception) { false }

    fun delete(key: String): Boolean = try {
        Files.deleteIfExists(file(key).toPath())
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        !file(key).exists()
    } catch (_: Exception) { false }

    /** AES-256-GCM with a non-exportable key held by Android's keystore. */
    class Keystore : Sealer {
        private fun key(): javax.crypto.SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
            val generator = javax.crypto.KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(android.security.keystore.KeyGenParameterSpec.Builder(ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            return generator.generateKey()
        }

        override fun seal(plain: ByteArray): ByteArray {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            require(iv.size == 12)
            return iv + cipher.doFinal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray {
            require(sealed.size > 12 + 16)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key(),
                javax.crypto.spec.GCMParameterSpec(128, sealed.copyOfRange(0, 12)))
            return cipher.doFinal(sealed, 12, sealed.size - 12)
        }

        private companion object { const val ALIAS = "chunks-ssl-torrent-credentials-v1" }
    }

    companion object {
        private const val HEADER = "chunks-ssl-credential-1"
        fun open(context: android.content.Context) =
            LocalSslCredentialStore(File(context.noBackupFilesDir, "ssl-torrent-credentials"), Keystore())
    }
}
