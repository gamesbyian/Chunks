package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalSslCredential
import io.github.gamesbyian.chunks.engine.SslTorrentFixture
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalSslCredentialsTest {
    @get:Rule val temp = TemporaryFolder()
    private val password = SslTorrentFixture.PASSWORD.toCharArray()

    private fun read(p12: ByteArray, name: String = "fixture.bin", pass: CharArray = password,
                     root: String = SslTorrentFixture.ROOT) = LocalSslCredentialImport.read(p12, pass, root, name)

    @Test fun acceptsOnlyACertificateIssuedByTheTorrentsRootForItsName() {
        val accepted = read(SslTorrentFixture.RECIPIENT_P12) as LocalSslCredentialImport.Result.Accepted
        val cert = String(accepted.credential.certificatePem)
        assertTrue(cert.startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertEquals(LocalSslCredentialImport.certificate(SslTorrentFixture.RECIPIENT_CERT),
            LocalSslCredentialImport.certificate(cert))
        assertTrue(String(accepted.credential.privateKeyPem).startsWith("-----BEGIN PRIVATE KEY-----\n"))
        assertEquals("LocalSslCredential(private)", accepted.credential.toString())

        fun refused(result: LocalSslCredentialImport.Result) = (result as LocalSslCredentialImport.Result.Refused).reason
        assertTrue(refused(read(SslTorrentFixture.FOREIGN_P12)).contains("not issued"))
        assertTrue(refused(read(SslTorrentFixture.OTHER_NAME_P12)).contains("different torrent name"))
        assertTrue(refused(read(SslTorrentFixture.RECIPIENT_P12, name = "another.bin")).contains("different torrent name"))
        assertTrue(refused(read(SslTorrentFixture.RECIPIENT_P12, pass = "wrong".toCharArray())).contains("password"))
        assertTrue(refused(read(ByteArray(10) { 1 })).contains("PKCS #12"))
        assertTrue(refused(read(ByteArray(LocalSslCredentialImport.MAX_BYTES + 1))).contains("64 KB"))
        assertTrue(refused(read(SslTorrentFixture.RECIPIENT_P12, root = SslTorrentFixture.FOREIGN_CERT)).contains("not issued"))
        val expired = LocalSslCredentialImport.read(SslTorrentFixture.RECIPIENT_P12, password, SslTorrentFixture.ROOT,
            "fixture.bin", java.util.Date(4_000_000_000_000L * 2))
        assertTrue(refused(expired).contains("expired"))
    }

    /** A reversible test sealer; production uses Android's keystore. */
    private class XorSealer(private val mask: Byte) : LocalSslCredentialStore.Sealer {
        override fun seal(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor mask.toInt()).toByte() }
        override fun open(sealed: ByteArray) = seal(sealed)
    }

    @Test fun storesSealedCredentialsBoundToTheirKeyAndRoot() {
        val dir = temp.newFolder("creds")
        val store = LocalSslCredentialStore(dir, XorSealer(0x5a))
        val key = "ab".repeat(20)
        val credential = LocalSslCredential(SslTorrentFixture.RECIPIENT_CERT.toByteArray(), SslTorrentFixture.RECIPIENT_KEY.toByteArray())
        assertFalse(store.any())
        assertTrue(store.write(key, SslTorrentFixture.ROOT, credential))
        assertTrue(store.any() && store.has(key))
        val sealed = dir.listFiles()!!.single().readBytes()
        assertFalse("Never stored in the clear", String(sealed, Charsets.ISO_8859_1).contains("PRIVATE KEY"))
        val back = store.read(key, SslTorrentFixture.ROOT)!!
        assertArrayEquals(credential.certificatePem, back.certificatePem)
        assertArrayEquals(credential.privateKeyPem, back.privateKeyPem)
        assertArrayEquals(credential.privateKeyPem, store.read(key)!!.privateKeyPem)
        assertNull("Bound to the root it was imported for", store.read(key, SslTorrentFixture.FOREIGN_CERT))
        assertNull("Another sealing key cannot open it", LocalSslCredentialStore(dir, XorSealer(0x11)).read(key))
        // A record copied to another key's name is refused.
        dir.resolve("${"cd".repeat(20)}.cred").writeBytes(sealed)
        assertNull(store.read("cd".repeat(20)))
        assertTrue(dir.resolve("${"cd".repeat(20)}.cred").delete())
        // A staged replacement leaves the stored certificate until it is committed.
        val other = LocalSslCredential(SslTorrentFixture.SOURCE_CERT.toByteArray(), SslTorrentFixture.SOURCE_KEY.toByteArray())
        assertTrue(store.stage(key, SslTorrentFixture.ROOT, other))
        assertArrayEquals(credential.privateKeyPem, store.read(key)!!.privateKeyPem)
        assertTrue(store.discard(key))
        assertArrayEquals(credential.privateKeyPem, store.read(key)!!.privateKeyPem)
        assertFalse("Nothing staged to commit", store.commit(key, SslTorrentFixture.ROOT, other))
        assertTrue(store.stage(key, SslTorrentFixture.ROOT, other))
        assertFalse("Commit checks the exact staged credential", store.commit(key, SslTorrentFixture.ROOT, credential))
        assertTrue(store.commit(key, SslTorrentFixture.ROOT, other))
        assertArrayEquals(other.privateKeyPem, store.read(key)!!.privateKeyPem)
        assertTrue(store.delete(key))
        assertNull(store.read(key))
        assertFalse(store.has(key))
        assertFalse(store.has("../x"))
    }
}
