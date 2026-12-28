package io.github.gamesbyian.chunks

import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.util.Collections
import java.util.Date
import javax.crypto.spec.SecretKeySpec

/** Stands in for the Android Keystore, which the JVM tests do not have. */
internal class SoftKeystore : Provider("AndroidKeyStore", 1.0, "Software keys for tests") {
    init { put("KeyStore.AndroidKeyStore", Spi::class.java.name) }
    class Spi : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key =
            SecretKeySpec(java.security.MessageDigest.getInstance("SHA-256").digest(alias.toByteArray()), "AES")
        override fun engineGetCertificateChain(alias: String?) = null
        override fun engineGetCertificate(alias: String?) = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(a: String?, k: Key?, p: CharArray?, c: Array<out java.security.cert.Certificate>?) {}
        override fun engineSetKeyEntry(a: String?, k: ByteArray?, c: Array<out java.security.cert.Certificate>?) {}
        override fun engineSetCertificateEntry(a: String?, c: java.security.cert.Certificate?) {}
        override fun engineDeleteEntry(alias: String?) {}
        override fun engineAliases() = Collections.emptyEnumeration<String>()
        override fun engineContainsAlias(alias: String?) = true
        override fun engineSize() = 0
        override fun engineIsKeyEntry(alias: String?) = true
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineGetCertificateAlias(cert: java.security.cert.Certificate?): String? = null
        override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) {}
        override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) {}
    }
}
