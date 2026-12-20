package io.github.gamesbyian.chunks

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.storage.sha256
import org.libtorrent4j.TorrentBuilder
import java.nio.file.Files
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class InstalledSftpDeliveryTest {
    @Test fun recoverAnInterruptedCopyWithoutRewritingThePartial() {
        val fixture = File(InstrumentationRegistry.getInstrumentation().targetContext.dataDir, "sftp-fixture")
        assumeTrue(fixture.isFile)
        val (pin, password) = fixture.readLines()
        val url = "sftp://127.0.0.1:42224/delivery"
        val id = "0123456789abcdef0123456789abcdef"
        val bytes = ByteArray(131071) { (it % 251).toByte() }
        var opened = false
        var blocks = 0
        val receipt = object : SftpDelivery.Receipt {
            override fun beforeCreate() { assertFalse(opened) }
            override fun created() { opened = true }
        }
        val wrong = SftpDelivery(url, "fixture", "SHA256:" + "A".repeat(43))
        assertThrows(IOException::class.java) { wrong.deliver(password, id, bytes, false, { true }, receipt) }
        assertFalse(opened)
        val delivery = SftpDelivery(url, "fixture", pin)
        try {
            delivery.deliver(password, id, bytes, false, { !opened || blocks++ == 0 }, receipt)
            fail("Revocation should stop the transfer")
        } catch (failure: IOException) {
            if (!opened) throw failure
        }
        val altered = bytes.clone().also { it[0] = 42 }
        assertThrows(IOException::class.java) { delivery.deliver(password, id, altered, true, { true }, receipt) }
        assertTrue(delivery.deliver(password, id, bytes, true, { true }, receipt))
        assertTrue(delivery.deliver(password, id, bytes, true, { true }, receipt))
    }

    @Test fun resumeFromTheLocalJournalAndVerifiedHybridSource() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.dataDir, "sftp-fixture")
        assumeTrue(fixture.isFile)
        val (pin, password) = fixture.readLines()
        val destination = SftpDelivery("sftp://127.0.0.1:42224/delivery", "fixture", pin)
        val journal = LocalWebDavReceiptJournal(context.noBackupFilesDir.toPath().resolve("sftp-delivery-receipts"))
        val place = sha256(destination.identity().toByteArray())
        val work = Files.createTempDirectory(context.filesDir.toPath(), "sftp-test-").toFile()
        val dir = work.resolve("source").apply { check(mkdir()) }
        val state = work.resolve("state").apply { check(mkdir()) }
        val bytes = ByteArray(131071) { (it % 239).toByte() }
        val file = dir.resolve("fixture.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
        val identity = TorrentMetainfoReader.inspectV2(torrent).identity
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)).use { engine ->
            engine.start()
            val added = (engine.addStoppedChecked(torrent, dir, identity) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            fun source() = requireNotNull(LocalWebDavDelivery.reviewSource(engine, requireNotNull(engine.exactStatus(identity))))
            val original = LocalSftpDelivery.review(context, source(), destination)
            assertNull(original.prior)
            var checks = 0
            // Revoke on the second block. The transport checks authority on both sides of the native read.
            assertThrows(IOException::class.java) {
                LocalSftpDelivery.send(context, original, password) {
                    journal.findPending(original.source.scope, place)?.etag == null || checks++ < 2
                }
            }
            val recovery = LocalSftpDelivery.review(context, source(), destination)
            assertEquals(original.id, requireNotNull(recovery.prior).id)
            assertFalse(LocalSftpDelivery.send(context, original, password) { true })
            assertTrue(LocalSftpDelivery.send(context, recovery, password) { true })
            assertFalse(LocalSftpDelivery.send(context, recovery, password) { true })
            assertNull(journal.findPending(original.source.scope, place))
            val verified = journal.verified(original.source.scope, place).single()
            assertEquals(original.id, verified.id)
            assertEquals(sha256(bytes), verified.digest)
            assertArrayEquals(bytes, file.readBytes())
        }
        assertTrue(work.deleteRecursively())
    }
}
