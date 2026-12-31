package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceTorrentArchiveTest {
    @get:Rule val files = TemporaryFolder()
    private val raw = ("d4:infod6:lengthi5e4:name8:test.txt" +
        "12:piece lengthi16384e6:pieces20:01234567890123456789ee").toByteArray()
    private val hash get() = TorrentMetainfoReader.preview(raw).infoHashV1
    private fun proof(verified: Boolean = true, environment: String = "local") =
        SourceAddVerification(environment, hash, verified)
    private fun privateDir() = files.newFolder("chunks-private")

    @Test fun keepDoesNotChangeOriginalEvenWithoutAnyAddOutcome() {
        val root = privateDir()
        val original = files.newFile("source.torrent").apply { writeBytes(raw) }
        val result = SourceTorrentArchive(root).apply(
            OriginalTorrentHandling.KEEP, OriginalTorrentOrigin.ANDROID_DOCUMENT,
            raw, null).outcome
        assertEquals(SourceArchiveOutcome.OriginalKept, result)
        assertArrayEquals(raw, original.readBytes())
        assertFalse(File(root, SourceTorrentArchive.DIRECTORY).exists())
    }

    @Test fun archiveRejectsAnythingOtherThanVerifiedNewExactSourceAndDocument() {
        val root = privateDir()
        val archive = SourceTorrentArchive(root)
        val negative = listOf(
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, null).outcome,
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof(verified = false)).outcome,
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof(environment = "")).outcome)
        assertTrue(negative.all { it == SourceArchiveOutcome.UnverifiedAdd })
        assertEquals(SourceArchiveOutcome.NotEligible,
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.MAGNET, raw, proof()).outcome)
        assertEquals(SourceArchiveOutcome.NotEligible,
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.FETCHED_HTTPS, raw, proof()).outcome)
        assertEquals(SourceArchiveOutcome.IdentityMismatch,
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof().copy(
                    expectedInfoHashV1 = "f".repeat(40))).outcome)
        assertEquals(SourceArchiveOutcome.IdentityMismatch,
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, "bad metadata".toByteArray(), proof()).outcome)
        assertFalse(File(root, SourceTorrentArchive.DIRECTORY).exists())
    }

    @Test fun validArchiveIsDurableExactByteCopyAndDeduplicatesAfterReopening() {
        val root = privateDir()
        val original = files.newFile("user-provided.torrent").apply { writeBytes(raw) }
        val first = SourceTorrentArchive(root).apply(
            OriginalTorrentHandling.ARCHIVE,
            OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof())
        assertTrue(first.outcome.toString(), first.outcome is SourceArchiveOutcome.ArchivedCopy)
        val stored = first.outcome as SourceArchiveOutcome.ArchivedCopy
        val reviewed = requireNotNull(first.reviewed)
        assertEquals("test.txt", reviewed.name)
        assertEquals(raw.size.toLong(), reviewed.size)
        assertEquals("$hash-${reviewed.sha256}.torrent", stored.relativeName)
        assertFalse("First commit must be distinguished from an existing copy",
            stored.alreadyPresent)
        assertTrue(stored.relativeName.startsWith(hash + "-"))
        assertTrue(stored.relativeName.endsWith(".torrent"))
        assertFalse("Private URI/filename must not leak into archive identity",
            stored.relativeName.contains("user-provided"))
        val target = File(File(root, SourceTorrentArchive.DIRECTORY), stored.relativeName)
        assertArrayEquals(raw, target.readBytes())
        assertArrayEquals(raw, original.readBytes())
        assertEquals(hash, TorrentMetainfoReader.preview(target.readBytes()).infoHashV1)
        val second = SourceTorrentArchive(root).apply(
            OriginalTorrentHandling.ARCHIVE,
            OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome
        assertEquals(SourceArchiveOutcome.ArchivedCopy(stored.relativeName, true), second)
        assertEquals(1, requireNotNull(target.parentFile.listFiles()).size)
    }

    @Test fun wrongOrCorruptedAlreadyArchivedIdentityRefusesToOverwrite() {
        val root = privateDir()
        val archiver = SourceTorrentArchive(root)
        val result = archiver.apply(OriginalTorrentHandling.ARCHIVE,
            OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome
            as SourceArchiveOutcome.ArchivedCopy
        val target = File(File(root, SourceTorrentArchive.DIRECTORY), result.relativeName)
        val corrupt = "DO NOT OVERWRITE THIS FILE".toByteArray()
        target.writeBytes(corrupt)
        assertEquals(SourceArchiveOutcome.CorruptOrUnsafeArchive,
            archiver.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertArrayEquals(corrupt, target.readBytes())
    }

    @Test fun deleteCanOnlyRequestSeparateApprovalAndNeverTouchesOriginal() {
        val root = privateDir()
        val original = files.newFile("delete-only-by-provider.torrent").apply { writeBytes(raw) }
        val archiver = SourceTorrentArchive(root)
        assertEquals(SourceArchiveOutcome.UnverifiedAdd,
            archiver.apply(OriginalTorrentHandling.DELETE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof(verified = false)).outcome)
        assertEquals(SourceArchiveOutcome.OriginalDeletionRequiresApproval,
            archiver.apply(OriginalTorrentHandling.DELETE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertArrayEquals(raw, original.readBytes())
        assertFalse(File(root, SourceTorrentArchive.DIRECTORY).exists())
    }

    @Test fun symlinkOrUnexpectedArchiveContentFailsClosedWithoutPayloadOrOriginalEffects() {
        val root = privateDir()
        val outside = files.newFolder("outside")
        val archivePath = File(root, SourceTorrentArchive.DIRECTORY).toPath()
        Files.createSymbolicLink(archivePath, outside.toPath())
        assertEquals(SourceArchiveOutcome.CorruptOrUnsafeArchive,
            SourceTorrentArchive(root).apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertEquals(0, requireNotNull(outside.listFiles()).size)
        Files.delete(archivePath)
        Files.createDirectory(archivePath)
        File(archivePath.toFile(), "unrelated.txt").writeText("canary")
        assertEquals(SourceArchiveOutcome.CorruptOrUnsafeArchive,
            SourceTorrentArchive(root).apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertEquals("canary", File(archivePath.toFile(), "unrelated.txt").readText())
    }

    @Test fun boundedCatalogRefusesBeyondMaximumNumberOfCopies() {
        val root = privateDir()
        val directory = File(root, SourceTorrentArchive.DIRECTORY).apply { mkdirs() }
        repeat(SourceTorrentArchive.MAX_ARCHIVED_FILES) { i ->
            File(directory, hash + "-" + i.toString(16).padStart(64, '0') + ".torrent")
                .writeBytes(byteArrayOf())
        }
        assertEquals(SourceArchiveOutcome.ArchiveFull,
            SourceTorrentArchive(root).apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertEquals(SourceTorrentArchive.MAX_ARCHIVED_FILES,
            requireNotNull(directory.listFiles()).size)
    }

    @Test fun excessiveAbandonedPendingFilesFailClosedWithoutDeletingThem() {
        val root = privateDir()
        val directory = File(root, SourceTorrentArchive.DIRECTORY).apply { mkdirs() }
        repeat(SourceTorrentArchive.MAX_ARCHIVED_FILES + 17) { i ->
            File(directory, ".pending-" + i.toString(16) + ".tmp").writeBytes(byteArrayOf())
        }
        assertEquals(SourceArchiveOutcome.CorruptOrUnsafeArchive,
            SourceTorrentArchive(root).apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertEquals(SourceTorrentArchive.MAX_ARCHIVED_FILES + 17,
            requireNotNull(directory.listFiles()).size)
    }

    @Test fun oversizedOrUnparseableInputNeverWrites() {
        val root = privateDir()
        val huge = ByteArray(TorrentMetainfoReader.MAX_BYTES + 1)
        assertEquals(SourceArchiveOutcome.IdentityMismatch,
            SourceTorrentArchive(root).apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, huge, proof()).outcome)
        assertFalse(File(root, SourceTorrentArchive.DIRECTORY).exists())
    }

    @Test fun existingValidCopyCannotBypassAnUnsafeSiblingOrSymlink() {
        val root = privateDir()
        val archive = SourceTorrentArchive(root)
        val confirmed = archive.apply(OriginalTorrentHandling.ARCHIVE,
            OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome as SourceArchiveOutcome.ArchivedCopy
        val dir = File(root, SourceTorrentArchive.DIRECTORY)
        val target = File(dir, confirmed.relativeName)
        val unknown = File(dir, "unrelated-user-document.txt").apply { writeText("unsafe") }
        assertEquals("Dedup must inspect the entire directory, not only the target",
            SourceArchiveOutcome.CorruptOrUnsafeArchive,
            SourceTorrentArchive(root).apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertArrayEquals(raw, target.readBytes())
        assertEquals("unsafe", unknown.readText())
        assertTrue(unknown.delete())

        val outside = files.newFile("external-canary.txt").apply { writeText("canary") }
        Files.createSymbolicLink(File(dir, "other-symlink.torrent").toPath(), outside.toPath())
        assertEquals(SourceArchiveOutcome.CorruptOrUnsafeArchive,
            archive.apply(OriginalTorrentHandling.ARCHIVE,
                OriginalTorrentOrigin.ANDROID_DOCUMENT, raw, proof()).outcome)
        assertArrayEquals(raw, target.readBytes())
        assertEquals("canary", outside.readText())
    }

    @Test fun separateInstancesCannotBothConsumeTheLastArchiveSlot() {
        val root = privateDir()
        val dir = File(root, SourceTorrentArchive.DIRECTORY).apply { assertTrue(mkdir()) }
        repeat(SourceTorrentArchive.MAX_ARCHIVED_FILES - 1) { i ->
            File(dir, hash + "-" + i.toString(16).padStart(64, '0') + ".torrent")
                .writeBytes(byteArrayOf())
        }
        fun distinct(name: String): ByteArray =
            ("d4:infod6:lengthi5e4:name${name.length}:${name}" +
                "12:piece lengthi16384e6:pieces20:01234567890123456789ee").toByteArray()
        val payloads = listOf(distinct("race-one.bin"), distinct("race-two.bin"))
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        try {
            val attempts = payloads.map { bytes ->
                pool.submit<SourceArchiveOutcome> {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    val exact = TorrentMetainfoReader.preview(bytes).infoHashV1
                    SourceTorrentArchive(root).apply(OriginalTorrentHandling.ARCHIVE,
                        OriginalTorrentOrigin.ANDROID_DOCUMENT, bytes,
                        SourceAddVerification("local", exact, verifiedNew = true)).outcome
                }
            }
            assertTrue("Both independent archive instances must reach the quota race",
                ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            val observed = attempts.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals("Only one new identity may be admitted under a shared cap",
                1, observed.count { it is SourceArchiveOutcome.ArchivedCopy })
            assertEquals(1, observed.count { it == SourceArchiveOutcome.ArchiveFull })
            assertEquals(SourceTorrentArchive.MAX_ARCHIVED_FILES,
                requireNotNull(dir.listFiles()).size)
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }


    @Test fun onlyFullVerifiedDefinitionsCanArchiveOrRequestSeparateDocumentDeletion() {
        val root = privateDir()
        val archive = SourceTorrentArchive(root)
        val payload = ByteArray(32_769) { it.toByte() }
        val entry = TorrentMetainfoBuilder.Entry(listOf("sample"), payload.size.toLong()) { payload.inputStream() }
        for (hybrid in listOf(false, true)) {
            val request = TorrentMetainfoBuilder.Request("sample", listOf(entry), pieceLength = 16_384, hybrid = hybrid)
            val created = TorrentMetainfoBuilder.buildForShare(request, v2Only = !hybrid)
            val bytes = created.torrent
            val v2 = requireNotNull(created.infoHashV2)
            val v1 = (created as? TorrentMetainfoBuilder.Result)?.infoHashV1
            val proof = SourceAddVerification("local", v1, true, v2)
            fun apply(proof: SourceAddVerification, handling: OriginalTorrentHandling) =
                archive.apply(handling, OriginalTorrentOrigin.ANDROID_DOCUMENT, bytes, proof).outcome
            for (handling in listOf(OriginalTorrentHandling.ARCHIVE, OriginalTorrentHandling.DELETE)) {
                val collision = v2.dropLast(1) + if (v2.last() == 'a') "b" else "a"
                assertEquals(SourceArchiveOutcome.IdentityMismatch, apply(proof.copy(verifiedV2 = collision), handling))
                assertEquals(SourceArchiveOutcome.IdentityMismatch, apply(proof.copy(verifiedV2 = null), handling))
                assertEquals(SourceArchiveOutcome.IdentityMismatch, apply(proof.copy(expectedInfoHashV1 = "0".repeat(40)), handling))
                assertEquals("a 40-character v2 locator is not the full digest", SourceArchiveOutcome.IdentityMismatch,
                    apply(proof.copy(expectedInfoHashV1 = v2.take(40), verifiedV2 = null), handling))
                assertEquals(SourceArchiveOutcome.UnverifiedAdd, apply(proof.copy(exactEnvironmentId = ""), handling))
                assertEquals(SourceArchiveOutcome.UnverifiedAdd, apply(proof.copy(verifiedNew = false), handling))
            }
            val archived = apply(proof, OriginalTorrentHandling.ARCHIVE) as SourceArchiveOutcome.ArchivedCopy
            val prefix = listOfNotNull(v1, v2).joinToString("-") + "-"
            assertTrue(archived.relativeName.substringAfterLast('/').startsWith(prefix))
            assertArrayEquals(bytes, File(File(root, SourceTorrentArchive.DIRECTORY), archived.relativeName).readBytes())
            assertTrue((apply(proof, OriginalTorrentHandling.ARCHIVE) as SourceArchiveOutcome.ArchivedCopy).alreadyPresent)
            assertEquals(SourceArchiveOutcome.OriginalDeletionRequiresApproval, apply(proof, OriginalTorrentHandling.DELETE))
        }
        assertTrue(archive.apply(OriginalTorrentHandling.ARCHIVE, OriginalTorrentOrigin.ANDROID_DOCUMENT,
            raw, proof()).outcome is SourceArchiveOutcome.ArchivedCopy)
    }
}
