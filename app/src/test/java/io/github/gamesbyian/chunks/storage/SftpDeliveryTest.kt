package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.LocalSftpDelivery
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumMap
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SftpDeliveryTest {
    private val pin = "SHA256:" + "A".repeat(43)

    @Test fun onlyAnAcknowledgedExclusiveCreateForTheSameFileAllowsResume() {
        val id = "a".repeat(32)
        val intent = LocalWebDavReceiptJournal.Pending(id, "b".repeat(64), "c".repeat(64),
            "copy-$id.bin", 10, "d".repeat(64), null)
        assertEquals(false, LocalSftpDelivery.resumable(intent, 10))
        for (tag in listOf("sftp-exclusive-create", "sftp-exclusive-create-0", "sftp-exclusive-create-2147483648")) {
            assertEquals(false, LocalSftpDelivery.resumable(intent.copy(etag = "\"$tag\""), 10))
        }
        val ack = intent.copy(etag = "\"sftp-exclusive-create-1001\"")
        assertEquals(true, LocalSftpDelivery.resumable(ack, 10))
        assertEquals(false, LocalSftpDelivery.resumable(ack, 11))
        assertEquals(false, LocalSftpDelivery.resumable(ack.copy(id = "f".repeat(32)), 10))
    }

    @Test fun bindsDestinationAndRejectsAmbiguousPathsAndWeakPins() {
        fun key(url: String, user: String = "one", fingerprint: String = pin) =
            SftpDelivery(url, user, fingerprint).identity()
        val url = "sftp://example.org/private"
        val expected = key(url)
        assertEquals(expected, key("sftp://example.org:22/private"))
        assertNotEquals(expected, key("sftp://example.org:2222/private"))
        assertNotEquals(expected, key(url, "two"))
        assertNotEquals(expected, key(url, fingerprint = "SHA256:" + "B".repeat(43)))
        assertNotEquals(expected, key("$url/other"))
        listOf("ftp://example.org/private", "sftp://user@example.org/private", "$url/..", "$url/%2f",
            "$url//a", "$url#other", "$url?other", "sftp://example.org/").forEach {
            assertThrows(IllegalArgumentException::class.java) { key(it) }
        }
        assertThrows(IllegalArgumentException::class.java) { key(url, fingerprint = "MD5:00") }
    }

    /**
     * O094/O116 against a real OpenSSH server: a file too large to hold is sent, cut off, continued from what the
     * server kept, and read back. The private folder needs an owner other than root, as delivery does.
     */
    @Test fun aLargeFileIsSentContinuedAndReadBackThroughOpenSsh() {
        val root = System.getProperty("user.name") == "root"
        val work = File("build/sftp-large-${System.nanoTime()}").absoluteFile.apply { mkdirs() }
        try {
            LocalOpenSsh(work, user = if (root) "nobody" else System.getProperty("user.name")).use { server ->
                val folder = File(work, "delivery").apply { mkdir() }.toPath()
                Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
                if (root) Files.setOwner(folder, folder.fileSystem.userPrincipalLookupService.lookupPrincipalByName("nobody"))
                val uid = Files.getAttribute(folder, "unix:uid") as Int
                assumeTrue("Needs a protected path to this checkout", generateSequence(folder.parent) { it.parent }.all {
                    val mode = Files.getAttribute(it, "unix:mode") as Int
                    mode and 18 == 0 && Files.getAttribute(it, "unix:uid") as Int in setOf(0, uid)
                })
                val place = SftpDelivery("sftp://127.0.0.1:${server.port}$folder", server.user, server.pin)
                val bytes = ByteArray(20 * 1024 * 1024 + 4321).also { Random(4).nextBytes(it) }
                val digest = sha256(bytes)
                val reads = ArrayList<Long>()
                val content = object : SftpDelivery.Content {
                    override fun size() = bytes.size.toLong()
                    override fun read(offset: Long, into: ByteArray, length: Int) {
                        reads += offset
                        bytes.copyInto(into, 0, offset.toInt(), offset.toInt() + length)
                    }
                }
                val id = "a".repeat(32)
                val attempts = ArrayList<String>()
                val seen = EnumMap<SftpDelivery.Phase, Long>(SftpDelivery.Phase::class.java)
                val receipt = object : SftpDelivery.Receipt {
                    override fun progress(phase: SftpDelivery.Phase, count: Long) { seen[phase] = count }
                    override fun beforeCreate() = Unit
                    override fun created(uid: Int) = Unit
                    override fun previousAttempts() = attempts.toTypedArray()
                    override fun beforeResume(attempt: String) { attempts += attempt }
                    override fun resumeCreated(uid: Int) = Unit
                }
                server.untilReady { runCatching { place.progress(server.login, id, content, emptyArray()) { true } }
                    .exceptionOrNull()?.takeIf { "No such file" in it.message.orEmpty() } }

                fun send(resume: Boolean, until: Long = Long.MAX_VALUE) =
                    place.transfer(server.login, id, content, resume, { (seen[SftpDelivery.Phase.WRITE] ?: 0) < until }, receipt)
                assertThrows(IOException::class.java) { send(false, 9L * 1024 * 1024) }
                val kept = place.progress(server.login, id, content, emptyArray()) { true }
                assertEquals(false, kept.published)
                assertTrue("${kept.matched}", kept.matched in 1..(9L * 1024 * 1024 + 32768))

                // Different bytes never continue it.
                val other = bytes.copyOf().also { it[5] = (it[5] + 1).toByte() }
                assertThrows(IOException::class.java) {
                    place.transfer(server.login, id, SftpDelivery.Content.of(other), true, { true }, receipt)
                }
                assertTrue(attempts.isEmpty())

                seen.clear()
                assertTrue(send(true))
                assertEquals(kept.matched, seen[SftpDelivery.Phase.PREFIX])
                assertEquals(bytes.size - kept.matched, seen[SftpDelivery.Phase.WRITE])
                assertEquals("read in full once", null, seen[SftpDelivery.Phase.STAGE_CHECK])
                assertEquals(bytes.size.toLong(), seen[SftpDelivery.Phase.FINAL_CHECK])
                assertTrue(place.progress(server.login, id, content, emptyArray()) { true }.published)
                assertTrue(place.readBack(server.login, id, content.size(), digest) { true })
                val owned = place.forOwner(uid)

                // Retrieval asks only for the rest.
                val received = ByteArrayOutputStream()
                val from = 11L * 1024 * 1024 + 7
                owned.retrieve(server.login, id, content, from, { true }) { offset, data, count ->
                    assertEquals(from + received.size(), offset)
                    received.write(data, 0, count)
                }
                assertArrayEquals(bytes.copyOfRange(from.toInt(), bytes.size), received.toByteArray())

                val target = folder.resolve("copy-$id.bin").toFile()
                java.io.RandomAccessFile(target, "rw").use { it.seek(15_000_000); it.write(bytes[15_000_000] + 1) }
                assertThrows(IOException::class.java) { place.readBack(server.login, id, content.size(), digest) { true } }
                var last = 0L
                assertThrows(IOException::class.java) {
                    owned.retrieve(server.login, id, content, 0, { true }) { offset, _, count -> last = offset + count }
                }
                assertTrue("nothing past the changed byte is handed on", last <= 15_000_000)
                assertTrue(reads.isNotEmpty())
            }
        } finally { work.deleteRecursively() }
    }
}
