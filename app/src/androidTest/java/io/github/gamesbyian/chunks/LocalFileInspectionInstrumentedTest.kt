package io.github.gamesbyian.chunks

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.debug.HeldChecksumDocumentsProvider
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalFileInspectionInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun fixtureRoot() = File(context.cacheDir, "inspection-${System.nanoTime()}").apply {
        assertTrue(mkdir())
    }

    @Test fun streamsLargerThanLibraryCopyLimitAndRetainsOnlyRequestedPrefix() {
        val root = fixtureRoot()
        try {
            val bytes = ByteArray(9 * 1024 * 1024 + 31).also { Random(77).nextBytes(it) }
            val file = File(root, "large.bin").apply { writeBytes(bytes) }
            val progress = mutableListOf<Long>()
            val result = LocalPinnedPayloadRead.read(root, file, bytes.size.toLong(),
                captureLimit = 64, cancelled = { false }, onProgress = { progress += it })
            assertEquals(sha256(bytes), result.sha256)
            assertArrayEquals(bytes.copyOf(64), result.captured)
            assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
            assertEquals(2L * bytes.size, progress.last())
            assertArrayEquals(bytes, file.readBytes())
            val empty = File(root, "empty.txt").apply { writeBytes(byteArrayOf()) }
            val zero = LocalPinnedPayloadRead.read(root, empty, 0, 64, { false })
            assertEquals(sha256(byteArrayOf()), zero.sha256)
            assertEquals(0, zero.captured.size)
        } finally { root.deleteRecursively() }
    }

    @Test fun legacyChecksumsAreOptInAndMatchIndependentKnownVectors() {
        val root = fixtureRoot()
        try {
            val bytes = "123456789".toByteArray(Charsets.US_ASCII)
            val file = File(root, "vector.bin").apply { writeBytes(bytes) }
            val ordinary = LocalPinnedPayloadRead.read(root, file, bytes.size.toLong(), 0, { false })
            assertTrue("Default read must not calculate legacy checksums", ordinary.legacy.isEmpty())
            val legacy = LocalPinnedPayloadRead.read(root, file, bytes.size.toLong(), 0,
                cancelled = { false }, includeLegacy = true)
            assertEquals(ordinary.sha256, legacy.sha256)
            assertEquals("f7c3bc1d808e04732adf679965ccc34ca7ae3441",
                legacy.legacy[LocalChecksumComparison.Algorithm.SHA1])
            assertEquals("25f9e794323b453885f5181f1b624d0b",
                legacy.legacy[LocalChecksumComparison.Algorithm.MD5])
            assertEquals("cbf43926", legacy.legacy[LocalChecksumComparison.Algorithm.CRC32])
            assertEquals(0, legacy.captured.size)
            assertArrayEquals(bytes, file.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test fun pinnedReadRejectsSubstitutionCancellationAndLeafSymlinkWithoutChangingEitherFile() {
        val root = fixtureRoot()
        try {
            val old = ByteArray(200_000).also { Random(5).nextBytes(it) }
            val replacement = ByteArray(old.size).also { Random(6).nextBytes(it) }
            val file = File(root, "reviewed.bin").apply { writeBytes(old) }
            val retired = File(root, "retired.bin")
            var swapped = false
            val failure = runCatching {
                LocalPinnedPayloadRead.read(root, file, old.size.toLong(), 0, { false }) {
                    if (!swapped) {
                        assertTrue(file.renameTo(retired))
                        file.writeBytes(replacement)
                        swapped = true
                    }
                }
            }.exceptionOrNull()
            assertTrue(swapped)
            assertTrue(failure is IOException)
            assertArrayEquals(old, retired.readBytes())
            assertArrayEquals(replacement, file.readBytes())
            assertTrue(runCatching {
                LocalPinnedPayloadRead.read(root, file, replacement.size.toLong(), 0, { true })
            }.exceptionOrNull() is IOException)
            val link = File(root, "link.bin")
            android.system.Os.symlink(retired.absolutePath, link.absolutePath)
            assertNotNull(runCatching {
                LocalPinnedPayloadRead.read(root, link, old.size.toLong(), 0, { false })
            }.exceptionOrNull())
            assertArrayEquals(old, retired.readBytes())
            assertArrayEquals(replacement, file.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test fun canonicalLocalDetailsInspectsRealCompletedNativeFileWithoutChangingSeedingBytes() {
        val root = fixtureRoot()
        val source = File(root, "Source").apply { assertTrue(mkdir()) }
        val bytes = "<script>inert NFO text</script>\n".toByteArray()
        val file = File(source, "release.nfo").apply { writeBytes(bytes) }
        val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            local.start()
            // Version 1: the legacy add carries no verified v2 identity, and since the full-identity
            // piece-map check a hybrid without one is (correctly) refused its piece map.
            val torrent = TorrentBuilder().flags(TorrentBuilder.V1_ONLY).path(source).pieceSize(16 * 1024)
                .generate().entry().bencode()
            val hash = (local.addStopped(torrent, root) as LocalAddResult.AddedStopped).status.infoHash
            local.resume(hash)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (local.status(hash)?.state != LocalTransferState.SEEDING) {
                if (System.nanoTime() > deadline) fail("Real native inspection fixture did not seed")
                Thread.sleep(100)
            }
            val review = requireNotNull(LocalFileInspection.review(local, hash))
            val row = review.files.single()
            var refusedProgress = 0
            val stale = LocalFileInspection.inspect(local,
                review.copy(nativeToken = review.nativeToken + "-obsolete"), row,
                onProgress = { refusedProgress++ })
            assertTrue(stale is LocalFileInspection.Outcome.Refused)
            assertEquals(0, refusedProgress)
            val wrongRow = LocalFileInspection.inspect(local, review, row.copy(index = row.index + 1),
                onProgress = { refusedProgress++ })
            assertTrue(wrongRow is LocalFileInspection.Outcome.Refused)
            assertEquals(0, refusedProgress)

            // Exercise the production Details entrypoint, not an isolated mock inspection.
            val fence = LocalMutationFence.revision
            compose.waitUntil(5_000) {
                LocalDetailsRuns.running.isEmpty() &&
                    fence.acceptObservation(fence.snapshot(), emptyList<Any>())
            }
            val port = EngineLocalDetailsPort(local)
            compose.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalDetailsOperations(hash, current = true, stale = false, engine = { port })
                    }
                }
            }
            fun revealPieceText(label: String) = compose.onNodeWithText(label).performScrollTo()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("Review verified pieces")).fetchSemanticsNodes().isNotEmpty()
            }
            revealPieceText("Review verified pieces").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("1 of 1 pieces verified · last read")).fetchSemanticsNodes().isNotEmpty()
            }
            revealPieceText("Piece map layers…").performClick()
            revealPieceText("Peer availability").performClick()
            revealPieceText("Peer availability: unknown for this observation.").assertExists()
            revealPieceText("Shared boundaries").performClick()
            revealPieceText("Piece 1 · 0 of 1 · Shared boundaries").assertExists()
            revealPieceText("Hide piece map layers").performClick()
            compose.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performScrollTo().performClick()
            compose.onNodeWithText("Inspect checksums…").performScrollTo().performClick()
            val label = "Inspect " + row.path + " (" + row.sizeBytes + " bytes)"
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(label).performScrollTo().performClick()
            val expected = "SHA-256: " + sha256(bytes)
            compose.waitUntil(45_000) { compose.onAllNodes(hasText(expected)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(expected).assertExists()
            compose.onNodeWithText("UTF-8 text preview").assertExists()
            compose.onNodeWithText("<script>inert NFO text</script>", substring = true).assertExists()
            compose.onNodeWithText("Include legacy checksums: Off").performScrollTo().performClick()
            compose.onNodeWithText(label).performScrollTo().performClick()
            val crc = java.util.zip.CRC32().apply { update(bytes) }.value.toString(16).padStart(8, '0')
            val crcLabel = "CRC-32 (non-cryptographic): " + crc
            compose.waitUntil(45_000) { compose.onAllNodes(hasText(crcLabel)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(crcLabel).assertExists()
            compose.onNodeWithText("Compare CRC-32 (non-cryptographic)").performScrollTo().performClick()
            compose.onNodeWithText("Compare supplied CRC-32 (non-cryptographic)").performScrollTo()
                .performTextInput(row.path + " " + crc)
            compose.onNodeWithText("Matches supplied checksum. Its origin is not verified.").assertExists()
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(LocalTransferState.SEEDING, local.status(hash)?.state)
        } finally {
            local.close()
            root.deleteRecursively()
        }
    }

    @Test fun canonicalDetailsReviewsAndComparesManifestAgainstTwoRealSeedingFiles() {
        val root = fixtureRoot()
        val source = File(root, "Release").apply { assertTrue(mkdir()) }
        val first = "first known file".toByteArray()
        val second = "second known file".toByteArray()
        val firstFile = File(source, "first.bin").apply { writeBytes(first) }
        val secondFile = File(source, "second file.bin").apply { writeBytes(second) }
        val providerRoot = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val documents = Files.createTempDirectory(providerRoot.toPath(), "checksums-").toFile()
        val text = "${sha256(first)} *Release/first.bin\n${sha256(first)}  Release/second file.bin\n" +
            "${sha256(second)}  second file.bin\n"
        val document = File(documents, "release.sha256").apply { writeText(text) }
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
            "root/${document.relativeTo(providerRoot).invariantSeparatorsPath}")
        val request = AtomicInteger(-1)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                input: I, options: ActivityOptionsCompat?) {
                val intent = contract.createIntent(context, input)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                request.set(requestCode)
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        fun grants() = context.contentResolver.persistedUriPermissions
            .map { Triple(it.uri, it.isReadPermission, it.isWritePermission) }.toSet()
        val initialGrants = grants()
        val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            local.start()
            val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            val hash = (local.addStopped(torrent, root) as LocalAddResult.AddedStopped).status.infoHash
            local.resume(hash)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (local.status(hash)?.state != LocalTransferState.SEEDING) {
                if (System.nanoTime() > deadline) fail("Manifest fixture did not seed")
                Thread.sleep(100)
            }
            val review = requireNotNull(LocalFileInspection.review(local, hash))
            val algorithm = LocalChecksumComparison.Algorithm.SHA256
            val plan = (LocalChecksumManifest.review(text.byteInputStream(), algorithm, review.files) as
                LocalChecksumManifest.ReviewResult.Ready).plan
            assertEquals(2, plan.eligibleCount)
            var progress = 0L
            val stale = LocalFileInspection.inspectManifest(local,
                review.copy(nativeToken = "stale"), plan, { false }) { progress = it }
            assertTrue(stale is LocalChecksumManifest.Outcome.Refused)
            assertEquals(0L, progress)
            val cancelled = LocalFileInspection.inspectManifest(local, review, plan, { true }) { progress = it }
            assertTrue(cancelled is LocalChecksumManifest.Outcome.Refused)
            assertEquals(0L, progress)

            val port = EngineLocalDetailsPort(local)
            val permitted = mutableStateOf(true)
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    ChunksTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            LocalDetailsOperations(hash, current = permitted.value, stale = false,
                                copyOwner = DetailCopyOwner(hash to review.nativeToken) { permitted.value }, engine = { port })
                        }
                    }
                }
            }
            compose.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performScrollTo().performClick()
            compose.onNodeWithText("Inspect checksums…").performScrollTo().performClick()
            val picker = "Choose checksum manifest…"
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(picker)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(picker).performScrollTo().performClick()
            compose.onNodeWithText("GNU SHA-256").performClick()
            compose.waitUntil(5_000) { request.get() != -1 }
            compose.runOnIdle { registry.dispatchResult(request.getAndSet(-1), Activity.RESULT_OK, Intent().setData(uri)) }
            val compare = "Compare 2 manifest files"
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(compare)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Release/first.bin — Ready to compare").assertExists()
            compose.onNodeWithText("second file.bin — No exact eligible file").assertExists()
            compose.onNodeWithText(compare).performScrollTo().performClick()
            val summary = "1 matched, 1 differed, 1 had no eligible file, 0 could not be read."
            compose.waitUntil(45_000) { compose.onAllNodes(hasText(summary)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Release/first.bin — Matches supplied checksum").assertExists()
            compose.onNodeWithText("Release/second file.bin — Differs from supplied checksum").assertExists()
            val copy = hasText("Copy displayed manifest rows") and hasClickAction()
            val expected = listOf("GNU SHA-256 · 3 rows · 2 exact eligible files", summary,
                "Anyone could have written the manifest. A match neither verifies its origin nor checks BitTorrent pieces.",
                "Manifest rows 1–3 of 3", "Release/first.bin — Matches supplied checksum",
                "Release/second file.bin — Differs from supplied checksum", "second file.bin — No exact eligible file")
                .joinToString("\n")
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            var recoveredFocus = false
            ForegroundFocusWitness.atBoundary(ForegroundFocusWitness.Stage.FILES_MANIFEST_COPY, device, compose.activity.packageName,
                { compose.activity.hasWindowFocus() }) {
                compose.waitUntil(15_000) {
                    val focused = compose.activity.hasWindowFocus()
                    if (!focused && !recoveredFocus) recoveredFocus = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
            }
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            LazyComposeActions.activateOnce(compose, copy)
            compose.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            compose.runOnIdle { permitted.value = false }
            compose.onNode(copy).assertDoesNotExist()
            assertEquals(initialGrants, grants())
            assertEquals(text, document.readText())
            assertArrayEquals(first, firstFile.readBytes())
            assertArrayEquals(second, secondFile.readBytes())
            assertEquals(review, LocalFileInspection.review(local, hash))
            assertEquals(LocalTransferState.SEEDING, local.status(hash)?.state)
        } finally {
            local.close()
            root.deleteRecursively()
            documents.deleteRecursively()
        }
    }

    @Test fun cancellingAHeldManifestPipeAllowsANewExactReviewBeforeTheProviderReleasesIt() = runBlocking {
        val token = UUID.randomUUID().toString().replace("-", "")
        val directory = HeldChecksumDocumentsProvider.directory(context, token).apply { check(mkdir()) }
        val release = File(directory, "release")
        val finished = File(directory, "pipe-closed")
        val row = "${sha256("known bytes".toByteArray())} *owned.bin\n"
        File(directory, "manifest.sha256").writeText(row)
        fun uri(mode: String) = DocumentsContract.buildDocumentUri(HeldChecksumDocumentsProvider.authority(context), "$token/$mode")
        val algorithm = LocalChecksumComparison.Algorithm.SHA256
        val pending = async { LocalChecksumManifestDocument.review(context, uri("held"), algorithm, emptyList()) }
        try {
            withTimeout(5_000) { while (!File(directory, "pipe-held").isFile) delay(25) }
            assertFalse(pending.isCompleted)
            withTimeout(2_000) { pending.cancelAndJoin() }
            assertTrue(pending.isCancelled)
            assertFalse(finished.exists())
            val next = withTimeout(5_000) { LocalChecksumManifestDocument.review(context, uri("ready"), algorithm, emptyList()) }
            assertTrue(next is LocalChecksumManifest.ReviewResult.Ready)
            next as LocalChecksumManifest.ReviewResult.Ready
            assertEquals("owned.bin", next.plan.entries.single().row.path)
            assertFalse(release.exists())
            assertFalse(finished.exists())
        } finally {
            release.createNewFile()
            withTimeout(5_000) { while (!finished.isFile) delay(25) }
            directory.deleteRecursively()
        }
    }
}
