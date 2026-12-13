package io.github.gamesbyian.chunks

import android.content.ContentUris
import android.content.Intent
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.storage.OwnedDownloadsReplace
import io.github.gamesbyian.chunks.storage.OwnedReplacement
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import io.github.gamesbyian.chunks.storage.PublicationAlreadyRecorded
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Disposable two-process test of actual on-device ZIP batch
 * recovery. Only a separate guarded shell may invoke each phase; all-class
 * UI suites without the phase flag skip it rather than mutating user files.
 */
@RunWith(AndroidJUnit4::class)
class LocalZipBatchColdRestoreInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver
    private val downloads get() =
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    // One host-selected nonce is shared across both processes. Repeated runs
    // against retained app data cannot adopt an earlier test receipt.
    private val runId get() = InstrumentationRegistry.getArguments().getString("chunksBatchRunId").orEmpty()
    private val nested get() = InstrumentationRegistry.getArguments().getString("chunksBatchLayout") == "nested"
    private val fixture get() = File(context.filesDir, "chunks-batch-cold-restore-test-$runId")
    private val marker get() = File(fixture, "receipt.properties")
    private val exactOperationId get() = runId + runId
    private val exactName get() = "exactcold$runId.bin"
    private val exactSource get() = ("exact cold publication " + runId).toByteArray()

    private fun phase(value: String) {
        assumeTrue("Only guarded batch-cold process harness may run",
            InstrumentationRegistry.getArguments().getString("chunksBatchPhase") == value &&
                Build.VERSION.SDK_INT in setOf(29, 35, 37))
        assertTrue("Cold-process phases require a unique shared fixture ID",
            runId.matches(Regex("[0-9a-f]{16}")))
        assertTrue("No physical device may be targeted by this test",
            Build.HARDWARE in setOf("ranchu", "goldfish") ||
                Build.FINGERPRINT.startsWith("generic"))
    }
    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }
    private fun read(uri: Uri): ByteArray =
        requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private fun zip(first: String, second: String) =
        ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { writer ->
                listOf(first, second).forEach { name ->
                    writer.putNextEntry(ZipEntry(name))
                    writer.write(("cold batch: " + name).toByteArray())
                    writer.closeEntry()
                }
            }
        }.toByteArray()

    private fun nestedZip(first: String, second: String) =
        ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { writer ->
                writer.putNextEntry(ZipEntry("inside.zip"))
                writer.write(zip(first, second))
                writer.closeEntry()
            }
        }.toByteArray()

    private fun plan(source: Uri, first: String, second: String): Pair<String, List<LocalNestedZipPublication.SelectedOutput>> {
        val fingerprint = requireNotNull(LocalZipDocumentInspector.inspect(context, source).nestedFingerprint)
        val report = requireNotNull(inspectNestedLocalZip(context, source, fingerprint))
        assertTrue(report.complete)
        return fingerprint to listOf(first, second).map { name ->
            val choice = report.choices.single { it.archives == listOf("inside.zip") && it.name == name }
            LocalNestedZipPublication.SelectedOutput(choice, name)
        }
    }

    private fun createSource(bytes: ByteArray, name: String): Uri {
        val uri = requireNotNull(resolver.insert(downloads, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        requireNotNull(resolver.openOutputStream(uri, "w")).use { it.write(bytes) }
        assertEquals(1, resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null))
        return uri
    }

    /** Read-only, includes pending rows so an interrupted duplicate cannot hide. */
    private fun exactOutputs(prefix: String, publishedOnly: Boolean = false): Set<Uri> {
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING)
        val cursor = if (Build.VERSION.SDK_INT == 29)
            resolver.query(MediaStore.setIncludePending(downloads), cols, null, null, null)
        else resolver.query(downloads, cols, Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }, null)
        return requireNotNull(cursor).use { rows ->
            buildSet {
                while (rows.moveToNext()) {
                    if (rows.getString(1)?.startsWith(prefix + "-") == true &&
                        rows.getString(2) == context.packageName &&
                        (!publishedOnly || rows.getInt(3) == 0))
                        add(ContentUris.withAppendedId(downloads, rows.getLong(0)))
                }
            }
        }
    }

    private fun stoppedWarningCount(): Int =
        OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context)
            .count { it.contains("stopped after 1 of 2") }

    @Test fun phaseA_publishOneThenPersistStoppedBatchBeforeForceStop() {
        phase("a")
        assertTrue("Test fixture cannot adopt an old private receipt", fixture.mkdir())
        val priorStoppedBatches = stoppedWarningCount()
        val nonce = UUID.randomUUID().toString().replace("-", "").take(16)
        val first = "chunkscold" + nonce + ".txt"
        val second = "laterchunkscold" + nonce + ".bin"
        val sourceBytes = if (nested) nestedZip(first, second) else zip(first, second)
        val source = createSource(sourceBytes, "fixture-cold-" + nonce + ".zip")
        val prefix = first.substringBeforeLast('.')
        val secondPrefix = second.substringBeforeLast('.')
        val publishedUri = if (nested) {
            val (fingerprint, selected) = plan(source, first, second)
            val result = LocalNestedZipPublication.saveSelection(context, source, fingerprint, selected) {
                exactOutputs(prefix, publishedOnly = true).isNotEmpty()
            }
            assertEquals("Stopped after 1 verified Downloads file.", result.message)
            val row = result.receipts.single()
            assertTrue(row.publishedName.startsWith("$prefix-"))
            row.uri
        } else {
            val result = LocalMultiZipMediaStoreExport.extractNew(context, source) {
                // A pending row does not count as an independently verified publication.
                exactOutputs(prefix, publishedOnly = true).isNotEmpty()
            }
            assertEquals(result.message, LocalMultiZipMediaStoreExport.State.PARTIAL, result.state)
            assertEquals(1, result.published.size)
            assertEquals(1, result.remaining)
            val row = result.published.single()
            assertEquals(first, row.originalName)
            row.uri
        }
        assertEquals(setOf(publishedUri), exactOutputs(prefix))
        assertTrue("Unpublished second member must not exist, even as a hidden pending row",
            exactOutputs(secondPrefix).isEmpty())
        val expected = ("cold batch: " + first).toByteArray()
        assertArrayEquals(expected, read(publishedUri))
        assertArrayEquals(sourceBytes, read(source))
        assertEquals("Current batch must add exactly one durable partial warning",
            priorStoppedBatches + 1, stoppedWarningCount())

        val exactBytes = exactSource
        val exact = exactBytes.inputStream().use {
            OwnedMediaStoreDocumentPublication.publishVerified(context, exactName, "application/octet-stream",
                it, exactBytes.size.toLong(), sha(exactBytes), exactOperationId = exactOperationId)
        }
        assertEquals(exactOperationId, exact.operationId)
        assertArrayEquals(exactBytes, read(exact.uri))

        // Use the exact owned publication above as a staged source. Keep both rows across force-stop.
        val replacement = OwnedMediaStoreDocumentPublication.publish(context, "replaced$runId.bin",
            "application/octet-stream", ByteArray(exactBytes.size) { 31 })
        val smaller = OwnedMediaStoreDocumentPublication.publish(context, "grown$runId.bin",
            "application/octet-stream", ByteArray(7) { 11 })
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val review = requireNotNull(OwnedDownloadsReplace.review(context, engine, exactOperationId, replacement.operationId))
            assertEquals(OwnedReplacement.Result.VERIFIED, OwnedDownloadsReplace.replace(context, engine, review) { true })
            val growth = requireNotNull(OwnedDownloadsReplace.review(context, engine, exactOperationId,
                smaller.operationId, grow = true))
            val outcome = OwnedDownloadsReplace.replace(context, engine, growth) { true }
            assertTrue(outcome == OwnedReplacement.Result.UNKNOWN || outcome == OwnedReplacement.Result.VERIFIED)
            assertArrayEquals(exactBytes, read(smaller.uri))
        }
        assertArrayEquals(exactBytes, read(replacement.uri))
        assertArrayEquals(exactBytes, read(exact.uri))
        Properties().apply {
            setProperty("replacement", replacement.operationId)
            setProperty("growth", smaller.operationId)
            setProperty("grownUri", smaller.uri.toString())
            setProperty("expectedStoppedWarnings", (priorStoppedBatches + 1).toString())
            setProperty("prefix", prefix)
            setProperty("secondPrefix", secondPrefix)
            setProperty("source", source.toString())
            setProperty("published", publishedUri.toString())
            setProperty("layout", if (nested) "nested" else "flat")
            setProperty("payloadSha", sha(expected))
            setProperty("sourceSha", sha(sourceBytes))
            setProperty("exactPublished", exact.uri.toString())
        }.also { receipt ->
            FileOutputStream(marker).use { stream ->
                receipt.store(stream, "Disposable ZIP batch cold-process receipt")
                stream.fd.sync()
            }
        }
        android.util.Log.i("ChunksBatchCold",
            "CHUNKS_BATCH_COLD phase=a partial=true verified=1 original=true exact_intent=true replacement=true growth=true")
        // Do not delete or clear the app. The harness force-stops this process.
    }

    @Test fun phaseB_coldProcessRecoveryShowsWarningWithoutCreatingAnotherRow() {
        phase("b")
        android.util.Log.i("ChunksBatchStage", "receipt")
        assertTrue("A different process must retain the first phase's receipt", marker.isFile)
        val receipt = Properties().apply { marker.inputStream().use { load(it) } }
        assertEquals(if (nested) "nested" else "flat", receipt.getProperty("layout"))
        val prefix = requireNotNull(receipt.getProperty("prefix"))
        assertTrue(prefix.matches(Regex("chunkscold[0-9a-f]{16}")))
        val secondPrefix = requireNotNull(receipt.getProperty("secondPrefix"))
        assertEquals("later" + prefix, secondPrefix)
        val source = Uri.parse(requireNotNull(receipt.getProperty("source")))
        val published = Uri.parse(requireNotNull(receipt.getProperty("published")))
        val before = exactOutputs(prefix)
        val secondBefore = exactOutputs(secondPrefix)
        assertTrue("Cold recovery must not silently create the second published OR pending row",
            secondBefore.isEmpty())
        assertEquals("Cold restore must never auto-create the remaining batch row",
            setOf(published), before)
        assertEquals(receipt.getProperty("payloadSha"), sha(read(published)))
        assertEquals(receipt.getProperty("sourceSha"), sha(read(source)))
        assertEquals("Cold recovery must retain this run\'s additional batch warning",
            requireNotNull(receipt.getProperty("expectedStoppedWarnings")).toInt(),
            stoppedWarningCount())

        android.util.Log.i("ChunksBatchStage", "warning")
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme { LocalZipInterruptedExtractions() } } }
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("An earlier ZIP batch was stopped after 1 of 2",
                    substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Earlier file operations need review").assertExists()
        }
        assertEquals("UI recovery may not publish more first-member objects", before, exactOutputs(prefix))
        assertEquals("UI recovery may not create any second-member objects",
            secondBefore, exactOutputs(secondPrefix))
        assertEquals(receipt.getProperty("payloadSha"), sha(read(published)))
        assertEquals(receipt.getProperty("sourceSha"), sha(read(source)))
        if (nested) {
            val (fingerprint, selected) = plan(source, "$prefix.txt", "$secondPrefix.bin")
            val replay = LocalNestedZipPublication.saveSelection(context, source, fingerprint, selected) { false }
            assertTrue(replay.message.contains("earlier Downloads operation"))
            assertTrue(replay.receipts.isEmpty())
            assertEquals(before, exactOutputs(prefix))
            assertEquals(secondBefore, exactOutputs(secondPrefix))
        }
        android.util.Log.i("ChunksBatchStage", "exact")
        val exactPublished = Uri.parse(requireNotNull(receipt.getProperty("exactPublished")))
        val exactPrefix = exactName.substringBeforeLast('.')
        val exactBytes = exactSource
        assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
            OwnedMediaStorePublicationJournal.assess(context, exactOperationId).verdict)
        android.util.Log.i("ChunksBatchStage", "growth")
        val grownId = requireNotNull(receipt.getProperty("growth"))
        val grown = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, grownId))
        val grownUri = Uri.parse(requireNotNull(receipt.getProperty("grownUri")))
        assertEquals(grownUri.toString(), grown.rowUri)
        assertEquals(7L, grown.expectedSize)
        assertEquals(setOf(grownUri), exactOutputs("grown$runId"))
        assertEquals(OwnedReplacement.Result.MATCH, OwnedDownloadsReplace.inspect(context, grownId))
        assertArrayEquals(exactBytes, read(grownUri))
        android.util.Log.i("ChunksBatchStage", "replacement")
        val replacedId = requireNotNull(receipt.getProperty("replacement"))
        val replaced = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, replacedId))
        val replacedUri = Uri.parse(requireNotNull(replaced.rowUri))
        assertEquals(setOf(replacedUri), exactOutputs("replaced$runId"))
        assertEquals(OwnedReplacement.Result.MATCH, OwnedDownloadsReplace.inspect(context, replacedId))
        assertArrayEquals(exactBytes, read(replacedUri))
        val exactRecorded = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, exactOperationId))
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        android.util.Log.i("ChunksBatchStage", "launch")
        ActivityScenario.launch<MainActivity>(launch).use {
            LazyComposeActions.activateOnce(compose, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
            android.util.Log.i("ChunksBatchStage", "settings")
            LazyComposeActions.activateOnce(compose, hasText("Downloads & storage") and hasClickAction())
            android.util.Log.i("ChunksBatchStage", "history")
            LazyComposeActions.activateOnce(compose, hasText("Review Downloads export receipts") and hasClickAction())
            android.util.Log.i("ChunksBatchStage", "check-source")
            LazyComposeActions.activateOnce(compose, hasText("Check export ${exactRecorded.requestedName}") and hasClickAction())
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("The published Downloads file matches the verified bytes.")
                    .fetchSemanticsNodes().size == 1
            }
            android.util.Log.i("ChunksBatchStage", "check-replacement")
            LazyComposeActions.activateOnce(compose, hasText("Check export ${replaced.requestedName}") and hasClickAction())
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("Replacement · " + OwnedReplacement.Result.MATCH.label)
                    .fetchSemanticsNodes().size == 1
            }
        }
        android.util.Log.i("ChunksBatchStage", "replay")
        assertEquals(setOf(replacedUri), exactOutputs("replaced$runId"))
        assertArrayEquals(exactBytes, read(replacedUri))
        assertEquals(setOf(exactPublished), exactOutputs(exactPrefix))
        try {
            exactBytes.inputStream().use {
                OwnedMediaStoreDocumentPublication.publishVerified(context, exactName, "application/octet-stream",
                    it, exactBytes.size.toLong(), sha(exactBytes), exactOperationId = exactOperationId)
            }
            fail("Cold publication replay created another row for this exact intent")
        } catch (_: PublicationAlreadyRecorded) { }
        assertEquals(setOf(exactPublished), exactOutputs(exactPrefix))
        assertArrayEquals(exactBytes, read(exactPublished))
        assertEquals(setOf(grownUri), exactOutputs("grown$runId"))
        assertArrayEquals(exactBytes, read(grownUri))
        android.util.Log.i("ChunksBatchCold",
            "CHUNKS_BATCH_COLD phase=b cold=true warning=true original=true no_duplicate=true exact_intent_refused=true receipt_review=true replacement_checked=true growth_checked=true")
        // Cleanup ONLY exact returned test-owned provider row IDs. Production
        // recovery has no mutation or cleanup path whatsoever.
        android.util.Log.i("ChunksBatchStage", "cleanup")
        assertEquals(1, resolver.delete(published, null, null))
        assertEquals(1, resolver.delete(source, null, null))
        assertEquals(1, resolver.delete(exactPublished, null, null))
        assertEquals(1, resolver.delete(replacedUri, null, null))
        assertEquals(1, resolver.delete(grownUri, null, null))
        // Leave private receipt/journal on the ephemeral emulator for audit.
    }
}
