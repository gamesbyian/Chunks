package io.github.gamesbyian.chunks.storage

import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Outcome
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Review
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * O104 on emulator API29/35: only disposable rows this test publishes are
 * touched. Every remaining row is deleted by its exact URI in teardown.
 */
@RunWith(AndroidJUnit4::class)
class OwnedMediaStoreCopyRemovalInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver

    private fun publish(name: String, seed: Int): Pair<OwnedMediaStoreDocumentPublication.Receipt, ByteArray> {
        val bytes = ByteArray(300_007 + seed) { ((it * 31 + seed) % 253).toByte() }
        return OwnedMediaStoreDocumentPublication.publish(context, name, "application/octet-stream", bytes) to bytes
    }

    private fun present(uri: android.net.Uri): Boolean {
        val cursor = if (Build.VERSION.SDK_INT < 30) resolver.query(MediaStore.setIncludePending(uri),
            arrayOf(MediaStore.MediaColumns._ID), null, null, null)
        else resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }, null)
        return requireNotNull(cursor).use { it.count == 1 }
    }

    private fun bytesOf(uri: android.net.Uri): ByteArray =
        requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private fun cleanup(vararg uris: android.net.Uri) {
        uris.filter { present(it) }.forEach { assertEquals(1, resolver.delete(it, null, null)) }
    }

    private fun ready(review: Review): OwnedMediaStoreCopyRemoval.Reviewed {
        assertTrue(review.toString(), review is Review.Ready)
        return (review as Review.Ready).target
    }

    @Test fun independentAllocationRequiresUnchangedReceiptsAndKeepsBothCopiesIntact() {
        val (first, one) = publish("allocation-one.chunksnap", 7)
        val owned = mutableListOf(first.uri)
        try {
            val (second, two) = publish("allocation-two.chunksnap", 8)
            owned += second.uri
            val samples = listOf(first, second).map { target ->
                val evidence = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, target.operationId))
                assertEquals(null, OwnedDownloadsReplace.allocation(context, evidence.copy(expectedSize = 1), emptyList()))
                val allocation = requireNotNull(OwnedDownloadsReplace.allocation(context, evidence, emptyList()))
                assertTrue(requireNotNull(allocation.allocatedBytes) >= 0)
                assertEquals(emptyList<Any>(), OwnedMediaStoreCopyRemoval.attempts(context, target.operationId))
                allocation
            }
            val estimate = io.github.gamesbyian.chunks.model.StorageCleanupPreview.inspectBatch(samples)
            assertEquals(samples.sumOf { requireNotNull(it.allocatedBytes) }, estimate.potentialReleasedBytes)
            assertArrayEquals(one, bytesOf(first.uri))
            assertArrayEquals(two, bytesOf(second.uri))
        } finally {
            cleanup(*owned.toTypedArray())
        }
    }

    @Test fun removesOnlyTheReviewedCopyAndReportsItAbsentFromAFreshRead() {
        val (target, _) = publish("removal-target.chunksnap", 1)
        val (other, otherBytes) = publish("removal-other.chunksnap", 2)
        try {
            assertEquals(null, OwnedMediaStoreCopyRemoval.status(context, target.operationId))
            val reviewed = ready(OwnedMediaStoreCopyRemoval.review(context, target.operationId, emptyList()))
            assertEquals(target.uri, reviewed.uri)
            assertEquals(target.sizeBytes, reviewed.sizeBytes)
            assertNotNull(reviewed.allocatedBytes)
            val result = OwnedMediaStoreCopyRemoval.remove(context, reviewed, emptyList())
            assertEquals(result.message, Outcome.REMOVED, result.outcome)
            assertTrue(!present(target.uri))
            assertEquals(Outcome.REMOVED, OwnedMediaStoreCopyRemoval.status(context, target.operationId)?.outcome)
            val record = OwnedMediaStoreCopyRemoval.attempts(context, target.operationId)!!.single()
            assertEquals(OwnedMediaStoreCopyRemoval.AttemptState.ANSWERED, record.state)
            assertEquals(1, record.answeredCount)
            // The unrelated copy is untouched, byte for byte.
            assertArrayEquals(otherBytes, bytesOf(other.uri))
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                OwnedMediaStorePublicationJournal.assess(context, other.operationId).verdict)
            // Once removed it cannot be reviewed for removal again.
            assertTrue(OwnedMediaStoreCopyRemoval.review(context, target.operationId, emptyList()) is Review.Blocked)
        } finally {
            cleanup(target.uri, other.uri)
        }
    }

    @Test fun aBatchRemovesOnlyItsCheckedCopiesAndKeepsAnUnchosenOne() {
        val published = (1..3).map { publish("cleanup-$it.chunksnap", 20 + it) }
        val ids = published.map { it.first.operationId }
        try {
            val batch = io.github.gamesbyian.chunks.DownloadsCleanupBatch
            fun listed() = requireNotNull(batch.list(context)).copies.filter { it.operationId in ids }
            assertEquals(ids.toSet(), listed().map { it.operationId }.toSet())
            val chosen = listed().filter { it.operationId != ids[2] }
            val checked = requireNotNull(batch.check(chosen, { true }, {}) {
                OwnedMediaStoreCopyRemoval.review(context, it.operationId, emptyList())
            })
            assertEquals(2, checked.ready.size)
            assertNotNull(checked.allocated)
            val removed = batch.remove(checked.ready, { true }) { OwnedMediaStoreCopyRemoval.remove(context, it, emptyList()) }
            assertEquals(listOf(Outcome.REMOVED, Outcome.REMOVED), removed.map { it.result?.outcome })
            assertEquals(listOf(false, false, true), published.map { present(it.first.uri) })
            assertArrayEquals(published[2].second, bytesOf(published[2].first.uri))
            assertEquals("a removed copy is no longer offered", listOf(ids[2]), listed().map { it.operationId })
        } finally {
            cleanup(*published.map { it.first.uri }.toTypedArray())
        }
    }

    @Test fun aCopyWhoseBytesChangedAfterReviewIsKept() {
        val (target, bytes) = publish("removal-changed.chunksnap", 3)
        try {
            val reviewed = ready(OwnedMediaStoreCopyRemoval.review(context, target.operationId, emptyList()))
            val changed = bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
            requireNotNull(resolver.openOutputStream(target.uri, "wt")).use { it.write(changed) }
            val result = OwnedMediaStoreCopyRemoval.remove(context, reviewed, emptyList())
            assertEquals(result.message, Outcome.BLOCKED, result.outcome)
            assertTrue(present(target.uri))
            assertArrayEquals(changed, bytesOf(target.uri))
            assertEquals(emptyList<Any>(), OwnedMediaStoreCopyRemoval.attempts(context, target.operationId))
        } finally {
            cleanup(target.uri)
        }
    }

    @Test fun anUnreadTransferInventoryOrASaveFolderAboveTheCopyKeepsIt() {
        val (target, bytes) = publish("removal-shared.chunksnap", 4)
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).path
        try {
            assertTrue(OwnedMediaStoreCopyRemoval.review(context, target.operationId, null) is Review.Blocked)
            assertTrue(OwnedMediaStoreCopyRemoval.review(context, target.operationId, listOf(downloads)) is Review.Blocked)
            assertTrue(OwnedMediaStoreCopyRemoval.review(context, target.operationId,
                listOf("$downloads/${OwnedMediaStoreDocumentPublication.EXPORT_FOLDER}/Season 1")) is Review.Blocked)
            // Reviewed with no transfers, then a transfer appears that saves above the copy.
            val reviewed = ready(OwnedMediaStoreCopyRemoval.review(context, target.operationId, emptyList()))
            assertEquals(Outcome.BLOCKED, OwnedMediaStoreCopyRemoval.remove(context, reviewed, listOf(downloads)).outcome)
            assertEquals(Outcome.BLOCKED, OwnedMediaStoreCopyRemoval.remove(context, reviewed, null).outcome)
            assertTrue(present(target.uri))
            assertArrayEquals(bytes, bytesOf(target.uri))
            assertEquals(emptyList<Any>(), OwnedMediaStoreCopyRemoval.attempts(context, target.operationId))

            var active = true
            val revoked = OwnedMediaStoreCopyRemoval.remove(context, reviewed, emptyList(), current = { active }) {
                active = false
            }
            assertEquals(Outcome.BLOCKED, revoked.outcome)
            assertTrue(present(target.uri))
            assertArrayEquals(bytes, bytesOf(target.uri))
            val attempt = requireNotNull(OwnedMediaStoreCopyRemoval.attempts(context, target.operationId)).single()
            assertEquals(OwnedMediaStoreCopyRemoval.AttemptState.PREPARED, attempt.state)
        } finally {
            cleanup(target.uri)
        }
    }

    @Test fun aRemovalThatCannotBeRecordedFirstIsNeverSent() {
        val (target, bytes) = publish("removal-unrecorded.chunksnap", 5)
        try {
            val reviewed = ready(OwnedMediaStoreCopyRemoval.review(context, target.operationId, emptyList()))
            val result = OwnedMediaStoreCopyRemoval.remove(context, reviewed, emptyList()) {
                throw IOException("injected: request record not durable")
            }
            assertEquals(result.message, Outcome.BLOCKED, result.outcome)
            assertTrue(present(target.uri))
            assertArrayEquals(bytes, bytesOf(target.uri))
            assertEquals(OwnedMediaStoreCopyRemoval.AttemptState.PREPARED,
                OwnedMediaStoreCopyRemoval.attempts(context, target.operationId)!!.single().state)
            // An attempt that was never sent does not block a later explicit one, under a new record.
            val again = ready(OwnedMediaStoreCopyRemoval.review(context, target.operationId, emptyList()))
            assertEquals(1, again.attempt)
            assertEquals(Outcome.REMOVED, OwnedMediaStoreCopyRemoval.remove(context, again, emptyList()).outcome)
            assertTrue(!present(target.uri))
        } finally {
            cleanup(target.uri)
        }
    }

    @Test fun replacesOnlyTheExactReviewedRowWithIndependentReadbackAndNoReplay() {
        val old = ByteArray(300_017) { (it % 71).toByte() }
        val next = ByteArray(old.size) { (it % 97).toByte() }
        val source = OwnedMediaStoreDocumentPublication.publish(context, "episode.chunksnap", "application/octet-stream", next)
        val target = OwnedMediaStoreDocumentPublication.publish(context, "episode.chunksnap", "application/octet-stream", old)
        val (other, canary) = publish("episode.chunksnap", 4)
        try {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                val review = requireNotNull(OwnedDownloadsReplace.review(context, engine, source.operationId, target.operationId))
                assertEquals(target.publishedName, review.target.name)
                assertEquals(OwnedReplacement.Result.BLOCKED, OwnedDownloadsReplace.replace(context, engine, review) { false })
                assertArrayEquals(old, bytesOf(target.uri))
                assertEquals(null, OwnedDownloadsReplace.inspect(context, target.operationId))
                assertEquals(OwnedReplacement.Result.VERIFIED, OwnedDownloadsReplace.replace(context, engine, review) { true })
                assertArrayEquals(next, bytesOf(target.uri))
                assertArrayEquals(next, bytesOf(source.uri))
                assertArrayEquals(canary, bytesOf(other.uri))
                assertEquals(OwnedReplacement.Result.BLOCKED, OwnedDownloadsReplace.replace(context, engine, review) { true })
            }
            assertEquals(OwnedReplacement.Result.MATCH, OwnedDownloadsReplace.inspect(context, target.operationId))
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION,
                OwnedMediaStorePublicationJournal.assess(context, target.operationId).verdict)
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                OwnedMediaStorePublicationJournal.assess(context, source.operationId).verdict)
            assertArrayEquals(canary, bytesOf(other.uri))
        } finally { cleanup(target.uri, source.uri, other.uri) }
    }

    @Test fun growsOnlyAnExplicitlyReviewedSmallerTargetAndReadsBothFilesAgain() {
        val (source, bytes) = publish("grow.chunksnap", 19)
        val old = ByteArray(17_007) { 11 }
        val target = OwnedMediaStoreDocumentPublication.publish(context, "grow.chunksnap", "application/octet-stream", old)
        val (other, canary) = publish("grow.chunksnap", 20)
        try {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                fun review(grow: Boolean) = OwnedDownloadsReplace.review(context, engine, source.operationId,
                    target.operationId, grow)
                assertEquals(null, review(false))
                assertEquals(null, OwnedDownloadsReplace.review(context, engine, target.operationId, source.operationId, true))
                val approved = requireNotNull(review(true))
                assertEquals(old.size.toLong(), approved.target.size)
                assertEquals(bytes.size.toLong(), approved.source.size)
                assertEquals(OwnedReplacement.Result.BLOCKED, OwnedDownloadsReplace.replace(context, engine, approved) { false })
                assertArrayEquals(old, bytesOf(target.uri))
                val result = OwnedDownloadsReplace.replace(context, engine, approved) { true }
                assertTrue(result == OwnedReplacement.Result.VERIFIED || result == OwnedReplacement.Result.UNKNOWN)
                // A MediaStore scan after descriptor close may publish the new size asynchronously.
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                while (OwnedDownloadsReplace.inspect(context, target.operationId) != OwnedReplacement.Result.MATCH &&
                    android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
                assertEquals(OwnedReplacement.Result.MATCH, OwnedDownloadsReplace.inspect(context, target.operationId))
                assertArrayEquals(bytes, bytesOf(target.uri))
                assertArrayEquals(bytes, bytesOf(source.uri))
                assertEquals(OwnedReplacement.Result.BLOCKED, OwnedDownloadsReplace.replace(context, engine, approved) { true })
                assertArrayEquals(canary, bytesOf(other.uri))
            }
            assertEquals(OwnedReplacement.Result.MATCH, OwnedDownloadsReplace.inspect(context, target.operationId))
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION,
                OwnedMediaStorePublicationJournal.assess(context, target.operationId).verdict)
        } finally { cleanup(target.uri, source.uri, other.uri) }
    }

    @Test fun interruptedGrowthReportsOnlyAStableVerifiedPrefixAndNeverRetries() {
        val (source, bytes) = publish("prefix.chunksnap", 21)
        val target = OwnedMediaStoreDocumentPublication.publish(context, "prefix.chunksnap",
            "application/octet-stream", ByteArray(17_007) { 7 })
        val (other, canary) = publish("prefix.chunksnap", 22)
        try {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                val approved = requireNotNull(OwnedDownloadsReplace.review(context, engine,
                    source.operationId, target.operationId, grow = true))
                // Simulate death after the first positional write on our own disposable row.
                val root = context.noBackupFilesDir.toPath().resolve("downloads-replacements")
                java.nio.file.Files.createDirectories(root)
                ExclusiveFsyncJournal.create(root, target.operationId).use { it.append(approved.intent()) }
                val prefix = bytes.copyOf(32_768)
                fun write(data: ByteArray) {
                    requireNotNull(resolver.openFileDescriptor(target.uri, "rw")).use {
                        assertEquals(data.size, android.system.Os.pwrite(it.fileDescriptor, data, 0, data.size, 0L))
                        android.system.Os.fsync(it.fileDescriptor)
                    }
                }
                write(prefix)
                fun inspect() = OwnedDownloadsReplace.inspect(context, target.operationId)
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                while (inspect() != OwnedReplacement.Result.PREFIX &&
                    android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
                assertEquals(OwnedReplacement.Result.PREFIX, inspect())
                assertEquals(OwnedReplacement.Result.BLOCKED, OwnedDownloadsReplace.replace(context, engine, approved) { true })
                assertArrayEquals(prefix, bytesOf(target.uri))
                prefix[0] = (prefix[0].toInt() xor 1).toByte()
                write(prefix)
                assertEquals(OwnedReplacement.Result.UNKNOWN, inspect())
                assertArrayEquals(prefix, bytesOf(target.uri))
                assertArrayEquals(bytes, bytesOf(source.uri))
                assertArrayEquals(canary, bytesOf(other.uri))
            }
        } finally { cleanup(target.uri, source.uri, other.uri) }
    }

    @Test fun changedSameSizeTargetOrDifferentSizeSourceCannotAuthorizeReplacement() {
        val (source, original) = publish("changed.chunksnap", 12)
        val (other, canary) = publish("changed.chunksnap", 13)
        val old = ByteArray(original.size) { 1 }
        val foreign = ByteArray(original.size) { 2 }
        val target = OwnedMediaStoreDocumentPublication.publish(context, "changed.chunksnap", "application/octet-stream", old)
        try {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                assertEquals(null, OwnedDownloadsReplace.review(context, engine, other.operationId, target.operationId))
                assertEquals(null, OwnedDownloadsReplace.review(context, engine, target.operationId, target.operationId))
                val review = requireNotNull(OwnedDownloadsReplace.review(context, engine, source.operationId, target.operationId))
                requireNotNull(resolver.openOutputStream(target.uri, "wt")).use { it.write(foreign) }
                assertArrayEquals(foreign, bytesOf(target.uri))
                assertEquals(OwnedReplacement.Result.BLOCKED, OwnedDownloadsReplace.replace(context, engine, review) { true })
                assertArrayEquals(foreign, bytesOf(target.uri))
                assertArrayEquals(original, bytesOf(source.uri))
                assertArrayEquals(canary, bytesOf(other.uri))
                assertEquals(null, OwnedDownloadsReplace.inspect(context, target.operationId))
            }
        } finally { cleanup(target.uri, source.uri, other.uri) }
    }
}
