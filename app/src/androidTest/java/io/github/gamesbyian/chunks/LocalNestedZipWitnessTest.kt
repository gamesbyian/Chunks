package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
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
}
