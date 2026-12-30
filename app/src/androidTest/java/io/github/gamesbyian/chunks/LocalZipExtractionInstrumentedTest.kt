package io.github.gamesbyian.chunks

import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.model.FileZipExtractionJournal
import io.github.gamesbyian.chunks.model.ZipExtractionStatus
import io.github.gamesbyian.chunks.model.LEGACY_ZIP_PARTIAL_PREFIX
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android containment checks against a debug-only disposable DocumentsProvider.
 * These checks do not prove safe writing on vendor providers or SD cards.
 */
@RunWith(AndroidJUnit4::class)
class LocalZipExtractionInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    private val tree get() = FixtureDocumentsProvider.treeUri(context)
    private val journals get() = File(context.filesDir, "zip-extractions")

    private var ownedJournal: File? = null

    @Before fun clean() {
        val provider = FixtureDocumentsProvider.baseDir(context)
        assertTrue(provider.isDirectory || provider.mkdirs())
        base = Files.createTempDirectory(provider.toPath(), "zip-review-").toFile()
    }

    @After fun tidy() {
        if (::base.isInitialized) base.deleteRecursively()
        ownedJournal?.delete()
    }

    private fun journalNames(): Set<String> = journals.list().orEmpty().toSet()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun <T> withDocument(bytes: ByteArray, block: (android.net.Uri) -> T): T {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "chunks-extract-test.zip")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ChunksTest")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            resolver.openOutputStream(uri, "w").use { requireNotNull(it).write(bytes) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return block(uri)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private fun capture(name: String) {
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ChunksAddAtlas")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        resolver.openOutputStream(uri).use { stream ->
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, requireNotNull(stream)))
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    }

    private fun stagedCopies(): Set<String> = context.cacheDir.listFiles().orEmpty().map { it.name }
        .filter { it.startsWith("chunks-zip-review-") }.toSet()

    @Test fun extractionRefusesBeforeTouchingDocumentsAndKeepsExistingData() {
        val episode = ByteArray(90_000) { (it * 31 % 251).toByte() }
        File(base, "chunks-extract-test").mkdirs()
        File(base, "chunks-extract-test/notes.txt").writeText("user's own notes")
        val before = stagedCopies()
        val previousJournals = journalNames()
        withDocument(zip("Season 1/Episode 01.bin" to episode, "notes.txt" to "archive".toByteArray())) { source ->
            val result = LocalSingleZipMediaStoreExport.extractNew(context, source)
            assertEquals(result.message, LocalSingleZipMediaStoreExport.State.BLOCKED, result.state)
            assertNull(result.publishedName)
            assertFalse(File(base, "chunks-extract-test (2)").exists())
            assertEquals("user's own notes", File(base, "chunks-extract-test/notes.txt").readText())
            // The source document is still readable and unchanged in length.
            context.contentResolver.openInputStream(source).use { assertTrue(requireNotNull(it).readBytes().isNotEmpty()) }
        }
        assertFalse(base.list().orEmpty().any { it.startsWith(LEGACY_ZIP_PARTIAL_PREFIX) })
        assertEquals(before, stagedCopies())
        assertEquals(previousJournals, journalNames())
    }

    @Test fun chosenZipUsesPlainBinaryForOtherTypesAndRefusesTraversal() {
        val bytes = byteArrayOf(7, 29)
        val stem = base.name + "-launcher"
        val sourceBytes = zip("$stem.exe" to bytes)
        val resolver = context.contentResolver
        withDocument(sourceBytes) { source ->
            val result = LocalSingleZipMediaStoreExport.extractNew(context, source)
            val published = result.publishedUri
            try {
                assertEquals(result.message, LocalSingleZipMediaStoreExport.State.EXPORTED, result.state)
                val publishedName = requireNotNull(result.publishedName)
                assertTrue(publishedName.matches(Regex("${Regex.escape(stem)}-[a-f0-9]{32}\\.bin")))
                val saved = requireNotNull(published)
                resolver.query(saved, arrayOf(MediaStore.MediaColumns.MIME_TYPE), null, null, null).use { resultRow ->
                    val row = requireNotNull(resultRow)
                    assertTrue(row.moveToFirst())
                    assertEquals("application/octet-stream", row.getString(0))
                }
                assertArrayEquals(bytes, requireNotNull(resolver.openInputStream(saved)).use { it.readBytes() })
                assertArrayEquals(sourceBytes, requireNotNull(resolver.openInputStream(source)).use { it.readBytes() })
            } finally {
                if (published != null) resolver.delete(published, null, null)
            }
        }
        withDocument(zip("../escape.txt" to bytes)) { source ->
            val refused = LocalSingleZipMediaStoreExport.extractNew(context, source)
            assertEquals(refused.message, LocalSingleZipMediaStoreExport.State.BLOCKED, refused.state)
            assertNull(refused.publishedUri)
        }
        assertTrue(base.list().orEmpty().isEmpty())
        assertFalse(File(base.parentFile, "escape.txt").exists())
    }

    @Test fun preCancelledExportDoesNotStageOrCreateAnOutput() {
        var checks = 0
        val before = stagedCopies()
        val previousJournals = journalNames()
        withDocument(zip("member.txt" to byteArrayOf(1, 2, 3))) { source ->
            val result = LocalSingleZipMediaStoreExport.extractNew(context, source) { ++checks > 0 }
            assertEquals(LocalSingleZipMediaStoreExport.State.BLOCKED, result.state)
            assertNull(result.publishedName)
        }
        assertEquals(1, checks)
        assertEquals(before, stagedCopies())
        assertEquals(previousJournals, journalNames())
    }

    @Test fun realZipInspectionDoesNotModifyAnExistingProviderFolder() {
        File(base, "taken").mkdirs()
        val foreign = File(base, "file.txt").apply { writeText("foreign bytes") }
        val before = foreign.readBytes()
        withDocument(zip("file.txt" to byteArrayOf(7, 11))) { source ->
            val checked = LocalZipDocumentInspector.inspect(context, source)
            assertEquals(io.github.gamesbyian.chunks.model.ZipPayloadStatus.VERIFIED_READ_ONLY,
                checked.verification?.status)
        }
        assertEquals(setOf("taken", "file.txt"), base.list().orEmpty().toSet())
        assertArrayEquals(before, foreign.readBytes())
    }

    @Test fun interruptedJournalIsPreservedForReviewWithoutDestinationMutation() {
        val operation = UUID.randomUUID().toString().replace("-", "")
        val previous = LegacyFileOperationJournals.unresolvedCount(context)
        val partial = File(base, LEGACY_ZIP_PARTIAL_PREFIX + operation).apply { mkdirs() }
        File(partial, "d").mkdirs()
        File(partial, "d/half.bin").writeBytes(ByteArray(10))
        journals.mkdirs()
        val log = File(journals, "$operation.log").also { ownedJournal = it }
        val journal = FileZipExtractionJournal(log)
        journal.append(listOf("BEGIN", operation, tree.toString(), partial.name, "Pack"))
        journal.append(listOf("DIR", "d"))
        journal.append(listOf("FILE", "d/half.bin"))

        assertEquals(previous + 1, LegacyFileOperationJournals.unresolvedCount(context))
        assertArrayEquals(ByteArray(10), File(partial, "d/half.bin").readBytes())
        assertTrue(File(journals, "$operation.log").isFile)
    }

    @Test fun confirmationRequiresAcknowledgingUnknownSpaceAndRendersNatively() {
        var confirmed: Boolean? = null
        rule.setContent {
            MaterialTheme {
                LocalZipExtractionConfirm(
                    LocalZipExtractionPlan("Show pack.zip", "Downloads", "Show pack", 52_428_800, 12, null),
                    onConfirm = { confirmed = it }, onDismiss = {})
            }
        }
        rule.onNodeWithText("Extract to new folder").assertIsNotEnabled()
        capture("zip-extract-confirm-unknown-space-real-compose")
        rule.onNodeWithText("can't report free space", substring = true).performClick()
        rule.onNodeWithText("Extract to new folder").assertIsEnabled().performClick()
        assertEquals(true, confirmed)
    }

    @Test fun insufficientSpaceBlocksConfirmation() {
        rule.setContent {
            MaterialTheme {
                LocalZipExtractionConfirm(
                    LocalZipExtractionPlan("Show pack.zip", "Downloads", "Show pack", 52_428_800, 12, 20_000_000),
                    onConfirm = {}, onDismiss = {})
            }
        }
        rule.onNodeWithText("Not enough free space", substring = true).assertExists()
        rule.onNodeWithText("Extract to new folder").assertIsNotEnabled()
    }

    @Test fun outcomeExplainsTemporaryRefusal() {
        val retiredOutcome = io.github.gamesbyian.chunks.model.ZipExtractionResult(
            ZipExtractionStatus.BLOCKED, null, null, 0, 0,
            "Temporarily unavailable while destination file safety is being improved"
        )
        rule.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Column(
                    androidx.compose.ui.Modifier.fillMaxSize().padding(16.dp)) {
                    LocalZipExtractionOutcome(retiredOutcome, "Show pack.zip")
                }
            }
        }
        rule.onNodeWithText("Not extracted: Temporarily unavailable", substring = true).assertExists()
        capture("zip-extract-unavailable-real-compose")
    }
}
