package io.github.gamesbyian.chunks

import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import android.util.Log
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real API29/35 MediaStore and Compose acceptance; disposable owned rows only. */
@RunWith(AndroidJUnit4::class)
class LocalMultiZipMediaStoreExportInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver
    private val downloads get() = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun zip(vararg paths: String): ByteArray =
        zipWithContents(paths.associateWith { ("batch content: " + it).toByteArray() })

    private fun zipWithContents(entries: Map<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { writer ->
                entries.forEach { (path, data) ->
                    writer.putNextEntry(ZipEntry(path))
                    writer.write(data)
                    writer.closeEntry()
                }
            }
        }.toByteArray()

    private fun createOwned(name: String, bytes: ByteArray, block: (Uri) -> Unit) {
        val uri = requireNotNull(resolver.insert(downloads, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            requireNotNull(resolver.openOutputStream(uri, "w")).use { it.write(bytes) }
            assertEquals(1, resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            block(uri)
        } finally {
            assertEquals("Only the test-created exact row may be removed",
                1, resolver.delete(uri, null, null))
        }
    }
    private fun bytes(uri: Uri) =
        requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
    private fun freshBase() = "batch" + java.lang.Long.toHexString(System.nanoTime())

    /** A read-only *provider* observation, never cleanup authority. */
    private fun newPublished(base: String): List<Uri> {
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING)
        return requireNotNull(resolver.query(downloads, cols, null, null, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (cursor.getString(1)?.startsWith(base + "-") == true &&
                        cursor.getString(2) == context.packageName && cursor.getInt(3) == 0)
                        add(ContentUris.withAppendedId(downloads, cursor.getLong(0)))
                }
            }
        }
    }

    @Test fun composeTwoFlatFilesPublishIndependentlyAndPreserveCanaryAndArchive() {
        val base = freshBase()
        val a = base + ".txt"
        val b = "second" + base + ".bin"
        val original = zip(a, b)
        val canary = "foreign existing document stays untouched".toByteArray()
        createOwned(a, canary) { foreign ->
            createOwned(base + "-source.zip", original) { source ->
                val existingBatchAlerts = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
                val reviewed = LocalZipDocumentInspector.inspect(context, source)
                assertTrue("Two-file export should be available",
                    LocalMultiZipMediaStoreExport.eligible(reviewed))
                val outcome = AtomicReference<LocalMultiZipMediaStoreExport.Result?>()
                compose.setContent {
                    MaterialTheme {
                        LocalZipExtractionPanel(source, reviewed,
                            onMultiResult = { outcome.set(it) })
                    }
                }
                compose.onNodeWithText("Extract new files to Downloads").performClick()
                compose.waitUntil(90_000) { outcome.get() != null }
                val result = requireNotNull(outcome.get())
                assertEquals(result.message, LocalMultiZipMediaStoreExport.State.EXPORTED, result.state)
                assertEquals(2, result.published.size)
                assertEquals(0, result.remaining)
                try {
                    compose.onNodeWithText("Created 2 distinct verified Downloads files", substring = true)
                        .assertExists()
                    result.published.forEach { row ->
                        assertNotEquals(foreign, row.uri)
                        assertTrue(row.publishedName.startsWith(row.originalName.substringBeforeLast('.') + "-"))
                        assertArrayEquals(("batch content: " + row.originalName).toByteArray(),
                            bytes(row.uri))
                    }
                    assertNotEquals(result.published[0].uri, result.published[1].uri)
                    assertArrayEquals(canary, bytes(foreign))
                    assertArrayEquals(original, bytes(source))
                    assertEquals("Completed batch cannot appear interrupted after success",
                        existingBatchAlerts, OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context))
                } finally {
                    result.published.forEach {
                        assertEquals(1, resolver.delete(it.uri, null, null))
                    }
                }
            }
        }
    }

    @Test fun emptyRegularMembersPublishAsVerifiedExactRows() {
        val base = freshBase()
        val empty = base + ".txt"
        val other = "nonempty" + base + ".bin"
        val nonempty = byteArrayOf(9, 1, 4)
        val singleBytes = zipWithContents(mapOf(empty to byteArrayOf()))
        val batchBytes = zipWithContents(linkedMapOf(empty to byteArrayOf(), other to nonempty))
        createOwned(empty, nonempty) { canary ->
            createOwned(base + "-single.zip", singleBytes) { source ->
                assertTrue(LocalSingleZipMediaStoreExport.eligible(LocalZipDocumentInspector.inspect(context, source)))
                val saved = LocalSingleZipMediaStoreExport.extractNew(context, source)
                assertEquals(saved.message, LocalSingleZipMediaStoreExport.State.EXPORTED, saved.state)
                val exactRow = requireNotNull(saved.publishedUri)
                try {
                    assertNotEquals(canary, exactRow)
                    assertArrayEquals(byteArrayOf(), bytes(exactRow))
                    assertArrayEquals(singleBytes, bytes(source))
                } finally {
                    assertEquals(1, resolver.delete(exactRow, null, null))
                }
            }
            createOwned(base + "-batch.zip", batchBytes) { source ->
                assertTrue(LocalMultiZipMediaStoreExport.eligible(LocalZipDocumentInspector.inspect(context, source)))
                val saved = LocalMultiZipMediaStoreExport.extractNew(context, source)
                try {
                    assertEquals(saved.message, LocalMultiZipMediaStoreExport.State.EXPORTED, saved.state)
                    assertEquals(listOf(empty, other), saved.published.map { it.originalName })
                    val first = saved.published.first().uri
                    val second = saved.published.last().uri
                    assertNotEquals(canary, first)
                    assertNotEquals(first, second)
                    assertArrayEquals(byteArrayOf(), bytes(first))
                    assertArrayEquals(nonempty, bytes(second))
                    assertArrayEquals(batchBytes, bytes(source))
                    assertArrayEquals(nonempty, bytes(canary))
                } finally {
                    saved.published.forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
                }
            }
        }
    }

    @Test fun checkedMediaAndSubtitleRowsKeepExactBytesMimeAndCompletedJournal() {
        val base = freshBase()
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val android10 = Build.VERSION.SDK_INT == Build.VERSION_CODES.Q
        val fixtures = linkedMapOf(
            "$base.mp4" to (assets.open("tracks.mp4").use { it.readBytes() } to "video/mp4"),
            "$base.mkv" to (assets.open("tracks.mkv").use { it.readBytes() } to "video/x-matroska"),
            "$base.srt" to ("1\n00:00:00,000 --> 00:00:01,000\nExact subtitle\n".toByteArray() to
                if (android10) "text/plain" else "application/x-subrip"),
            "$base.vtt" to ("WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nExact subtitle\n".toByteArray() to
                if (android10 || Build.VERSION.SDK_INT == 37) "application/octet-stream" else "text/vtt")
        )
        val providerResults = fixtures.map { (name, specimen) ->
            val (content, mime) = specimen
            val op = UUID.randomUUID().toString().replace("-", "")
            val sha = MessageDigest.getInstance("SHA-256").digest(content)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val failure = runCatching {
                val saved = OwnedMediaStoreDocumentPublication.publishVerified(
                    context, name, mime, content.inputStream(), content.size.toLong(), sha, exactOperationId = op)
                assertArrayEquals(content, bytes(saved.uri))
                assertEquals(1, resolver.delete(saved.uri, null, null))
            }.exceptionOrNull()
            if (failure == null) return@map name.substringAfterLast('.') + "=OK"
            val root = OwnedMediaStorePublicationJournal.journalRoot(context)
            val lines = ExclusiveFsyncJournal.readCompleteLines(root.resolve("$op.log"))
            val evidence = OwnedMediaStorePublicationJournal.parse(op, lines)
            val actual = evidence?.rowUri?.let { raw ->
                val uri = Uri.parse(raw)
                val query = if (android.os.Build.VERSION.SDK_INT == 29) MediaStore.setIncludePending(uri) else uri
                val cols = arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING)
                runCatching { resolver.query(query, cols, null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) "missing" else {
                        val type = cursor.getString(0)?.takeIf { it in fixtures.values.map { it.second } ||
                            it in setOf("application/octet-stream", "text/plain", "application/srt", "text/srt") }
                        "mime=$type exactName=${cursor.getString(1) == evidence.requestedName} " +
                            "size=${cursor.getLong(2)} pending=${cursor.getInt(3)}"
                    }
                } }.getOrNull()
            }
            val mismatch = Regex("MediaStore rejected ([a-z,-]+);").find(failure.message.orEmpty())?.groupValues?.get(1)
            name.substringAfterLast('.') + "=${failure.javaClass.simpleName} phase=${evidence?.phase} $mismatch $actual"
        }
        for (result in providerResults) Log.i("CHUNKS_FLAT_ZIP", result)
        // The ZIP writer verifies member bytes and their provider receipts.
        // Decoder acceptance is a separate capability.
        val original = zipWithContents(fixtures.mapValues { it.value.first })
        createOwned("$base-source.zip", original) { source ->
            val earlierAlerts = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            val review = LocalZipDocumentInspector.inspect(context, source)
            assertTrue(LocalMultiZipMediaStoreExport.eligible(review))
            val outcome = AtomicReference<LocalMultiZipMediaStoreExport.Result?>()
            compose.setContent {
                MaterialTheme { LocalZipExtractionPanel(source, review, onMultiResult = outcome::set) }
            }
            compose.onNodeWithText("Extract new files to Downloads").performClick()
            compose.waitUntil(90_000) { outcome.get() != null }
            val result = requireNotNull(outcome.get())
            try {
                assertEquals(result.message, LocalMultiZipMediaStoreExport.State.EXPORTED, result.state)
                assertEquals(fixtures.keys.toList(), result.published.map { it.originalName })
                assertEquals(fixtures.size, result.published.map { it.uri }.distinct().size)
                for (row in result.published) {
                    val (content, mime) = fixtures.getValue(row.originalName)
                    assertArrayEquals(content, bytes(row.uri))
                    val columns = arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING)
                    requireNotNull(resolver.query(row.uri, columns, null, null, null)).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals(mime, cursor.getString(0))
                        assertEquals(0, cursor.getInt(1))
                    }
                    assertTrue(row.publishedName.endsWith("." + row.originalName.substringAfterLast('.')))
                }
                assertEquals(earlierAlerts, OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context))
                assertArrayEquals(original, bytes(source))
            } finally {
                result.published.forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
            }
        }
    }

    @Test fun userCancellationAfterFirstPublishedFileRetainsItsBytesAndSkipsNext() {
        val base = freshBase()
        val first = base + ".txt"
        val second = "later" + base + ".json"
        val original = zip(first, second)
        createOwned("fixture-source-" + base + ".zip", original) { source ->
            val batchWarningsBefore = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context).size
            // The cancellation decision comes from a read-only observation of
            // a REAL first published row, never from a guessed iteration count.
            val result = LocalMultiZipMediaStoreExport.extractNew(context, source) {
                newPublished(base).isNotEmpty()
            }
            assertEquals(result.message, LocalMultiZipMediaStoreExport.State.PARTIAL, result.state)
            assertEquals(1, result.published.size)
            assertEquals(1, result.remaining)
            val batchWarningsAfter = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            assertEquals("One fsynced partial batch receipt must be visible",
                batchWarningsBefore + 1, batchWarningsAfter.size)
            assertTrue(batchWarningsAfter.any { it.contains("stopped after 1 of 2") })
            try {
                assertEquals(first, result.published.single().originalName)
                assertArrayEquals(("batch content: " + first).toByteArray(),
                    bytes(result.published.single().uri))
                assertTrue("No later member may be published", newPublished("later" + base).isEmpty())
                assertArrayEquals(original, bytes(source))
            } finally {
                assertEquals(1, resolver.delete(result.published.single().uri, null, null))
            }
        }
    }

    /** Existing-name and hidden-pending inventory for a unique test marker. */
    private fun allOwnRowsWithMarker(marker: String): Set<Uri> {
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        val cursor = if (android.os.Build.VERSION.SDK_INT == 29) {
            resolver.query(MediaStore.setIncludePending(downloads), cols, null, null, null)
        } else {
            val args = android.os.Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(downloads, cols, args, null)
        }
        return requireNotNull(cursor).use { rows ->
            buildSet {
                while (rows.moveToNext()) {
                    if (rows.getString(1)?.contains(marker) == true &&
                        rows.getString(2) == context.packageName)
                        add(ContentUris.withAppendedId(downloads, rows.getLong(0)))
                }
            }
        }
    }

    @Test fun nestedUnknownAndTooManyMembersFailWithoutPublishingAnything() {
        val base = freshBase()
        val cases = listOf(
            zip("nested/" + base + ".txt", "another" + base + ".bin"),
            zip(base + ".txt", "unsafe" + base + ".exe"),
            zip(*(1..9).map { "n" + it + base + ".bin" }.toTypedArray()),
            zip(base + ".txt", base + ".txt/child.bin")
        )
        for ((index, original) in cases.withIndex()) {
            createOwned("invalid-batch-" + index + base + ".zip", original) { source ->
                val warningsBefore = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
                val before = allOwnRowsWithMarker(base)
                val result = LocalMultiZipMediaStoreExport.extractNew(context, source)
                assertEquals(result.message, LocalMultiZipMediaStoreExport.State.BLOCKED, result.state)
                assertTrue(result.published.isEmpty())
                assertEquals("No new or pending provider row may appear on refused input",
                    before, allOwnRowsWithMarker(base))
                assertEquals("No batch intent may be created for a refused ZIP",
                    warningsBefore, OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context))
                assertArrayEquals(original, bytes(source))
            }
        }
        assertTrue("No candidate file may have reached published Downloads",
            newPublished(base).isEmpty())
    }
    /** Read-only exact-platform observation. A pending object is never a published receipt. */
    private fun pendingRows(base: String): List<Uri> {
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING)
        val cursor = if (android.os.Build.VERSION.SDK_INT == 29) {
            resolver.query(MediaStore.setIncludePending(downloads), cols, null, null, null)
        } else {
            val args = android.os.Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(downloads, cols, args, null)
        }
        return requireNotNull(cursor).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    if (rows.getString(1)?.startsWith(base + "-") == true &&
                        rows.getString(2) == context.packageName && rows.getInt(3) == 1)
                        add(ContentUris.withAppendedId(downloads, rows.getLong(0)))
                }
            }
        }
    }

    @Test fun failureInsideSecondNewRowKeepsFirstAndLeavesExactPendingForReview() {
        val base = freshBase()
        val first = base + ".txt"
        val second = "later" + base + ".bin"
        val original = zip(first, second)
        createOwned("fixture-source-" + base + ".zip", original) { source ->
            val batchWarningsBefore = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context).size
            val seenPending = AtomicReference<Uri?>()
            val result = LocalMultiZipMediaStoreExport.extractNew(context, source) {
                val current = pendingRows("later" + base)
                if (current.size == 1) seenPending.set(current.single())
                current.isNotEmpty()
            }
            assertEquals("An interrupted second provider write is uncertain, not rolled back",
                LocalMultiZipMediaStoreExport.State.NEEDS_ATTENTION, result.state)
            assertEquals(1, result.published.size)
            assertEquals(1, result.remaining)
            val uncertainUri = requireNotNull(seenPending.get())
            val newBatchWarnings = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            assertEquals("Exactly one interrupted batch intent must be visible",
                batchWarningsBefore + 1, newBatchWarnings.size)
            assertTrue(newBatchWarnings.any { it.contains("needs review after 1 of 2") })
            compose.setContent { MaterialTheme { LocalZipInterruptedExtractions() } }
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("A ZIP batch needs review after 1 of 2", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Earlier file operations need review").assertExists()
            compose.onNodeWithText("A ZIP batch needs review after 1 of 2", substring = true)
                .assertExists()
            try {
                assertEquals(first, result.published.single().originalName)
                assertArrayEquals(("batch content: " + first).toByteArray(),
                    bytes(result.published.single().uri))
                assertEquals(listOf(uncertainUri), pendingRows("later" + base))
                assertTrue("An uncertain pending row needs a visible forensic warning",
                    LocalSingleZipMediaStoreExport.unfinishedPublications(context)
                        .any { it.contains("interrupted Downloads export") })
                assertArrayEquals(original, bytes(source))
            } finally {
                // Test-owned returned exact IDs; production never cleans these.
                assertEquals(1, resolver.delete(result.published.single().uri, null, null))
                assertEquals(1, resolver.delete(uncertainUri, null, null))
            }
        }
    }

    @Test fun tornAndFifoSubstitutedPrivateBatchJournalNeverClaimsCompletion() {
        val nonce = freshBase()
        val before = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
        val journal = OwnedMediaStoreZipBatchJournal.begin(context,
            listOf(nonce + ".txt", "later" + nonce + ".bin"))
        val exact = File(context.filesDir,
            "owned-mediastore-zip-batches/" + journal.id + ".log")
        journal.close()
        try {
            // A missing newline is a torn post-intent event, not completion.
            FileOutputStream(exact, true).use { output ->
                output.write("CHUNKS_ZIP_BATCH1\tEND".toByteArray())
                output.fd.sync()
            }
            val interrupted = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            assertEquals(before.size + 1, interrupted.size)
            assertTrue(interrupted.any { it.contains("interrupted ZIP batch needs review after 0 of 2") })

            // Replace ONLY this test-owned exact private journal path with a
            // FIFO. Recovery may NOT block opening it or interpret it as a row.
            assertTrue("Disposable private fixture log must be removable", exact.delete())
            android.system.Os.mkfifo(exact.absolutePath, 0x180) // 0600
            val unsafe = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            assertEquals(before.size + 1, unsafe.size)
            assertTrue(unsafe.any { it.contains("ZIP batch record needs manual review") })
        } finally {
            // Test-owned exact ID only; production recovery deletes nothing.
            java.nio.file.Files.deleteIfExists(exact.toPath())
        }
        assertEquals(before, OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context))
    }

}
