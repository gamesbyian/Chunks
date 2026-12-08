package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalNestedZipWitnessTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun zip(vararg members: Pair<String, ByteArray>): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { output ->
            members.forEach { (name, content) ->
                output.putNextEntry(ZipEntry(name))
                output.write(content)
                output.closeEntry()
            }
        }
        return buffer.toByteArray()
    }

    private fun withDocument(bytes: ByteArray, block: (File, Uri) -> Unit) {
        val folder = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val source = File(folder, "nested-review-${UUID.randomUUID()}.zip")
        assertTrue(source.createNewFile())
        source.writeBytes(bytes)
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
            "root/${source.name}")
        try { block(source, uri) } finally { source.delete() }
    }

    @Test fun nestedReviewChecksActualChildBytesAndLeavesItsAndroidDocumentUntouched() {
        val leaf = "verified nested payload".toByteArray()
        val child = zip("payload.txt" to leaf)
        val member = "folder/Cafe\u0301-雪.zip"
        val original = zip(member to child)
        withDocument(original) { source, uri ->
            val reviewed = LocalZipDocumentInspector.inspect(context, uri)
            val fingerprint = requireNotNull(reviewed.nestedFingerprint)
            val report = requireNotNull(inspectNestedLocalZip(context, uri, fingerprint))
            assertTrue(report.complete)
            assertEquals(listOf(emptyList(), listOf(member)), report.levels.map { it.path })
            assertEquals(listOf(child.size.toLong(), leaf.size.toLong()), report.levels.map { it.streamedBytes })
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalNestedZipReviewPanel(uri, fingerprint)
                    }
                }
            }
            LazyComposeActions.activateOnce(rule, hasText("Inspect nested ZIPs") and hasClickAction())
            rule.waitUntil(15_000) {
                rule.onAllNodesWithText("Nested ZIP integrity review complete.").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText(member).assertExists()
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            var recovered = false
            rule.waitUntil(15_000) {
                val focused = rule.activity.hasWindowFocus()
                if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                focused
            }
            LazyComposeActions.activateOnce(rule, hasText("Copy path in parent ZIP…") and hasClickAction())
            LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.copy-member.0"))
            val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
            rule.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == member }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertArrayEquals(original, source.readBytes())
            val replacement = zip("other.zip" to child)
            source.writeBytes(replacement)
            assertNull("The same picker URI must not inherit the previous ZIP review.",
                inspectNestedLocalZip(context, uri, fingerprint))
            assertArrayEquals(replacement, source.readBytes())
        }
    }

    @Test fun nestedTraversalAndGlobalDepthRemainReadOnlyRefusals() {
        val invalid = zip("child.zip" to zip("../outside.txt" to "invalid".toByteArray()))
        withDocument(invalid) { source, uri ->
            val fingerprint = requireNotNull(LocalZipDocumentInspector.inspect(context, uri).nestedFingerprint)
            val review = requireNotNull(inspectNestedLocalZip(context, uri, fingerprint))
            assertFalse(review.complete)
            assertEquals(listOf("child.zip"), review.levels.last().path)
            // Android can reject the traversal during ZIP indexing, before the
            // shared Chunks path preflight can emit its more specific reason.
            assertTrue(review.levels.last().problem in setOf(
                "ZIP entry has an unsafe, absolute, ambiguous or excessively deep path",
                "ZIP central directory is invalid or could not be read"
            ))
            assertNull(review.levels.last().streamedBytes)
            assertArrayEquals(invalid, source.readBytes())
        }
        val deep = zip("one.zip" to zip("two.zip" to zip("three.zip" to zip("leaf.txt" to byteArrayOf(7)))))
        withDocument(deep) { source, uri ->
            val fingerprint = requireNotNull(LocalZipDocumentInspector.inspect(context, uri).nestedFingerprint)
            val review = requireNotNull(inspectNestedLocalZip(context, uri, fingerprint))
            assertFalse(review.complete)
            assertEquals(listOf("one.zip", "two.zip", "three.zip"), review.levels.last().path)
            assertTrue(review.levels.last().problem.orEmpty().contains("depth limit"))
            assertNull(review.levels.last().streamedBytes)
            assertArrayEquals(deep, source.readBytes())
        }
    }
    @Test fun savingOneNestedFileRequiresReviewAndKeepsTheOriginalAndExactReceipt() {
        val left = "different sibling bytes".toByteArray()
        val right = "the explicitly chosen nested content".toByteArray()
        val stem = "nested-" + UUID.randomUUID()
        val leafName = "$stem.txt"
        val original = zip("one.zip" to zip(leafName to left),
            "folder/two.zip" to zip(leafName to right))
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = context.contentResolver
        fun rows(): Set<Uri> = buildSet {
            val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            resolver.query(downloads, columns, null, null, null)?.use {
                while (it.moveToNext()) {
                    if (it.getString(1)?.startsWith("$stem-") == true && it.getString(2) == context.packageName)
                        add(ContentUris.withAppendedId(downloads, it.getLong(0)))
                }
            } ?: error("Owned Downloads could not be observed")
        }
        fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
        fun visible(text: String) =
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        val before = rows()
        withDocument(original) { source, uri ->
            try {
                val fingerprint = requireNotNull(LocalZipDocumentInspector.inspect(context, uri).nestedFingerprint)
                rule.setContent {
                    ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalNestedZipReviewPanel(uri, fingerprint)
                    } }
                }
                action("Inspect nested ZIPs")
                rule.waitUntil(15_000) { visible("Nested ZIP integrity review complete.") }
                assertEquals(before, rows())
                action("Choose a verified nested file")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.save-member.1"))
                rule.onNodeWithText("folder/two.zip › $leafName").assertExists()
                assertEquals(before, rows())
                action("Cancel")
                assertEquals(before, rows())
                action("Choose a verified nested file")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.save-member.1"))
                action("Save nested file to Downloads")
                rule.waitUntil(20_000) { visible("Saved and verified:") }
                val published = (rows() - before).single()
                fun bytes() = resolver.openInputStream(published)?.use { it.readBytes() }
                assertArrayEquals(right, bytes())
                assertArrayEquals(original, source.readBytes())

                action("Choose a verified nested file")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.save-member.1"))
                action("Save nested file to Downloads")
                rule.waitUntil(20_000) { visible("This exact nested file was already saved") }
                assertEquals(before + published, rows())

                val replacement = zip("one.zip" to zip(leafName to byteArrayOf(42)),
                    "folder/two.zip" to zip(leafName to right))
                source.writeBytes(replacement)
                action("Choose a verified nested file")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.save-member.0"))
                action("Save nested file to Downloads")
                rule.waitUntil(20_000) { visible("The reviewed ZIP or nested file could not be confirmed") }
                assertEquals(before + published, rows())
                assertArrayEquals(right, bytes())
                assertArrayEquals(replacement, source.readBytes())
            } finally {
                (rows() - before).forEach { resolver.delete(it, null, null) }
            }
        }
    }

    @Test fun exactUnicodeNestedSubtitleKeepsItsBytesAndCompatibleDownloadsName() {
        val rawName = "Cafe\u0301-雪.vtt"
        val payload = "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nExact café 雪\n".toByteArray()
        val original = zip("bundle.zip" to zip(rawName to payload))
        val stem = "reviewed-nested-" + UUID.randomUUID()
        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = context.contentResolver
        var published: Uri? = null
        withDocument(original) { source, uri ->
            try {
                val exact = requireNotNull(LocalZipDocumentInspector.inspect(context, uri).nestedFingerprint)
                rule.setContent {
                    ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalNestedZipReviewPanel(uri, exact)
                    } }
                }
                fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
                action("Inspect nested ZIPs")
                rule.waitUntil(15_000) {
                    rule.onAllNodesWithText("Nested ZIP integrity review complete.").fetchSemanticsNodes().isNotEmpty()
                }
                action("Choose a verified nested file")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.save-member.0"))
                rule.onNodeWithText("bundle.zip › $rawName").assertExists()
                val editor = hasSetTextAction() and hasText("Downloads file name")
                LazyComposeActions.replaceText(rule, editor, "$stem.json")
                rule.onNodeWithText("Save nested file to Downloads").assertIsNotEnabled()
                LazyComposeActions.replaceText(rule, editor, "$stem.vtt")
                action("Save nested file to Downloads")
                try {
                    rule.waitUntil(35_000) {
                        rule.onAllNodesWithText("Saved and verified: $stem-", substring = true)
                            .fetchSemanticsNodes().isNotEmpty()
                    }
                } catch (failure: AssertionError) {
                    logSubtitleSaveState(stem)
                    throw failure
                } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                    logSubtitleSaveState(stem)
                    throw failure
                }
                val stored = rule.onAllNodesWithText("Saved and verified: $stem-", substring = true).fetchSemanticsNodes()
                    .single().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
                    .removePrefix("Saved and verified: ")
                assertTrue(stored.endsWith(".vtt"))
                resolver.query(root, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                    MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE),
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(stored), null)?.use {
                    assertTrue(it.moveToFirst())
                    assertEquals(context.packageName, it.getString(1))
                    assertEquals(if (Build.VERSION.SDK_INT in setOf(29, 37)) "application/octet-stream" else "text/vtt",
                        it.getString(2))
                    assertEquals(payload.size.toLong(), it.getLong(3))
                    published = ContentUris.withAppendedId(root, it.getLong(0))
                    assertFalse(it.moveToNext())
                }
                val saved = requireNotNull(published)
                assertArrayEquals(payload, resolver.openInputStream(saved)?.use { it.readBytes() })
                assertArrayEquals(original, source.readBytes())
                action("Choose a verified nested file")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.save-member.0"))
                LazyComposeActions.replaceText(rule, editor, "$stem.vtt")
                action("Save nested file to Downloads")
                rule.waitUntil(20_000) {
                    rule.onAllNodesWithText("This exact nested file was already saved to Downloads/Chunks Exports.")
                        .fetchSemanticsNodes().isNotEmpty()
                }
            } finally {
                published?.let { resolver.delete(it, null, null) }
            }
        }
    }

    private fun logSubtitleSaveState(stem: String) {
        val records = OwnedMediaStorePublicationJournal.journalRoot(context).toFile().listFiles().orEmpty()
        val operation = records.asSequence().filter { it.name.matches(Regex("[0-9a-f]{32}\\.log")) }
            .mapNotNull { file ->
                OwnedMediaStorePublicationJournal.parse(file.nameWithoutExtension,
                    ExclusiveFsyncJournal.readCompleteLines(file.toPath()))
            }.firstOrNull { it.requestedName.startsWith("$stem-") }
        val actual = operation?.rowUri?.let { raw ->
            val uri = Uri.parse(raw)
            val columns = arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING)
            context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) null else {
                    val mime = cursor.getString(0)
                        .takeIf { it in setOf("text/vtt", "text/plain", "application/octet-stream") } ?: "other"
                    "mime=$mime exactName=${cursor.getString(1) == operation.requestedName} " +
                        "size=${cursor.getLong(2)} pending=${cursor.getInt(3)}"
                }
            }
        }
        Log.i("CHUNKS_NESTED_ZIP", "phase=${operation?.phase?.name ?: "NONE"} " +
            (actual ?: "mime=none exactName=false size=-1 pending=-1"))
    }

}
