package io.github.gamesbyian.chunks

import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalArchiveOutputStageInstrumentedTest {
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun row(name: String, bytes: ByteArray) = "${bytes.size}:$name:${hash(bytes)}\n"

    @Test fun anonymousWriteOnlyOutputIsVerifiedBeforeConsumptionAndNeverCreatesNames() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "archive-output-" + System.nanoTime()).apply { assertTrue(mkdir()) }
        val canary = File(root, "foreign.bin").apply { writeText("keep") }
        val a = byteArrayOf(1, 2, 3)
        val b = byteArrayOf(4, 5)
        val wire = row("one.bin", a) + row("empty.bin", byteArrayOf()) + row("two.bin", b)
        try {
            var entered = 0
            fun attempt(payload: ByteArray, manifest: String?, cancel: Boolean = false): ByteArray? =
                LocalArchiveOutputStage.withVerifiedOutput(root, 5, { cancel }, { writer, budget ->
                    entered++
                    assertEquals(5L, budget)
                    val fd = writer.fileDescriptor
                    assertEquals(0L, Os.fstat(fd).st_nlink)
                    assertEquals(OsConstants.O_WRONLY,
                        Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE)
                    assertTrue(runCatching { Os.read(fd, ByteArray(1), 0, 1) }.isFailure)
                    assertNull(LocalArchiveOutputStage.withVerifiedOutput(root, 5, { false },
                        { _, _ -> error("overlapping decoder") }, { _, _ -> error("overlapping consumer") }))
                    assertEquals(payload.size, Os.write(fd, payload, 0, payload.size))
                    manifest
                }, { observed, input ->
                    assertEquals(5L, observed.size)
                    assertEquals(listOf("one.bin", "empty.bin", "two.bin"), observed.members.map { it.path })
                    input.readBytes()
                })
            assertArrayEquals(a + b, requireNotNull(attempt(a + b, wire)))
            assertNull(attempt(a + byteArrayOf(4, 6), wire))
            assertNull(attempt(a, wire))
            assertNull(attempt(a + b + byteArrayOf(9), wire))
            assertNull(attempt(a + b, null))
            assertNull(attempt(a + b, wire, true))
            assertEquals(5, entered)
            assertArrayEquals(a + b, requireNotNull(attempt(a + b, wire)))
            assertEquals(listOf("foreign.bin"), root.list()!!.toList())
            assertEquals("keep", canary.readText())
        } finally { root.deleteRecursively() }
    }
}
