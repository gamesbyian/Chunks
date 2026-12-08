package io.github.gamesbyian.chunks

import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.openAnonymousDiskFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** The actual manifest-declared worker processes a 7-Zip 25.01 encrypted split fixture. */
@RunWith(AndroidJUnit4::class)
class LocalSevenZipWorkerInstrumentedTest {
    @Test fun encryptedSplitRequiresExactBoundsAndPasswordAndRetiresBeforeReportingTheDigest() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val bytes = instrumentation.context.assets.open("chunks/sevenzip/checked-volumes.b64")
            .bufferedReader().use { it.readLines() }.map { Base64.decode(it, Base64.DEFAULT) }
        assertEquals(listOf(1024, 1024), bytes.take(2).map { it.size })
        assertEquals(3, bytes.size)
        val volumes = mutableListOf<LocalArchiveDiskStage.ReadOnlyVolume>()
        try {
            for (data in bytes) {
                val writable = openAnonymousDiskFile(context.cacheDir)
                val duplicate = try { ParcelFileDescriptor.dup(writable) } finally { Os.close(writable) }
                val view = duplicate.use { owned ->
                    assertEquals(data.size, Os.pwrite(owned.fileDescriptor, data, 0, data.size, 0))
                    ParcelFileDescriptor.open(File("/proc/self/fd/${owned.fd}"), ParcelFileDescriptor.MODE_READ_ONLY)
                }
                volumes += LocalArchiveDiskStage.ReadOnlyVolume(view, data.size.toLong(), "")
            }
            fun verify(supplied: List<LocalArchiveDiskStage.ReadOnlyVolume>, password: String): LocalArchiveOutputManifest.Member? {
                val secret = password.toCharArray()
                return try { LocalSevenZipAndroidWorker.verify(context, supplied, secret) { false } }
                finally { secret.fill('\u0000') }
            }
            assertNull(verify(volumes, "wrong-fixture-password"))
            assertNull(verify(volumes.dropLast(1), "chunks-fixture-only"))
            assertNull(verify(listOf(volumes[0], volumes[0], volumes[2]), "chunks-fixture-only"))
            val member = verify(volumes, "chunks-fixture-only")
            assertEquals("payload.bin", member?.path)
            assertEquals(2300L, member?.size)
            assertEquals("345475a88a87a0920938777d89bde1074337a7b1f5c26b1e99a9d9fe692b149b", member?.sha256)
            for ((index, volume) in volumes.withIndex()) {
                val expected = bytes[index]
                val observed = ByteArray(expected.size)
                assertEquals(expected.size, Os.pread(volume.descriptor.fileDescriptor, observed, 0, observed.size, 0))
                org.junit.Assert.assertArrayEquals(expected, observed)
            }
        } finally {
            volumes.forEach { it.descriptor.close() }
        }
    }
}
