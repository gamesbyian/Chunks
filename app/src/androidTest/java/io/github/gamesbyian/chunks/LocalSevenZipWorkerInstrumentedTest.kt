package io.github.gamesbyian.chunks

import android.os.ParcelFileDescriptor
import android.os.IBinder
import android.system.Os
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.openAnonymousDiskFile
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** The actual manifest-declared worker processes a 7-Zip 25.01 encrypted split fixture. */
@RunWith(AndroidJUnit4::class)
class LocalSevenZipWorkerInstrumentedTest {
    @Test fun isolatedWorkerThatMissesItsReplyAllowanceCannotPublishALateResult() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val worker = LocalArchiveWorkerSession(context, LocalSevenZipWorkerService::class.java,
            LocalSevenZipWorkerService.DESCRIPTOR, LocalSevenZipWorkerService.RETIRE, { false }, timeoutMs = 500)
        val connected = AtomicReference<IBinder>()
        val reply = worker.attempt { endpoint ->
            connected.set(endpoint)
            Thread.sleep(1_500)
            "late result"
        }
        assertNull(reply)
        assertFalse(requireNotNull(connected.get()).isBinderAlive)
    }

    @Test fun encryptedSplitRequiresExactBoundsAndPasswordAndRetiresBeforeReportingTheDigest() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val bytes = instrumentation.context.assets.open("chunks/sevenzip/checked-volumes.b64")
            .bufferedReader().use { it.readLines() }.map { Base64.decode(it, Base64.DEFAULT) }
        assertEquals(listOf(1024, 1024), bytes.take(2).map { it.size })
        assertEquals(3, bytes.size)
        withVolumes(bytes) { volumes ->
            fun verify(supplied: List<ArchiveReadOnlyVolume>, password: String): LocalArchiveOutputManifest.Member? {
                val secret = password.toCharArray()
                return try { LocalSevenZipAndroidWorker.verify(context, supplied, secret) { false }?.singleOrNull() }
                finally { secret.fill('\u0000') }
            }
            assertNull(verify(volumes, "wrong-fixture-password"))
            assertNull(verify(volumes.dropLast(1), "chunks-fixture-only"))
            assertNull(verify(listOf(volumes[0], volumes[0], volumes[2]), "chunks-fixture-only"))
            val member = requireNotNull(verify(volumes, "chunks-fixture-only"))
            assertEquals("payload.bin", member.path)
            assertEquals(2300L, member.size)
            assertEquals("345475a88a87a0920938777d89bde1074337a7b1f5c26b1e99a9d9fe692b149b", member.sha256)
            val secret = "chunks-fixture-only".toCharArray()
            try {
                val noPublication = LocalArchiveOutputStage.withVerifiedOutput<Unit>(
                    context.cacheDir, member.size - 1, { false },
                    decodeAndRetire = { output, budget ->
                        LocalSevenZipAndroidWorker.decodeAndRetire(context, volumes, secret, { false }, output, budget, member)
                    }
                ) { _, _ -> error("Oversized member must not reach the publisher") }
                assertNull(noPublication)
                val operation = UUID.randomUUID().toString().replace("-", "")
                val published = requireNotNull(LocalArchiveOutputStage.withVerifiedOutput(
                    context.cacheDir, member.size, { false },
                    decodeAndRetire = { output, budget ->
                        LocalSevenZipAndroidWorker.decodeAndRetire(context, volumes, secret, { false }, output, budget, member)
                    }
                ) { manifest, verified ->
                    assertEquals(listOf(member), manifest.members)
                    OwnedMediaStoreDocumentPublication.publishVerified(context, member.path, "application/octet-stream",
                        verified, member.size, member.sha256, operation, { false })
                })
                try {
                    val bytesRead = requireNotNull(context.contentResolver.openInputStream(published.uri)).use {
                        it.readBytes()
                    }
                    assertEquals(member.size, bytesRead.size.toLong())
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytesRead)
                        .joinToString("") { "%02x".format(it.toInt() and 255) }
                    assertEquals(member.sha256, digest)
                    assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                        OwnedMediaStorePublicationJournal.assess(context, operation).verdict)
                } finally {
                    assertEquals(1, context.contentResolver.delete(published.uri, null, null))
                }
            } finally {
                secret.fill('\u0000')
            }
            for ((index, volume) in volumes.withIndex()) {
                val expected = bytes[index]
                val observed = ByteArray(expected.size)
                assertEquals(expected.size, Os.pread(volume.descriptor.fileDescriptor, observed, 0, observed.size, 0))
                org.junit.Assert.assertArrayEquals(expected, observed)
            }
        }
    }

    @Test fun solidEncryptedMembersVerifyTogetherAndOnlyTheSelectedMemberIsStaged() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val archive = instrumentation.context.assets.open("chunks/sevenzip/checked-members.b64")
            .bufferedReader().use { Base64.decode(it.readText(), Base64.DEFAULT) }
        withVolumes(listOf(archive)) { volumes ->
            val secret = "chunks-fixture-only".toCharArray()
            try {
                val verified = requireNotNull(LocalSevenZipAndroidWorker.verify(context, volumes, secret) { false })
                val expected = listOf("first.txt" to "Verified first member\n", "second.txt" to "Verified second member\n")
                    .map { (name, text) ->
                        val bytes = text.toByteArray()
                        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                            .joinToString("") { "%02x".format(it.toInt() and 255) }
                        LocalArchiveOutputManifest.Member(name, bytes.size.toLong(), digest)
                    }
                assertEquals(expected, verified)
                val selected = expected.last()
                val unknown = LocalArchiveOutputStage.withVerifiedOutput<Unit>(
                    context.cacheDir, selected.size, { false }, decodeAndRetire = { output, budget ->
                        LocalSevenZipAndroidWorker.decodeAndRetire(context, volumes, secret, { false }, output,
                            budget, selected.copy(path = "unreviewed.txt"))
                    }
                ) { _, _ -> error("An absent member must never reach the publisher") }
                assertNull(unknown)
                val independentlyVerified = LocalArchiveOutputStage.withVerifiedOutput(
                    context.cacheDir, selected.size, { false }, decodeAndRetire = { output, budget ->
                        LocalSevenZipAndroidWorker.decodeAndRetire(context, volumes, secret, { false }, output,
                            budget, selected)
                    }
                ) { manifest, bytes ->
                    assertEquals(listOf(selected), manifest.members)
                    bytes.readBytes().toString(Charsets.UTF_8)
                }
                assertEquals("Verified second member\n", independentlyVerified)
            } finally {
                secret.fill('\u0000')
            }
        }
    }

    private fun withVolumes(
        bytes: List<ByteArray>, inspect: (List<ArchiveReadOnlyVolume>) -> Unit
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val volumes = mutableListOf<ArchiveReadOnlyVolume>()
        try {
            for (data in bytes) {
                val writable = openAnonymousDiskFile(context.cacheDir)
                val duplicate = try { ParcelFileDescriptor.dup(writable) } finally { Os.close(writable) }
                val view = duplicate.use { owned ->
                    assertEquals(data.size, Os.pwrite(owned.fileDescriptor, data, 0, data.size, 0))
                    ParcelFileDescriptor.open(File("/proc/self/fd/${owned.fd}"), ParcelFileDescriptor.MODE_READ_ONLY)
                }
                volumes += ArchiveReadOnlyVolume(view, data.size.toLong(), "")
            }
            inspect(volumes)
        } finally {
            volumes.forEach { it.descriptor.close() }
        }
    }
}
