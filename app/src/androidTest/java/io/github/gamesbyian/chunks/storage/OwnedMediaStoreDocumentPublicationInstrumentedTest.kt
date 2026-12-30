package io.github.gamesbyian.chunks.storage

import android.content.ContentValues
import android.os.Environment
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.DownloadsPublicationHistory
import java.io.IOException
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Only disposable MediaStore rows on emulator API29/35. No arbitrary SAF URI,
 * native torrent data, existing user file or external server is touched.
 */
@RunWith(AndroidJUnit4::class)
class OwnedMediaStoreDocumentPublicationInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver

    /** #2104: what the provider still says about a row that cleanup could not delete. */
    private fun rowState(uri: android.net.Uri): String = runCatching {
        if (Build.VERSION.SDK_INT < 30) {
            // API 29 has no trashed state or match arguments.
            return@runCatching resolver.query(MediaStore.setIncludePending(uri),
                arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) "(row absent)" else "(isPending=${cursor.getInt(0)} rows=${cursor.count})"
            } ?: "(query returned no cursor)"
        }
        val bundle = android.os.Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED),
            bundle, null)?.use { cursor ->
            if (!cursor.moveToFirst()) "(row absent)"
            else "(isPending=${cursor.getInt(0)} isTrashed=${cursor.getInt(1)} rows=${cursor.count})"
        } ?: "(query returned no cursor)"
    }.getOrElse { "(state unreadable: ${it.javaClass.simpleName})" }

    /**
     * Exact-row teardown that still fails the test when the row cannot be
     * deleted, but never REPLACES an earlier assertion failure (#2104): the
     * cleanup failure is attached to the primary failure as suppressed.
     */
    private fun deleteExactRow(primary: Throwable?, uri: android.net.Uri) {
        val failure = try {
            val deleted = resolver.delete(uri, null, null)
            if (deleted == 1) null
            else AssertionError("Exact test row cleanup deleted $deleted rows, expected 1: $uri " + rowState(uri))
        } catch (cleanup: Throwable) {
            AssertionError("Exact test row cleanup threw for $uri " + rowState(uri), cleanup)
        }
        if (failure != null) {
            if (primary != null) primary.addSuppressed(failure) else throw failure
        }
    }

    @Test fun createsFreshPendingRowThenPublishesOnlyAfterIndependentByteReadback() {
        val contents = ByteArray(513_029) { ((it * 37 + 13) % 251).toByte() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(contents)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val created = contents.inputStream().use {
            OwnedMediaStoreDocumentPublication.publishVerified(context,
                "storage-evidence.chunksnap", "application/octet-stream", it, contents.size.toLong(), digest)
        }
        var primary: Throwable? = null
        try {
            assertTrue(created.publishedName.startsWith("storage-evidence-"))
            assertTrue(created.publishedName.endsWith(".chunksnap"))
            assertEquals(contents.size.toLong(), created.sizeBytes)
            assertEquals(digest, created.sha256)
            val readback = requireNotNull(resolver.openInputStream(created.uri)).use {
                it.readBytes()
            }
            assertArrayEquals(contents, readback)
            val projection = arrayOf(MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH)
            requireNotNull(resolver.query(created.uri, projection, null, null, null)).use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
                assertEquals(context.packageName, it.getString(1))
                assertEquals(Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/",
                    it.getString(2))
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            // Emulator-owned, returned-id fixture ONLY, after positive proof.
            deleteExactRow(primary, created.uri)
        }
    }

    @Test fun anExistingOwnedDownloadWithSimilarNameRetainsItsExactBytes() {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val marker = UUID.randomUUID().toString().replace("-", "")
        val original = ("FOREIGN-CANARY-" + marker).toByteArray()
        val canary = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "storage-evidence-$marker.json")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        var published: OwnedMediaStoreDocumentPublication.Receipt? = null
        try {
            requireNotNull(resolver.openOutputStream(canary, "w")).use { it.write(original) }
            assertEquals(1, resolver.update(canary, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            published = OwnedMediaStoreDocumentPublication.publish(context,
                "storage-evidence-$marker.json", "application/json", byteArrayOf(4, 7, 1))
            assertNotEquals(canary, published.uri)
            assertArrayEquals(original,
                requireNotNull(resolver.openInputStream(canary)).use { it.readBytes() })
            assertArrayEquals(byteArrayOf(4, 7, 1),
                requireNotNull(resolver.openInputStream(published.uri)).use { it.readBytes() })
        } finally {
            published?.let { resolver.delete(it.uri, null, null) }
            resolver.delete(canary, null, null)
        }
    }

    @Test fun malformedOrCancelledRequestDoesNotCreateAProviderDocument() {
        try {
            OwnedMediaStoreDocumentPublication.publish(
                context, "../outside.txt", "text/plain", byteArrayOf(1))
            throw AssertionError("Traversal name was accepted")
        } catch (_: IllegalArgumentException) { }
        try {
            OwnedMediaStoreDocumentPublication.publish(
                context, "valid-report.txt", "text/plain", byteArrayOf(1),
                cancelled = { true })
            throw AssertionError("Cancelled request was admitted")
        } catch (_: IOException) { }
        assertFalse("No invalid request may create an ordinary filesystem path",
            java.io.File(context.cacheDir, "outside.txt").exists())
    }

    @Test fun durableExclusiveJournalConfirmsOnlyAnUnchangedExactPublishedRow() {
        val root = OwnedMediaStorePublicationJournal.journalRoot(context)
        val originalIds = root.toFile().list().orEmpty().toSet()
        val contents = ByteArray(151_411) { (it * 17 + 1).toByte() }
        val receipt = OwnedMediaStoreDocumentPublication.publish(context,
            "durable-journal-test.txt", "text/plain", contents)
        var primary: Throwable? = null
        try {
            val created = root.toFile().list().orEmpty().toSet() - originalIds
            assertEquals("One exclusive new journal per publication", 1, created.size)
            val id = requireNotNull(created.single().removeSuffix(".log"))
            assertEquals("Receipt must link directly to its exact durable operation",
                receipt.operationId, id)
            val recorded = OwnedMediaStorePublicationJournal.parse(id,
                io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
                    .readCompleteLines(root.resolve("${id}.log")))
            assertEquals(OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED,
                recorded?.phase)
            assertEquals(receipt.uri.toString(), recorded?.rowUri)
            val discovered = requireNotNull(DownloadsPublicationHistory.recent(context))
                .rows.single { it.operationId == id }
            assertEquals(recorded, discovered.recorded)
            assertEquals(receipt.publishedName, discovered.recorded?.requestedName)
            val verified = OwnedMediaStorePublicationJournal.assess(context, id)
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED, verified.verdict)
            assertEquals(recorded, verified.publishedEvidence)
            requireNotNull(resolver.openFileDescriptor(receipt.uri, "rw")).use {
                val corrupt = byteArrayOf(99, 88)
                assertEquals(corrupt.size,
                    android.system.Os.pwrite(it.fileDescriptor, corrupt, 0, corrupt.size, 0L))
                android.system.Os.fsync(it.fileDescriptor)
            }
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION,
                OwnedMediaStorePublicationJournal.assess(context, id).verdict)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            // Only the exact test-created row, never a guessed name/path.
            deleteExactRow(primary, receipt.uri)
        }
    }

    @Test fun cancellationAfterJournaledRowPreservesAmbiguousPendingObjectForReview() {
        val root = OwnedMediaStorePublicationJournal.journalRoot(context)
        val before = root.toFile().list().orEmpty().toSet()
        try {
            OwnedMediaStoreDocumentPublication.publish(context,
                "cancelled-journal-test.txt", "text/plain", byteArrayOf(1, 2, 3),
                cancelled = {
                    val name = (root.toFile().list().orEmpty().toSet() - before).singleOrNull()
                    name != null && publicationEvidence(name.removeSuffix(".log"))?.phase ==
                        OwnedMediaStorePublicationJournal.Phase.ROW_RECEIVED
                })
            throw AssertionError("Cancelled pending publication was accepted")
        } catch (_: IOException) { }
        val newFiles = root.toFile().list().orEmpty().toSet() - before
        assertEquals(1, newFiles.size)
        val id = newFiles.single().removeSuffix(".log")
        val evidence = requireNotNull(OwnedMediaStorePublicationJournal.parse(
            id, ExclusiveFsyncJournal.readCompleteLines(root.resolve("${id}.log"))))
        assertEquals(OwnedMediaStorePublicationJournal.Phase.ROW_RECEIVED, evidence.phase)
        val uri = android.net.Uri.parse(requireNotNull(evidence.rowUri))
        checkUnverifiedPendingRow(id, uri)
    }

    private fun publicationEvidence(id: String): OwnedMediaStorePublicationJournal.Evidence? {
        val path = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$id.log")
        if (!java.nio.file.Files.exists(path)) return null
        return OwnedMediaStorePublicationJournal.parse(id, ExclusiveFsyncJournal.readCompleteLines(path))
    }

    @Test fun cancellationAtDurableMutationBoundariesNeverSendsTheNextProviderRequest() {
        fun cancelAt(phase: OwnedMediaStorePublicationJournal.Phase): OwnedMediaStorePublicationJournal.Evidence {
            val key = UUID.randomUUID().toString().replace("-", "")
            val bytes = byteArrayOf(7, 19, 2, 57)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            try {
                val unexpected = OwnedMediaStoreDocumentPublication.publishVerified(context, "durable-cancellation.txt",
                    "text/plain", bytes.inputStream(), bytes.size.toLong(), digest, key,
                    cancelled = { publicationEvidence(key)?.phase == phase })
                val failure = AssertionError("Cancelled publication reached the provider at $phase")
                deleteExactRow(failure, unexpected.uri)
                throw failure
            } catch (_: IOException) { }
            return requireNotNull(publicationEvidence(key))
        }
        val beforeInsert = cancelAt(OwnedMediaStorePublicationJournal.Phase.INTENT)
        assertEquals(OwnedMediaStorePublicationJournal.Phase.INTENT, beforeInsert.phase)
        assertEquals(null, beforeInsert.rowUri)
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val arguments = arrayOf(beforeInsert.requestedName)
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val rows = if (Build.VERSION.SDK_INT == 29) {
            resolver.query(MediaStore.setIncludePending(collection), projection, selection, arguments, null)
        } else {
            val query = android.os.Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arguments)
            }
            resolver.query(collection, projection, query, null)
        }
        requireNotNull(rows).use { assertEquals("No provider row for the exact create intent", 0, it.count) }

        val beforePublish = cancelAt(OwnedMediaStorePublicationJournal.Phase.PUBLISH_REQUESTED)
        val uri = android.net.Uri.parse(requireNotNull(beforePublish.rowUri))
        var primary: Throwable? = null
        try {
            assertEquals(OwnedMediaStorePublicationJournal.Phase.PUBLISH_REQUESTED, beforePublish.phase)
            assertTrue("The verified bytes must still be pending", rowState(uri).contains("isPending=1"))
            assertArrayEquals(byteArrayOf(7, 19, 2, 57), requireNotNull(resolver.openInputStream(uri)).use {
                it.readBytes()
            })
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION,
                OwnedMediaStorePublicationJournal.assess(context, beforePublish.operationId).verdict)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            deleteExactRow(primary, uri)
        }
    }

    @Test fun sameLengthWrongStreamStaysPendingAndUnverified() {
        val root = OwnedMediaStorePublicationJournal.journalRoot(context)
        val before = root.toFile().list().orEmpty().toSet()
        val intended = ByteArray(4097) { (it * 13 + 4).toByte() }
        val wrong = intended.clone().apply { this[4051] = (this[4051].toInt() xor 1).toByte() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(intended)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        try {
            wrong.inputStream().use {
                OwnedMediaStoreDocumentPublication.publishVerified(context, "wrong-bytes.bin",
                    "application/octet-stream", it, intended.size.toLong(), digest)
            }
            throw AssertionError("A same-size changed source was published")
        } catch (failure: IOException) {
            assertEquals("Independent MediaStore readback did not match original bytes", failure.message)
        }
        val newFiles = root.toFile().list().orEmpty().toSet() - before
        assertEquals(1, newFiles.size)
        val id = newFiles.single().removeSuffix(".log")
        val evidence = requireNotNull(OwnedMediaStorePublicationJournal.parse(
            id, ExclusiveFsyncJournal.readCompleteLines(root.resolve("${id}.log"))))
        assertEquals(OwnedMediaStorePublicationJournal.Phase.ROW_RECEIVED, evidence.phase)
        val uri = android.net.Uri.parse(requireNotNull(evidence.rowUri))
        checkUnverifiedPendingRow(id, uri)
    }

    @Test fun exactPublicationIntentDoesNotReplayACompletedCreate() {
        val id = UUID.randomUUID().toString().replace("-", "")
        val source = byteArrayOf(7, 2, 11, 0)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(source)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val first = source.inputStream().use {
            OwnedMediaStoreDocumentPublication.publishVerified(context, "exact-once.bin",
                "application/octet-stream", it, source.size.toLong(), digest, exactOperationId = id)
        }
        var primary: Throwable? = null
        try {
            val root = OwnedMediaStorePublicationJournal.journalRoot(context)
            val journals = root.toFile().list().orEmpty().toSet()
            assertEquals(id, first.operationId)
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                OwnedMediaStorePublicationJournal.assess(context, id).verdict)
            val refusedStream = object : java.io.InputStream() {
                override fun read(): Int = throw AssertionError("Duplicate publication read the source")
            }
            try {
                OwnedMediaStoreDocumentPublication.publishVerified(context, "exact-once.bin",
                    "application/octet-stream", refusedStream, source.size.toLong(), digest,
                    exactOperationId = id)
                throw AssertionError("An existing exact intent was replayed")
            } catch (_: PublicationAlreadyRecorded) { }
            assertEquals(journals, root.toFile().list().orEmpty().toSet())
            assertArrayEquals(source, requireNotNull(resolver.openInputStream(first.uri)).use { it.readBytes() })
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            deleteExactRow(primary, first.uri)
        }
    }

    private fun checkUnverifiedPendingRow(id: String, uri: android.net.Uri) {
        var primary: Throwable? = null
        try {
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION,
                OwnedMediaStorePublicationJournal.assess(context, id).verdict)
            val cols = arrayOf(MediaStore.MediaColumns.IS_PENDING)
            requireNotNull(resolver.query(uri, cols, null, null, null)).use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                deletePendingFixture(uri)
            } catch (cleanup: Throwable) {
                primary?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }

    private fun deletePendingFixture(uri: android.net.Uri) {
        // Test fixture only. API29's provider can report 0 deleted rows
        // for an app-owned still-pending row even when its read/query
        // succeeded. Do not confuse this test teardown counter with the
        // *production* promise to leave ambiguous rows untouched.
        val includingPending = if (Build.VERSION.SDK_INT == 29)
            MediaStore.setIncludePending(uri) else uri
        fun stillVisible(): Boolean = try {
            resolver.query(includingPending, arrayOf(MediaStore.MediaColumns._ID),
                null, null, null)?.use { it.moveToFirst() } ?: false
        } catch (_: Exception) { false }
        resolver.delete(includingPending, null, null)
        if (stillVisible()) {
            // Only this exact newly created test URI, never a name/path
            // or an operation discovered from any production journal.
            resolver.update(includingPending, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            resolver.delete(includingPending, null, null)
        }
        assertFalse("Test-created row remained visible after test-only cleanup",
            stillVisible())
    }


    @Test fun independentlyVerifiedPendingRowIsNotConfusedWithPublishedAndTamperingIsRefused() {
        val contents = ByteArray(4097) { (it * 23 + 4).toByte() }
        val name = "pending-evidence-${UUID.randomUUID().toString().replace("-", "")}.txt"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(contents)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val row = requireNotNull(resolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
        val journal = OwnedMediaStorePublicationJournal.begin(
            context, name, "text/plain", contents.size.toLong(), digest)
        val operationId = journal.operationId
        try {
            journal.use {
                it.rowReceived(row)
                requireNotNull(resolver.openFileDescriptor(row, "rw")).use { owned ->
                    assertEquals(contents.size,
                        android.system.Os.pwrite(owned.fileDescriptor,
                            contents, 0, contents.size, 0L))
                    android.system.Os.fsync(owned.fileDescriptor)
                }
                it.bytesSynced()
            }
            val pending = OwnedMediaStorePublicationJournal.assess(context, operationId)
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING, pending.verdict)
            assertNull(pending.publishedEvidence)
            // This is a disposable test-created row only. A wrong digest must
            // never be promoted into either a pending or published receipt.
            requireNotNull(resolver.openFileDescriptor(row, "rw")).use {
                val bad = byteArrayOf(99, 11)
                assertEquals(bad.size,
                    android.system.Os.pwrite(it.fileDescriptor, bad, 0, bad.size, 0L))
                android.system.Os.fsync(it.fileDescriptor)
            }
            val changed = OwnedMediaStorePublicationJournal.assess(context, operationId)
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION, changed.verdict)
            assertNull(changed.publishedEvidence)
        } finally {
            val direct = if (Build.VERSION.SDK_INT == 29)
                MediaStore.setIncludePending(row) else row
            resolver.delete(direct, null, null)
        }
    }

}
