package io.github.gamesbyian.chunks

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.SftpDelivery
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
}
