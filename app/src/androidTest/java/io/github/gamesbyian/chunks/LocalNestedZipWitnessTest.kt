package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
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
            ForegroundFocusWitness.atBoundary(ForegroundFocusWitness.Stage.NESTED_ZIP_REVIEW_COPY, device, rule.activity.packageName,
                { rule.activity.hasWindowFocus() }) {
                rule.waitUntil(15_000) {
                    val focused = rule.activity.hasWindowFocus()
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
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

    @Test fun reviewedNestedSetPublishesOnlyExplicitFilesAndRefusesReplay() {
        val nonce = "nested" + UUID.randomUUID().toString().replace("-", "")
        val first = "first selected payload".toByteArray()
        val second = "second selected payload".toByteArray()
        val original = zip(
            "left.zip" to zip("Cafe\u0301-雪.txt" to first, "${nonce}skip.txt" to byteArrayOf(7)),
            "right.zip" to zip("Cafe\u0301-雪.txt" to second)
        )
        val resolver = context.contentResolver
        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        fun rows(): Map<String, Uri> {
            val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            return requireNotNull(resolver.query(root, columns, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("$nonce%"), null)).use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        assertEquals(0, cursor.getInt(2))
                        assertEquals(context.packageName, cursor.getString(3))
                        put(cursor.getString(1), ContentUris.withAppendedId(root, cursor.getLong(0)))
                    }
                }
            }
        }
        withDocument(original) { source, uri ->
            val fingerprint = requireNotNull(LocalZipDocumentInspector.inspect(context, uri).nestedFingerprint)
            val report = requireNotNull(inspectNestedLocalZip(context, uri, fingerprint))
            assertEquals(listOf("Cafe\u0301-雪.txt", "${nonce}skip.txt", "Cafe\u0301-雪.txt"), report.choices.map { it.name })
            val planned = listOf(LocalNestedZipPublication.SelectedOutput(report.choices[0], "${nonce}one.txt"),
                LocalNestedZipPublication.SelectedOutput(report.choices[2], "${nonce}two.txt"))
            val wrongCrc = planned[1].copy(source = planned[1].source.copy(crc = planned[1].source.crc xor 1L))
            val earlier = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            assertTrue(LocalNestedZipPublication.saveSelection(context, uri, fingerprint, listOf(planned[0], wrongCrc)) {
                false
            }.message.contains("could not be confirmed"))
            assertTrue(rows().isEmpty())
            assertEquals(earlier, OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context))
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LocalNestedZipReviewPanel(uri, fingerprint) }
                }
            }
            fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            try {
                action("Inspect nested ZIPs")
                action("Choose several verified nested files")
                rule.onNodeWithText("Copy nested ZIP save receipt").assertDoesNotExist()
                rule.onNodeWithText("Review selected nested files").assertIsNotEnabled()
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.batch-member.0"))
                rule.onNodeWithText("Review selected nested files").assertIsNotEnabled()
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.batch-member.2"))
                action("Review selected nested files")
                rule.onNodeWithText("left.zip › Cafe\u0301-雪.txt").assertExists()
                rule.onNodeWithText("right.zip › Cafe\u0301-雪.txt").assertExists()
                rule.onNodeWithText("Save reviewed nested files to Downloads").assertIsNotEnabled()
                assertTrue(rows().isEmpty())
                planned.forEachIndexed { index, selected ->
                    LazyComposeActions.replaceText(rule, hasText("Downloads file name ${index + 1}") and
                        hasSetTextAction(), selected.name)
                }
                action("Save reviewed nested files to Downloads")
                rule.waitUntil(35_000) {
                    rule.onAllNodesWithText("Saved and verified 2 nested files. Original ZIP kept.")
                        .fetchSemanticsNodes().isNotEmpty()
                }
                val saved = rows()
                assertEquals(2, saved.size)
                val expectedReceipt = buildList {
                    add("Saved and verified 2 nested files. Original ZIP kept.")
                    listOf("${nonce}one-" to first, "${nonce}two-" to second).forEach { (prefix, value) ->
                        val published = saved.entries.single { it.key.startsWith(prefix) && it.key.endsWith(".txt") }
                        val actual = requireNotNull(resolver.openInputStream(published.value)).use { it.readBytes() }
                        assertArrayEquals(value, actual)
                        val digest = MessageDigest.getInstance("SHA-256").digest(actual).joinToString("") { "%02x".format(it) }
                        val lines = listOf(published.key, "Verified size · ${actual.size} bytes", "SHA-256 · $digest")
                        lines.forEach { rule.onNodeWithText(it).assertExists() }
                        addAll(lines)
                    }
                }.joinToString("\n")
                val instrument = InstrumentationRegistry.getInstrumentation()
                val device = UiDevice.getInstance(instrument)
                var recovered = false
                ForegroundFocusWitness.atBoundary(ForegroundFocusWitness.Stage.NESTED_ZIP_PUBLISH_COPY, device,
                    rule.activity.packageName, { rule.activity.hasWindowFocus() }) {
                    rule.waitUntil(15_000) {
                        val focused = rule.activity.hasWindowFocus()
                        if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                        focused
                    }
                }
                rule.onNodeWithText("Copy nested ZIP save receipt").performScrollTo().performClick()
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedReceipt }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                action("Close file selection")
                rule.onNodeWithText("Copy nested ZIP save receipt").assertDoesNotExist()
                assertEquals(expectedReceipt, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertEquals(earlier, OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context))
                assertTrue(LocalNestedZipPublication.saveSelection(context, uri, fingerprint, planned) {
                    false
                }.message.contains("earlier Downloads operation"))
                assertTrue(LocalNestedZipPublication.save(context, uri, fingerprint, planned[0].source, planned[0].name) {
                    false
                }.contains("already saved"))
                assertEquals(saved, rows())
                assertArrayEquals(original, source.readBytes())
            } finally {
                rows().values.forEach { resolver.delete(it, null, null) }
            }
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

                source.writeBytes(original)
                assertEquals(1, resolver.delete(published, null, null))
                action("Choose a verified nested file")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.save-member.1"))
                action("Save nested file to Downloads")
                rule.waitUntil(20_000) { visible("The save could not be confirmed") }
                assertEquals("A recorded publication with a missing row must not replay", before, rows())
                assertArrayEquals(original, source.readBytes())
            } finally {
                (rows() - before).forEach { resolver.delete(it, null, null) }
            }
        }
    }

    @Test fun stopButtonCancelsWhileTheExactSourceDocumentIsHeld() {
        val nonce = "stop" + UUID.randomUUID().toString().replace("-", "")
        val original = zip("inner.zip" to zip("${nonce}one.txt" to byteArrayOf(1), "${nonce}two.txt" to byteArrayOf(2)))
        val resolver = context.contentResolver
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        fun countOutputs(): Int {
            val cols = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            val cursor = if (Build.VERSION.SDK_INT == 29) {
                resolver.query(MediaStore.setIncludePending(downloads), cols, null, null, null)
            } else {
                resolver.query(downloads, cols, Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }, null)
            }
            return requireNotNull(cursor).use { rows ->
                var count = 0
                while (rows.moveToNext()) {
                    if (rows.getString(0).startsWith(nonce) && rows.getString(1) == context.packageName) count++
                }
                count
            }
        }
        withDocument(original) { file, uri ->
            val hold = File(file.parentFile, file.name + ".hold-next-read")
            val held = File(file.parentFile, file.name + ".read-held")
            val release = File(file.parentFile, file.name + ".read-release")
            val expected = requireNotNull(LocalZipDocumentInspector.inspect(context, uri).nestedFingerprint)
            val previousAlerts = OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LocalNestedZipReviewPanel(uri, expected) }
                }
            }
            fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            try {
                action("Inspect nested ZIPs")
                action("Choose several verified nested files")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.batch-member.0"))
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.nested-zip.batch-member.1"))
                action("Review selected nested files")
                assertTrue(hold.createNewFile())
                action("Save reviewed nested files to Downloads")
                rule.waitUntil(12_000) { held.exists() }
                action("Stop saving files")
                assertTrue(release.createNewFile())
                rule.waitUntil(15_000) {
                    rule.onAllNodesWithText("Save stopped before creating any Downloads files.")
                        .fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(0, countOutputs())
                assertEquals(previousAlerts, OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context))
                assertArrayEquals(original, file.readBytes())
            } finally {
                release.createNewFile()
                listOf(hold, held, release).forEach { it.delete() }
            }
        }
    }
}
