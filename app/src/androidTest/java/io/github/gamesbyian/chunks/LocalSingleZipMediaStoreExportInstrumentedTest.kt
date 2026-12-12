package io.github.gamesbyian.chunks

import android.content.ContentValues
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Installed, actual ContentResolver / app ZIP-intake -> fresh Downloads row. */
@RunWith(AndroidJUnit4::class)
class LocalSingleZipMediaStoreExportInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver

    private fun archive(vararg names: String): ByteArray =
        ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { zip ->
                names.forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write("zip payload: $name".toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun <T> document(name: String, mime: String, bytes: ByteArray, block: (Uri) -> T): T =
        document(name, mime, { it.write(bytes) }, block)

    private fun <T> document(
        name: String, mime: String, write: (OutputStream) -> Unit, block: (Uri) -> T
    ): T {
        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(root, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            requireNotNull(resolver.openOutputStream(uri, "w")).use(write)
            assertEquals(1, resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            return block(uri)
        } finally {
            // Test created this exact row; never guess a filesystem path.
            assertEquals(1, resolver.delete(uri, null, null))
        }
    }

    private fun read(uri: Uri) = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    @Test fun userApprovedSingleMemberCreatesDistinctVerifiedDownloadAndKeepsBothSources() {
        val pendingBefore = LocalSingleZipMediaStoreExport.unfinishedPublications(context)
        val canary = "Keep this prior file byte for byte".toByteArray()
        document("notes.txt", "text/plain", canary) { previous ->
            val zipBytes = archive("notes.txt")
            document("source-for-single-zip.zip", "application/zip", zipBytes) { source ->
                val reviewed = LocalZipDocumentInspector.inspect(context, source)
                assertTrue(LocalSingleZipMediaStoreExport.eligible(reviewed))
                val outcome = AtomicReference<LocalSingleZipMediaStoreExport.Result?>()
                compose.setContent {
                    MaterialTheme {
                        LocalZipExtractionPanel(source, reviewed, onResult = { outcome.set(it) })
                    }
                }
                compose.onNodeWithText("Extract new file to Downloads").performClick()
                compose.waitUntil(90_000) { outcome.get() != null }
                val result = requireNotNull(outcome.get())
                compose.onNodeWithText("Verified new Downloads file", substring = true).assertExists()
                assertEquals(result.message, LocalSingleZipMediaStoreExport.State.EXPORTED, result.state)
                val newUri = requireNotNull(result.publishedUri)
                try {
                    assertNotEquals(previous, newUri)
                    assertTrue(requireNotNull(result.publishedName).startsWith("notes-"))
                    assertArrayEquals("zip payload: notes.txt".toByteArray(), read(newUri))
                    assertArrayEquals(canary, read(previous))
                    assertArrayEquals(zipBytes, read(source))
                    assertEquals("Completed Save must not be an interrupted operation",
                        pendingBefore, LocalSingleZipMediaStoreExport.unfinishedPublications(context))
                } finally {
                    // Only delete the test's exact newly published row.
                    assertEquals(1, resolver.delete(newUri, null, null))
                    // The user may later remove a successfully published file.
                    // It must not resurrect an "interrupted extraction" alert.
                    assertEquals(pendingBefore, LocalSingleZipMediaStoreExport.unfinishedPublications(context))
                }
            }
        }
    }

    private fun singleMemberZip(name: String, payload: ByteArray) =
        ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { zip ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(payload)
                zip.closeEntry()
            }
        }.toByteArray()

    /**
     * The genuine tracks.mkv fixture grown past the old buffered limit as a valid
     * Matroska file: its Segment size is enlarged and an EBML Void child appended.
     */
    private fun writeGenuineMatroskaBeyond(limit: Int, out: OutputStream) {
        val base = InstrumentationRegistry.getInstrumentation().context.assets
            .open("tracks.mkv").use { it.readBytes() }
        // EBML header, then Segment ID 18 53 80 67 with an explicit 8-byte size.
        val segment = 5 + (base[4].toInt() and 0x7f)
        assertArrayEquals(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0x01),
            base.copyOfRange(segment, segment + 5))
        fun size7(at: Int) = (0 until 7).fold(0L) { v, i -> (v shl 8) or (base[at + i].toLong() and 0xff) }
        val segmentSize = size7(segment + 5)
        assertEquals("fixture Segment must end at EOF", base.size.toLong(), segment + 12 + segmentSize)
        val voidBody = limit - base.size + 4096
        val grown = segmentSize + 1 + 8 + voidBody
        out.write(base, 0, segment + 5)
        for (i in 6 downTo 0) out.write(((grown shr (8 * i)) and 0xff).toInt())
        out.write(base, segment + 12, base.size - segment - 12)
        out.write(0xEC) // EBML Void
        out.write(0x01)
        for (i in 6 downTo 0) out.write(((voidBody.toLong() shr (8 * i)) and 0xff).toInt())
        // Void content is ignored by readers; random bytes keep the ZIP's compression ratio
        // ordinary (zeros would be refused by preflight as a decompression bomb).
        MediaStoreFixturePayload(voidBody, 812).writeTo(out)
    }

    private fun assertSourceBytes(expected: File, uri: Uri) {
        expected.inputStream().use { source ->
            DataInputStream(requireNotNull(resolver.openInputStream(uri))).use { actual ->
                val expectedBytes = ByteArray(DEFAULT_BUFFER_SIZE)
                val actualBytes = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = source.read(expectedBytes)
                    if (count == -1) break
                    actual.readFully(actualBytes, 0, count)
                    expectedBytes.fill(0, count)
                    actualBytes.fill(0, count)
                    assertArrayEquals(expectedBytes, actualBytes)
                }
                assertEquals("The provider row must end after the exact fixture", -1, actual.read())
            }
        }
    }

    private fun withStreamedMember(
        name: String, writePayload: (OutputStream) -> Unit, block: (Uri, File, File) -> Unit
    ) {
        val payload = File.createTempFile("media-zip-member", ".bin", context.cacheDir)
        var archiveFile: File? = null
        try {
            payload.outputStream().buffered().use(writePayload)
            assertTrue(payload.length() > LocalSingleZipMediaStoreExport.MAX_MEMBER_BYTES)
            val zip = File.createTempFile("media-zip-source", ".zip", context.cacheDir)
            archiveFile = zip
            ZipOutputStream(zip.outputStream().buffered()).use { output ->
                output.putNextEntry(ZipEntry(name))
                payload.inputStream().use { it.copyTo(output) }
                output.closeEntry()
            }
            document("streamed-single-zip.zip", "application/zip",
                { output -> zip.inputStream().use { it.copyTo(output) } }) { source ->
                block(source, payload, zip)
            }
        } finally {
            archiveFile?.delete()
            payload.delete()
        }
    }

    private fun streamsToVerifiedNewDownload(name: String, writePayload: (OutputStream) -> Unit) {
        withStreamedMember(name, writePayload) { source, payload, zip ->
            val reviewed = LocalZipDocumentInspector.inspect(context, source)
            assertTrue(LocalSingleZipMediaStoreExport.eligible(reviewed))
            val result = LocalSingleZipMediaStoreExport.extractNew(context, source)
            assertEquals("${result.message} [${result.cause}]",
                LocalSingleZipMediaStoreExport.State.EXPORTED, result.state)
            val newUri = requireNotNull(result.publishedUri)
            try {
                assertTrue(requireNotNull(result.publishedName).startsWith(name.substringBeforeLast('.') + "-"))
                // Independent byte-for-byte provider reads in bounded buffers.
                assertSourceBytes(payload, newUri)
                assertSourceBytes(zip, source)
            } finally {
                assertEquals(1, resolver.delete(newUri, null, null))
            }
        }
    }

    @Test fun aBinaryMemberBeyondTheOldBufferedLimitStreamsToAVerifiedNewDownload() =
        streamsToVerifiedNewDownload("payload.bin", MediaStoreFixturePayload(9 * 1024 * 1024 + 123, 811)::writeTo)

    @Test fun aGenuineMatroskaMemberBeyondTheOldBufferedLimitStreamsToAVerifiedNewDownload() =
        streamsToVerifiedNewDownload("tracks.mkv") { writeGenuineMatroskaBeyond(9 * 1024 * 1024, it) }

    @Test fun cancellationBeforeTheProviderCreateRequestIsBlockedWithNoRow() {
        val payload = kotlin.random.Random(813).nextBytes(2 * 1024 * 1024)
        val zipBytes = singleMemberZip("payload.bin", payload)
        document("cancel-single-zip.zip", "application/zip", zipBytes) { source ->
            val pendingBefore = LocalSingleZipMediaStoreExport.unfinishedPublications(context)
            val rowsBefore = ownedExportRows()
            val checks = java.util.concurrent.atomic.AtomicInteger()
            // Cancel inside staging/verification, after the initial admission check.
            val result = LocalSingleZipMediaStoreExport.extractNew(context, source,
                cancelled = { checks.incrementAndGet() > 2 })
            assertEquals(result.message, LocalSingleZipMediaStoreExport.State.BLOCKED, result.state)
            assertNull(result.publishedUri)
            assertEquals(rowsBefore, ownedExportRows())
            assertEquals(pendingBefore, LocalSingleZipMediaStoreExport.unfinishedPublications(context))
            assertArrayEquals(zipBytes, read(source))
        }
    }

    private fun ownedExportRows(): Set<Long> {
        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val ids = mutableSetOf<Long>()
        resolver.query(root, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf(Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/%"), null)?.use { cursor ->
            while (cursor.moveToNext()) ids += cursor.getLong(0)
        }
        return ids
    }

    // Random bytes labelled .mkv: Android 10's media indexing records SIZE 0 for a published
    // video row it cannot parse, permanently (b79cb1f8, 92a04fca, bebe14e8, 82c3a842). Chunks
    // must then report the publication as uncertain, never complete, even though the exact
    // bytes are in place. Later versions index the true size and the export completes.
    @Test fun aMemberBeyondTheOldBufferedLimitStreamsToAVerifiedNewDownload() {
        val fixture = MediaStoreFixturePayload(9 * 1024 * 1024 + 123, 809)
        if (android.os.Build.VERSION.SDK_INT != android.os.Build.VERSION_CODES.Q)
            return streamsToVerifiedNewDownload("episode.mkv", fixture::writeTo)
        withStreamedMember("episode.mkv", fixture::writeTo) { source, payload, zip ->
            val rowsBefore = ownedExportRows()
            val result = LocalSingleZipMediaStoreExport.extractNew(context, source)
            assertEquals(LocalSingleZipMediaStoreExport.State.NEEDS_ATTENTION, result.state)
            assertEquals("stage=final-identity; category=provider-size:observed-zero", result.cause)
            assertNull(result.publishedUri)
            val created = ownedExportRows() - rowsBefore
            assertEquals("exactly one row was created", 1, created.size)
            val row = android.content.ContentUris.withAppendedId(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), created.single())
            try {
                // The bytes themselves are exact; only the provider's indexed size disagrees.
                assertSourceBytes(payload, row)
                assertSourceBytes(zip, source)
            } finally {
                // Only delete the exact row this test created.
                assertEquals(1, resolver.delete(row, null, null))
            }
        }
    }

    @Test fun traversalNestedMultiMemberAndPreCancelledNeverPublishOrTouchCanary() {
        val canary = "protected user data".toByteArray()
        document("preserved.bin", "application/octet-stream", canary) { previous ->
            for (zipBytes in listOf(
                archive("../escape.txt"), archive("nested/file.txt"),
                archive("a.txt", "b.txt"), archive("nonmatching.exe")
            )) {
                document("invalid-single-zip.zip", "application/zip", zipBytes) { source ->
                    val result = LocalSingleZipMediaStoreExport.extractNew(context, source)
                    assertEquals(result.message, LocalSingleZipMediaStoreExport.State.BLOCKED, result.state)
                    assertNull(result.publishedUri)
                    assertArrayEquals(zipBytes, read(source))
                    assertArrayEquals(canary, read(previous))
                }
            }
            document("pre-cancel.zip", "application/zip", archive("safe.txt")) { source ->
                val result = LocalSingleZipMediaStoreExport.extractNew(context, source, cancelled = { true })
                assertEquals(LocalSingleZipMediaStoreExport.State.BLOCKED, result.state)
                assertNull(result.publishedUri)
            }
            assertArrayEquals(canary, read(previous))
        }
    }
}
