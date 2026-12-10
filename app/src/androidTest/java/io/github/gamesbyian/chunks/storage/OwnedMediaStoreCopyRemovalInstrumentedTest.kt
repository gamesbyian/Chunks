package io.github.gamesbyian.chunks.storage

import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Outcome
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Review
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
}
