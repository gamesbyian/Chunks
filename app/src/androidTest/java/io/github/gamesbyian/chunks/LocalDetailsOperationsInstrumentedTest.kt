package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.util.Random
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.libtorrent4j.TorrentBuilder

/**
 * Canonical local Details operations against the Android native engine (emulator, shipped
 * POSIX backend): the file list, Remove keeping data, and Remove with exact payload deletion
 * that spares an unrelated sibling. Not physical-device or SAF/MediaStore proof.
 */
@RunWith(AndroidJUnit4::class)
class LocalDetailsOperationsInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var work: File
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun setUp() {
        work = File(context.filesDir, "details-ops-test").apply { deleteRecursively(); mkdirs() }
        val fence = LocalMutationFence.revision
        fence.acceptObservation(fence.snapshot(), emptyList<Any>())
    }

    @After fun tearDown() {
        val failures = mutableListOf<Throwable>()
        fun cleanup(action: () -> Unit) {
            runCatching(action).exceptionOrNull()?.let(failures::add)
        }
        cleanup { finishOwnedDetails() }
        engines.forEach { engine -> cleanup { engine.close() } }
        cleanup { assertTrue("Remove the Local Details fixture", work.deleteRecursively()) }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun finishOwnedDetails(timeoutMillis: Long = 30_000) {
        // A held command must fail here before a later test needs the shared fence.
        rule.waitUntil(timeoutMillis) { LocalDetailsRuns.running.isEmpty() }
        val fence = LocalMutationFence.revision
        val revision = fence.snapshot()
        val inventory = engines.flatMap { requireNotNull(it.completeIdentityInventory()) }
        assertTrue("Accept the test engines' completed cleanup observation",
            fence.acceptObservation(revision, inventory))
        assertFalse("The Local Details test left its mutation fence blocked", fence.blocksMutations())
        LocalDetailsRuns.outcomes.clear()
    }

    @Test fun teardownRefusesAHeldDetailsRunUntilItActuallySettles() {
        val release = CompletableDeferred<Unit>()
        val hash = "fa".repeat(20)
        assertTrue(LocalDetailsRuns.run(hash) {
            release.await()
            null
        })
        try {
            assertThrows(ComposeTimeoutException::class.java) { finishOwnedDetails(timeoutMillis = 100) }
            assertTrue(LocalDetailsRuns.running[hash] == true)
            assertTrue(LocalMutationFence.revision.blocksMutations())
        } finally {
            release.complete(Unit)
        }
        finishOwnedDetails()
        assertNull(LocalDetailsRuns.running[hash])
    }

    private fun seededJob(name: String): Triple<LocalTorrentEngine, String, File> {
        val parent = File(work, name).apply { mkdirs() }
        val root = File(parent, "Chunks details fixture").apply { mkdirs() }
        File(root, "a.bin").writeBytes(ByteArray(200_000).also { Random(1).nextBytes(it) })
        File(root, "b.bin").writeBytes(ByteArray(120_000).also { Random(2).nextBytes(it) })
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val job = (engine.addStopped(torrent, parent) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(job.infoHash).outcome)
        rule.waitUntil(60_000) { engine.status(job.infoHash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(job.infoHash).outcome)
        return Triple(engine, job.infoHash, root)
    }

    // Hosted in a vertical scroll, as canonical Details is.
    private fun show(engine: LocalTorrentEngine, hash: String) = rule.setContent {
        ChunksTheme {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                LocalDetailsOperations(hash, current = true, stale = false, engine = { EngineLocalDetailsPort(engine) })
            }
        }
    }

    /** Wait for an enabled control, then tap it once; a timeout reports the semantics tree. */
    private fun tap(tag: String) {
        try {
            rule.waitUntil(30_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes()
                .any { it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Disabled) { null } == null } }
        } catch (timeout: Throwable) {
            throw AssertionError("$tag never became actionable; fence=${LocalMutationFence.revision.blocksMutations()} " +
                "running=${LocalDetailsRuns.running.keys} tree=" +
                runCatching { rule.onRoot(useUnmergedTree = true).printToString() }.getOrDefault("?"), timeout)
        }
        rule.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun waitText(text: String) = rule.waitUntil(30_000) {
        rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun filesThenRemoveKeepingDataLeavesEveryByte() {
        val (engine, hash, root) = seededJob("keep")
        val before = root.listFiles()!!.associate { it.name to it.readBytes() }
        show(engine, hash)
        tap(ChunksSemantics.DETAILS_LOCAL_FILES)
        waitText("b.bin")
        tap(ChunksSemantics.DETAILS_LOCAL_REMOVE)
        waitText("Remove from this device:")
        rule.onNodeWithText("Remove transfer, keep data").performScrollTo().performClick()
        waitText("Downloaded files were kept")
        assertNull(engine.status(hash))
        for ((name, bytes) in before) assertArrayEquals(name, bytes, File(root, name).readBytes())
    }

    @Test fun removeWithDataDeletesExactlyThePayloadAndSparesASibling() {
        val (engine, hash, root) = seededJob("data")
        val sibling = File(root.parentFile, "unrelated.txt").apply { writeText("keep me") }
        show(engine, hash)
        LazyComposeActions.activateOnce(rule, androidx.compose.ui.test.hasTestTag(ChunksSemantics.DETAILS_LOCAL_REMOVE))
        waitText("Remove from this device:")
        tap(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA)
        waitText("Verified: the reviewed transfer was removed")
        assertNull(engine.status(hash))
        assertFalse(File(root, "a.bin").exists())
        assertFalse(File(root, "b.bin").exists())
        assertTrue("unrelated sibling kept", sibling.isFile && sibling.readText() == "keep me")
    }

    @Test fun importedDefinitionComparesAgainstTheSelectedStoppedTransferWithoutCreatingAnotherJob() {
        val payload = File(work, "cross-seed.bin")
        // Beyond the original capture ceiling, with a non-aligned final piece.
        val bytes = ByteArray(9 * 1024 * 1024 + 123).also { Random(41).nextBytes(it) }
        payload.writeBytes(bytes)
        fun definition(privateTorrent: Boolean, pieceLength: Int = 256 * 1024) =
            TorrentBuilder().path(payload).pieceSize(pieceLength)
                .flags(TorrentBuilder.V1_ONLY).setPrivate(privateTorrent).generate().entry().bencode()
        val original = definition(true)
        val candidate = definition(false)
        val differentGeometry = definition(false, 512 * 1024)
        val renamedFile = File(work, "candidate-renamed.bin").apply { writeBytes(bytes) }
        val renamedDefinition = TorrentBuilder().path(renamedFile).pieceSize(256 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        assertTrue(renamedFile.delete())
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(original, work) as LocalAddResult.AddedStopped).status.infoHash
        val selected = File(FixtureDocumentsProvider.baseDir(context), "cross-seed-compare-witness.torrent")
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context), "root/${selected.name}")
        var opened = 0
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                    opened++
                    dispatchResult(requestCode, uri)
                }
            }
        }
        try {
            selected.parentFile?.mkdirs()
            selected.writeBytes(candidate)
            rule.setContent {
                ChunksTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                            .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                            LocalDetailsOperations(hash, current = true, stale = false,
                                copyOwner = DetailCopyOwner(hash) { engine.status(hash)?.stopped == true },
                                engine = { EngineLocalDetailsPort(engine) })
                        }
                    }
                }
            }
            rule.onNodeWithText("Compare a .torrent for cross-seeding").performScrollTo().performClick()
            waitText("Needs verification. The definitions agree on v1 piece hashes and file paths.")
            waitText("Files on disk still need verification.")
            waitText("The definitions differ in tracker privacy.")
            rule.onNodeWithText("Review definition layouts").performScrollTo().performClick()
            waitText("Selected definition")
            waitText("Imported definition")
            waitText("Offset 0 bytes · length ${bytes.size} bytes")
            waitText("Private torrent")
            waitText("Public torrent")
            rule.onNodeWithText("Hide definition layouts").performScrollTo().performClick()
            val verify = "Check file against candidate piece hashes"
            rule.onNodeWithText(verify).performScrollTo().performClick()
            waitText("All candidate piece hashes matched the independently read file")
            assertArrayEquals(bytes, payload.readBytes())
            // The engine's stopped registration remains unchanged. Same length
            // and unchanged metainfo must not make corrupt on-disk bytes match.
            val changed = bytes.copyOf().also { it[it.lastIndex] = it[it.lastIndex].inc() }
            payload.writeBytes(changed)
            rule.onNodeWithText(verify).performScrollTo().performClick()
            waitText("The file's bytes do not match the candidate piece hashes.")
            assertArrayEquals(changed, payload.readBytes())
            payload.writeBytes(bytes)
            rule.runOnIdle { assertEquals(1, opened) }
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertTrue(requireNotNull(engine.status(hash)).stopped)
            assertArrayEquals(bytes, payload.readBytes())
            assertArrayEquals(candidate, selected.readBytes())

            // Same file and Place, a new independently reviewed candidate with
            // different piece geometry. The source registration is unchanged.
            selected.writeBytes(differentGeometry)
            rule.onNodeWithText("Compare a .torrent for cross-seeding").performScrollTo().performClick()
            waitText("Needs verification. The definitions use different v1 piece lengths.")
            rule.onNodeWithText(verify).performScrollTo().performClick()
            waitText("All candidate piece hashes matched the independently read file")
            payload.writeBytes(changed)
            rule.onNodeWithText(verify).performScrollTo().performClick()
            waitText("The file's bytes do not match the candidate piece hashes.")
            assertArrayEquals(changed, payload.readBytes())
            payload.writeBytes(bytes)
            rule.runOnIdle { assertEquals(2, opened) }
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertTrue(requireNotNull(engine.status(hash)).stopped)
            assertArrayEquals(bytes, payload.readBytes())
            assertArrayEquals(differentGeometry, selected.readBytes())

            selected.writeBytes(renamedDefinition)
            rule.onNodeWithText("Compare a .torrent for cross-seeding").performScrollTo().performClick()
            waitText("Needs verification. The v1 piece hashes agree, and the file mapping differs.")
            val verifyMapping = "Check proposed mapping against candidate piece hashes"
            rule.onNodeWithText(verifyMapping).performScrollTo().assertIsNotEnabled()
            rule.onNodeWithText("Review proposed file mapping").performScrollTo().performClick()
            waitText("Source: cross-seed.bin")
            waitText("Candidate: candidate-renamed.bin")
            rule.onNodeWithText("Review mapping text for copying").performScrollTo().performClick()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val displayed = "Source: cross-seed.bin\nCandidate: candidate-renamed.bin · ${bytes.size} bytes"
            waitText(displayed)
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            try {
                rule.awaitClipboardDialogFocus(rule.activity, device)
            } catch (timeout: ComposeTimeoutException) {
                runCatching { rule.recordClipboardCheckpoint(rule.activity, device, "mapping", "before-copy") }
                throw timeout
            }
            LazyComposeActions.activateOnce(rule, hasText("Copy displayed mapping") and hasClickAction(),
                scrollToTarget = false)
            try {
                rule.waitUntil(10_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == displayed }
            } catch (timeout: ComposeTimeoutException) {
                runCatching { rule.recordClipboardCheckpoint(rule.activity, device, "mapping", "readback") }
                throw timeout
            }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertArrayEquals(bytes, payload.readBytes())
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertFalse(renamedFile.exists())
            LazyComposeActions.activateOnce(rule, hasText("Done") and hasClickAction(), scrollToTarget = false)
            rule.onNodeWithText(verifyMapping).performScrollTo().performClick()
            waitText("The proposed mapping matches the candidate bytes.")
            assertFalse(renamedFile.exists())
            payload.writeBytes(changed)
            rule.onNodeWithText(verifyMapping).performScrollTo().performClick()
            waitText("The file's bytes do not match the candidate piece hashes.")
            assertArrayEquals(changed, payload.readBytes())
            payload.writeBytes(bytes)
            rule.runOnIdle { assertEquals(3, opened) }
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertTrue(requireNotNull(engine.status(hash)).stopped)
            assertArrayEquals(bytes, payload.readBytes())
            assertArrayEquals(renamedDefinition, selected.readBytes())
            assertFalse(renamedFile.exists())
        } finally {
            selected.delete()
        }
    }

    @Test fun offlineBatchComparesSelectedProviderDocumentsBeforeSeparateByteCheck() {
        val payload = File(work, "batch-source.bin")
        val bytes = ByteArray(45_123).also { Random(73).nextBytes(it) }
        payload.writeBytes(bytes)
        fun definition(privateTorrent: Boolean) = TorrentBuilder().path(payload).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).setPrivate(privateTorrent).generate().entry().bencode()
        val original = definition(true)
        val candidate = definition(false)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(original, work) as LocalAddResult.AddedStopped).status.infoHash
        val root = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val docs = listOf(File(root, "batch-source.torrent"), File(root, "batch-invalid.torrent"),
            File(root, "batch-candidate.torrent"))
        val contents = listOf(original, "not metainfo".toByteArray(), candidate)
        val uris = docs.map { DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context), "root/${it.name}") }
        var opened = 0
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
                    opened++
                    dispatchResult(requestCode, uris)
                }
            }
        }
        try {
            docs.zip(contents).forEach { (file, data) -> file.writeBytes(data) }
            rule.setContent {
                ChunksTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                            .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                            LocalCrossSeedDefinitionPicker(hash) { EngineLocalDetailsPort(engine) }
                        }
                    }
                }
            }
            rule.onNodeWithText("Compare several .torrent files").performScrollTo().performClick()
            waitText("3 selected definitions compared.")
            waitText("Candidate 2: Unreadable document")
            waitText("Already the same torrent.")
            waitText("Needs verification. The definitions agree on v1 piece hashes and file paths.")
            rule.onNodeWithText("Review candidate 3").performScrollTo().performClick()
            rule.onNodeWithText("Check file against candidate piece hashes").performScrollTo().performClick()
            waitText("All candidate piece hashes matched the independently read file")
            rule.runOnIdle { assertEquals(1, opened) }
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertTrue(requireNotNull(engine.status(hash)).stopped)
            assertArrayEquals(bytes, payload.readBytes())
            docs.zip(contents).forEach { (file, data) -> assertArrayEquals(data, file.readBytes()) }
        } finally {
            docs.forEach { it.delete() }
        }
    }

    @Test fun trackerlessSharingUsesTheColdFullIdentityAndNeverThePreviousHandle() {
        val folder = File(work, "sharing").apply { check(mkdir()) }
        val file = File(folder, "track.bin").apply { writeBytes(ByteArray(73_331).also { Random(3).nextBytes(it) }) }
        for (pure in listOf(true, false)) {
            val bytes = TorrentBuilder().path(file).pieceSize(16_384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }
                .addTracker("https://tracker.example.org/SECRET733/announce", 0)
                .addUrlSeed("https://seed.example.org/SECRET733/").setPrivate(!pure)
                .generate().entry().bencode()
            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val locator = identity.legacyLocator()
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(work, "state-$pure"))
            val old = LocalTorrentEngine(config).use { engine ->
                engine.start()
                val added = engine.addStoppedChecked(bytes, folder, identity) as LocalAddResult.AddedStopped
                assertEquals(1_000_000, engine.recheckRegistration(added.status).status?.progressPpm)
                requireNotNull(engine.readVerifiedInfohashes(locator))
            }
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val current = requireNotNull(cold.readVerifiedInfohashes(locator))
                val reopened = requireNotNull(cold.exactStatus(identity))
                assertEquals(pure, cold.currentExport(reopened.magnetRow()))
                assertFalse(cold.currentExport(reopened.copy(nativeReviewToken = old.nativeRegistration).magnetRow()))
                assertNull(cold.remoteReview(reopened, true))
                val port = EngineLocalDetailsPort(cold)
                assertNull(LocalV2Share.prepare(port, old))
                val share = requireNotNull(LocalV2Share.prepare(port, current))
                assertFalse(share.bytes.toString(Charsets.ISO_8859_1).contains("SECRET733"))
                assertEquals(identity, share.preview.identity)
                if (pure) assertEquals("magnet:?xt=urn:btmh:1220${identity.v2}", share.magnet)
                else assertNull(share.magnet)
                assertTrue(requireNotNull(cold.exactStatus(identity)).stopped)
            }
        }
    }

    @Test fun independentCandidateCopyChecksBothEndsBeforeSeparateStoppedAddAndColdReadback() {
        val root = requireNotNull(LocalDownloadPlaces.appDownloads(context))
        val folder = java.nio.file.Files.createTempDirectory(root.toPath(), "candidate-test-").toFile()
        try {
            assertTrue(folder.canonicalFile == folder)
            checkIndependentCopy(folder)
        } finally {
            assertTrue("Retire only the independent copy fixture", folder.deleteRecursively())
        }
    }

    private fun checkIndependentCopy(to: File) {
        val from = File(work.canonicalFile, "source").apply { check(mkdir()) }
        val original = ByteArray(65_537).also { Random(536).nextBytes(it) }
        val file = File(from, "episode.bin").apply { writeBytes(original) }
        val out = File(to, file.name)
        val sourceBytes = TorrentBuilder().path(file).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val hash = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(sourceBytes).infoHashV1
        val definition = TorrentBuilder().path(file).pieceSize(32_768).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val candidate = SharedTorrentDocument.comparisonStream(definition.inputStream())
        val identity = candidate.preview.identity
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(work, "state"))
        val history = io.github.gamesbyian.chunks.engine.LocalFolderHistory(work)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val row = (engine.addStoppedChecked(sourceBytes, from) as LocalAddResult.AddedStopped).status
            assertEquals(1_000_000, engine.recheckRegistration(row).status?.progressPpm)
            val port = EngineLocalDetailsPort(engine)
            val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
            val ticket = requireNotNull(LocalCrossSeedComparison.compareReport(port, hash, source, candidate).verification)
            fun copy() = LocalCandidateCopy.run(engine, ticket, to, history, { false }) {}
            // A path alias never authorizes even a copy to the same physical directory.
            assertEquals("REFUSED", LocalCandidateCopy.run(engine, ticket, File(to, "."),
                history, { false }) { error("Unexpected write") }.name)
            assertFalse(out.exists())
            out.writeText("keep")
            assertEquals("REFUSED", copy().name)
            assertEquals("keep", out.readText())
            assertTrue(out.delete())
            var stop = false
            assertEquals("CLEANED", LocalCandidateCopy.run(engine, ticket, to, history, { stop }) { stop = true }.name)
            assertTrue("Cancelled after writing a buffer", stop)
            assertFalse(out.exists())
            file.writeBytes(original.reversedArray())
            assertEquals("REFUSED", copy().name)
            assertFalse(out.exists())
            file.writeBytes(original)
            val wrong = original.reversedArray()
            assertEquals("REMAINS", LocalCandidateCopy.run(engine, ticket, to, history, { false }) {
                out.writeBytes(wrong)
            }.name)
            assertArrayEquals(wrong, out.readBytes())
            assertTrue(out.delete())
            assertEquals("VERIFIED", copy().name)
            assertArrayEquals(original, out.readBytes())
            assertArrayEquals(original, file.readBytes())
            assertFalse(java.nio.file.Files.isSameFile(file.toPath(), out.toPath()))
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertTrue(history.read(source.owner()).any { it.contains(requireNotNull(identity.v2)) && it.contains("matched") })
            val seed = LocalCandidateSeed.Copy(requireNotNull(ticket.definition), ticket.candidateIdentity, to)
            assertEquals("SEEDING", kotlinx.coroutines.runBlocking { LocalCandidateSeed.run(engine, seed, true) }.name)
            val added = requireNotNull(engine.exactStatus(identity))
            assertEquals(io.github.gamesbyian.chunks.engine.LocalTransferState.SEEDING, added.state)
            assertEquals(0L, added.payloadDownloadedBytes)
            assertTrue(requireNotNull(engine.exactStatus(hash)).stopped)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setRegisteredStarted(added, false).outcome)
            assertEquals("REFUSED", copy().name)
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            val source = requireNotNull(cold.exactStatus(hash))
            val target = requireNotNull(cold.exactStatus(identity))
            assertTrue(source.stopped && target.stopped)
            assertEquals(from.path, source.savePath)
            assertEquals(to.path, target.savePath)
            assertEquals(1_000_000, cold.recheckRegistration(target).status?.progressPpm)
            assertEquals(0L, target.payloadDownloadedBytes)
            assertArrayEquals(original, file.readBytes())
            assertArrayEquals(original, out.readBytes())
        }
    }

    @Test fun renamedReorderedCandidateCopyUsesItsOwnNamesBeforeSeparateStoppedAdd() = renamedCopy(false)

    @Test fun hybridCopyChecksReorderedRootsAndBothPieceSignatures() = renamedCopy(true)

    @Test fun mappedPureV2MemberCopiesOnlyItsConfirmedBacking() = renamedCopy(false, mapped = true)
    @Test fun mappedHybridMemberCopiesOnlyItsConfirmedBacking() = renamedCopy(true, mapped = true)

    @Test fun hybridToReorderedV1UsesEntireEqualLengthMemberSignatures() =
        renamedCopy(hybrid = true, v1Candidate = true)

    @Test fun hybridToReorderedV1PreservesExplicitPaddingWithoutCopyingIt() =
        renamedCopy(hybrid = true, v1Candidate = true, padded = true)

    /** One file joined from two, with another piece length, then two files cut at another place with zero padding. */
    @Test fun joinedAndSplitCandidatesCopyOnlyAfterEveryPieceMatches() {
        val root = requireNotNull(LocalDownloadPlaces.appDownloads(context))
        val dir = File(work.canonicalFile, "season").apply { check(mkdir()) }
        val a = ByteArray(50_001).also { Random(613).nextBytes(it) }
        val b = ByteArray(70_003).also { Random(617).nextBytes(it) }
        val all = a + b
        File(dir, "a.bin").writeBytes(a)
        File(dir, "b.bin").writeBytes(b)
        fun definition(files: String, width: Int, stream: ByteArray): ByteArray {
            val pieces = stream.toList().chunked(width).map {
                java.security.MessageDigest.getInstance("SHA-1").digest(it.toByteArray())
            }.reduce(ByteArray::plus)
            return "d4:infod$files${"12:piece lengthi${width}e"}6:pieces${pieces.size}:".toByteArray() + pieces + "ee".toByteArray()
        }
        fun member(name: String, size: Int) = "d6:lengthi${size}e4:pathl${name.length}:${name}ee"
        val source = definition("5:filesl${member("a.bin", a.size)}${member("b.bin", b.size)}e4:name6:season", 16_384, all)
        val joined = definition("6:lengthi${all.size}e4:name9:whole.bin", 32_768, all)
        val pad = 32_768 - 20_000
        val split = definition("5:filesl${member("x.bin", 20_000)}d4:attr1:p6:lengthi${pad}e4:pathl4:.pad5:${pad}ee" +
            "${member("y.bin", all.size - 20_000)}e4:name3:cut", 32_768,
            all.copyOf(20_000) + ByteArray(pad) + all.copyOfRange(20_000, all.size))
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(work, "state"))
        val history = io.github.gamesbyian.chunks.engine.LocalFolderHistory(work)
        // Each copy is a registered job until the engine closes. A missing folder of any job refuses the next copy.
        val copies = mutableListOf<File>()
        try { LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = (engine.addStoppedChecked(source, work.canonicalFile) as LocalAddResult.AddedStopped).status
            assertEquals(1_000_000, engine.recheckRegistration(added).status?.progressPpm)
            val hash = added.infoHash
            val port = EngineLocalDetailsPort(engine)
            val reviewed = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
            for ((bytes, expected) in listOf(joined to mapOf("whole.bin" to all),
                split to mapOf("cut/x.bin" to all.copyOf(20_000), "cut/y.bin" to all.copyOfRange(20_000, all.size)))) {
                val to = java.nio.file.Files.createTempDirectory(root.toPath(), "recut-candidate-").toFile()
                copies += to
                val report = LocalCrossSeedComparison.compareReport(port, hash, reviewed,
                    SharedTorrentDocument.comparisonStream(bytes.inputStream()))
                assertEquals(LocalCrossSeedComparison.Result.RECUT_LAYOUT, report.result)
                val ticket = requireNotNull(report.verification)
                assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
                fun copy() = LocalCandidateCopy.run(engine, ticket, to, history, { false }) {}
                // Same size, other bytes: the proposal is refused before any write.
                File(dir, "b.bin").writeBytes(b.reversedArray())
                assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
                assertEquals("REFUSED", copy().name)
                assertTrue(requireNotNull(to.list()).isEmpty())
                File(dir, "b.bin").writeBytes(b)
                assertEquals("VERIFIED", copy().name)
                assertEquals(expected.keys, to.walk().filter { it.isFile }.map { it.relativeTo(to).path }.toSet())
                expected.forEach { (path, data) -> assertArrayEquals(data, File(to, path).readBytes()) }
                assertEquals("An existing name is never replaced", "REFUSED", copy().name)
                val second = (engine.addStoppedChecked(bytes, to) as LocalAddResult.AddedStopped).status
                assertEquals(1_000_000, engine.recheckRegistration(second).status?.progressPpm)
                assertTrue(requireNotNull(engine.status(hash)).stopped)
                assertArrayEquals(a, File(dir, "a.bin").readBytes())
                assertArrayEquals(b, File(dir, "b.bin").readBytes())
            }
        } } finally {
            copies.forEach { assertTrue("Retire only the recut copy fixture", it.deleteRecursively()) }
        }
    }

    private fun renamedCopy(hybrid: Boolean, mapped: Boolean = false, v1Candidate: Boolean = false, padded: Boolean = false) {
        val root = requireNotNull(LocalDownloadPlaces.appDownloads(context))
        val to = java.nio.file.Files.createTempDirectory(root.toPath(), "renamed-candidate-").toFile()
        try {
            assertTrue(to.canonicalFile == to)
            checkRenamedCopy(to, hybrid, mapped, v1Candidate, padded)
        } finally {
            assertTrue("Retire only the renamed copy fixture", to.deleteRecursively())
        }
    }

    private fun checkRenamedCopy(to: File, hybrid: Boolean, mapped: Boolean, v1Candidate: Boolean, padded: Boolean) {
        val dir = File(work.canonicalFile, "season").apply { check(mkdir()) }
        val a = ByteArray(if (padded) 24576 else if (v1Candidate) 32768 else 50_001).also { Random(613).nextBytes(it) }
        val b = ByteArray(if (v1Candidate) 32768 else 70_003).also { Random(617).nextBytes(it) }
        if (v1Candidate) a.copyInto(b, 0, 0, 16384)
        File(dir, "a.bin").writeBytes(a)
        File(dir, "b.bin").writeBytes(b)
        val other = File(work.canonicalFile, "renamed").apply { check(mkdir()) }
        File(other, "first.bin").writeBytes(b)
        File(other, "nested").mkdir()
        File(other, "nested/last.bin").writeBytes(a)
        fun definition(place: File, width: Int) = TorrentBuilder().path(place).pieceSize(width)
            .apply { if (!hybrid) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
        val metadata = definition(dir, 16_384)
        val sourceIdentity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(metadata).identity
        val candidateBytes = if (!v1Candidate) definition(other, 32_768) else {
            val rows = "d6:lengthi32768e4:pathl9:first.binee" +
                "d6:lengthi${a.size}e4:pathl6:nested8:last.binee" +
                (if (padded) "d4:attr1:p6:lengthi8192e4:pathl4:.pad4:8192ee" else "")
            fun signatures(data: ByteArray) = java.security.MessageDigest.getInstance("SHA-1").run {
                digest(data.copyOfRange(0, 16384)) + digest(data.copyOfRange(16384, 32768))
            }
            ("d4:infod5:filesl" + rows + "e4:name7:renamed12:piece lengthi16384e6:pieces80:").toByteArray() +
                signatures(b) + signatures(a.copyOf(32768)) + "ee".toByteArray()
        }
        val candidate = SharedTorrentDocument.comparisonStream(candidateBytes.inputStream())
        val identity = candidate.preview.identity
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(work, "state"), fileRenameRoots = { listOf(work.canonicalFile) })
        val history = io.github.gamesbyian.chunks.engine.LocalFolderHistory(work)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = (engine.addStoppedChecked(metadata, work.canonicalFile, sourceIdentity) as LocalAddResult.AddedStopped).status
            assertEquals(1_000_000, engine.recheckRegistration(added).status?.progressPpm)
            val hash = added.infoHash
            val port = EngineLocalDetailsPort(engine)
            val backing = File(dir, if (mapped) "original-a.bin" else "a.bin")
            if (mapped) {
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                val deadline = System.nanoTime() + 30_000_000_000L
                while (engine.status(hash)?.state != io.github.gamesbyian.chunks.engine.LocalTransferState.SEEDING) {
                    check(System.nanoTime() < deadline)
                    Thread.sleep(60)
                }
                assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(hash).outcome)
                val row = requireNotNull(engine.status(hash))
                val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(sourceIdentity, row.nativeReviewToken, row.savePath)
                val selected = requireNotNull(engine.files(hash)).single { it.path == "season/a.bin" }
                val reviewed = requireNotNull(io.github.gamesbyian.chunks.engine.LocalRenameSource.capture(owner, selected))
                val result = engine.renameFile(reviewed, backing.name)
                assertTrue("$result", result is io.github.gamesbyian.chunks.engine.LocalFileRelink.Relinked && result.verified)
                File(dir, "a.bin").writeText("unrelated occupant")
            }
            val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
            val report = LocalCrossSeedComparison.compareReport(port, hash, source, candidate)
            val ticket = requireNotNull(report.verification) { report.result.name }
            assertEquals(hybrid, identity.v1 != null)
            if (v1Candidate) {
                assertEquals(LocalCrossSeedComparison.Result.REARRANGED_LAYOUT, report.result)
                assertNull(identity.v2)
                if (padded) assertEquals(listOf(1, 0, null), ticket.candidateSourceOrdinals)
                val duplicate = candidateBytes.copyOf()
                candidateBytes.copyInto(duplicate, duplicate.size - 42, duplicate.size - 82, duplicate.size - 42)
                val ambiguous = SharedTorrentDocument.comparisonStream(duplicate.inputStream())
                assertNull(LocalCrossSeedComparison.compareReport(port, hash, source, ambiguous).verification)
            }
            assertEquals(hybrid, sourceIdentity.v1 != null)
            assertTrue(ticket.mappingRequired)
            assertEquals(listOf(1, 0), ticket.candidateSourceOrdinals.filterNotNull())
            assertTrue(LocalCandidateCopy.supported(ticket))
            assertEquals(mapOf("season/a.bin" to "renamed/nested/last.bin", "season/b.bin" to "renamed/first.bin"),
                LocalCandidateCopy.renamed(ticket))
            fun copy() = LocalCandidateCopy.run(engine, ticket, to, history, { false }) {}
            if (mapped) {
                val held = File(dir, "held")
                assertTrue(backing.renameTo(held))
                backing.writeBytes(a)
                assertEquals("REFUSED", copy().name)
                assertTrue(requireNotNull(to.list()).isEmpty())
                assertTrue(backing.delete())
                assertTrue(held.renameTo(backing))
            }
            // An existing name the candidate uses is never replaced, and nothing else is written.
            val blocker = File(to, "renamed").apply { check(mkdir()) }
            File(blocker, "first.bin").writeText("keep")
            assertEquals("REFUSED", copy().name)
            assertEquals("keep", File(blocker, "first.bin").readText())
            assertFalse(File(blocker, "nested").exists())
            assertTrue(blocker.deleteRecursively())
            // Changed source bytes are refused before any write.
            File(dir, "b.bin").writeBytes(b.reversedArray())
            assertEquals("REFUSED", copy().name)
            assertFalse(File(to, "renamed").exists())
            File(dir, "b.bin").writeBytes(b)
            assertEquals("VERIFIED", copy().name)
            if (padded) assertFalse(File(to, "renamed/.pad").exists())
            assertArrayEquals(b, File(to, "renamed/first.bin").readBytes())
            assertArrayEquals(a, File(to, "renamed/nested/last.bin").readBytes())
            assertFalse(File(to, "season").exists())
            assertArrayEquals(a, backing.readBytes())
            if (mapped) assertEquals("unrelated occupant", File(dir, "a.bin").readText())
            assertArrayEquals(b, File(dir, "b.bin").readBytes())
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            val registration = if (v1Candidate) engine.addStoppedChecked(candidateBytes, to)
                else engine.addStoppedChecked(candidateBytes, to, identity)
            val second = (registration as LocalAddResult.AddedStopped).status
            assertEquals(1_000_000, engine.recheckRegistration(second).status?.progressPpm)
            assertEquals(0L, second.payloadDownloadedBytes)
            assertTrue(requireNotNull(engine.exactStatus(sourceIdentity)).stopped)
            assertEquals(work.canonicalFile.path, requireNotNull(engine.exactStatus(sourceIdentity)).savePath)
        }
    }

    @Test fun stoppedPureV2ReordersRenamedMembersByRootAndChecksTheirActualBytes() {
        val dir = File(work, "season").apply { check(mkdir()) }
        val a = File(dir, "a.bin").apply { writeBytes(ByteArray(50_001).also { Random(351).nextBytes(it) }) }
        val b = File(dir, "b.bin").apply { writeBytes(ByteArray(50_001).also { Random(491).nextBytes(it) }) }
        val other = File(work, "candidate").apply { check(mkdir()) }
        File(other, "first.bin").writeBytes(b.readBytes())
        File(other, "last.bin").writeBytes(a.readBytes())
        fun definition(place: File, width: Int) = TorrentBuilder().path(place).pieceSize(width)
            .flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
        val metadata = definition(dir, 16_384)
        val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(metadata).identity
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = File(work, "state"))).also { it.start(); engines += it }
        val added = engine.addStoppedChecked(metadata, work, identity) as LocalAddResult.AddedStopped
        val hash = added.status.infoHash
        val port = EngineLocalDetailsPort(engine)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        val candidate = SharedTorrentDocument.comparisonStream(definition(other, 32_768).inputStream())
        val report = LocalCrossSeedComparison.compareReport(port, hash, source, candidate)
        val ticket = requireNotNull(report.verification) { report.result.name }
        assertTrue(ticket.mappingRequired)
        assertEquals(listOf(1, 0), ticket.candidateSourceOrdinals)
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        val changed = a.readBytes().apply { this[lastIndex] = last().inc() }
        a.writeBytes(changed)
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        assertArrayEquals(changed, a.readBytes())
        assertEquals(listOf(hash), engine.completeIdentityInventory())
        assertTrue(requireNotNull(engine.exactStatus(identity)).stopped)
    }

    @Test fun stoppedV1FilesMustAlsoMatchTheHybridCandidatesMerkleTree() {
        val original = ByteArray(50_001).also { Random(571).nextBytes(it) }
        val file = File(work, "candidate-proof.bin").apply { writeBytes(original) }
        val sourceBytes = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val candidate = TorrentBuilder().path(file).pieceSize(32768).generate().entry().bencode()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(sourceBytes, work) as LocalAddResult.AddedStopped).status.infoHash
        val port = EngineLocalDetailsPort(engine)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        val report = LocalCrossSeedComparison.compareReport(port, hash, source,
            SharedTorrentDocument.readStream(candidate.inputStream()))
        assertEquals(LocalCrossSeedComparison.Result.DIFFERENT_PIECE_LENGTH, report.result)
        val ticket = requireNotNull(report.verification)
        assertTrue(ticket.candidateV2 != null)
        assertEquals(LocalCrossSeedComparison.Verification.CANCELLED,
            LocalCrossSeedComparison.verify(port, hash, ticket) { true })
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        val changed = original.copyOf().apply { this[lastIndex] = last().inc() }
        file.writeBytes(changed)
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        assertArrayEquals(changed, file.readBytes())
        assertEquals(listOf(hash), engine.completeIdentityInventory())
        assertTrue(requireNotNull(engine.status(hash)).stopped)
    }

    @Test fun verifiesUnpaddedMultifilePiecesAcrossFileBoundariesWithoutWriting() {
        // Deliberately encode an unpadded v1 layout instead of relying on a
        // native builder's alignment policy. The first piece spans a and b.
        val root = File(work, "cross-seed-multi").apply { mkdirs() }
        val a = ByteArray(9_001).also { Random(61).nextBytes(it) }
        val b = ByteArray(20_123).also { Random(62).nextBytes(it) }
        val first = File(root, "a.bin").apply { writeBytes(a) }
        val empty = File(root, "empty.bin").apply { writeBytes(byteArrayOf()) }
        val second = File(root, "z.bin").apply { writeBytes(b) }
        val bytes = a + b
        fun definition(privateTorrent: Boolean): ByteArray {
            val pieces = bytes.asList().chunked(16 * 1024).flatMap { chunk ->
                java.security.MessageDigest.getInstance("SHA-1").digest(chunk.toByteArray()).asList()
            }.toByteArray()
            val rows = listOf(first, empty, second).joinToString("") {
                "d6:lengthi${it.length()}e4:pathl${it.name.length}:${it.name}ee"
            }
            val prefix = "d4:infod5:filesl" + rows + "e4:name${root.name.length}:${root.name}" +
                "12:piece lengthi16384e6:pieces${pieces.size}:"
            return prefix.toByteArray() + pieces + (if (privateTorrent) "7:privatei1eee" else "ee").toByteArray()
        }
        val original = definition(true)
        val candidate = definition(false)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(original, work) as LocalAddResult.AddedStopped).status.infoHash
        val port = EngineLocalDetailsPort(engine)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        val report = LocalCrossSeedComparison.compareReport(port, hash, source,
            SharedTorrentDocument.readStream(candidate.inputStream()))
        assertEquals(LocalCrossSeedComparison.Result.MATCHING_LAYOUT, report.result)
        val ticket = requireNotNull(report.verification)
        assertEquals(3, ticket.members.size)
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        val changed = b.copyOf().also { it[0] = it[0].inc() }
        second.writeBytes(changed)
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        assertArrayEquals(changed, second.readBytes())
        second.delete()
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE, LocalCrossSeedComparison.verify(port, hash, ticket))
        second.writeBytes(b)
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        assertEquals(listOf(hash), engine.completeIdentityInventory())
        assertTrue(requireNotNull(engine.status(hash)).stopped)
        assertArrayEquals(a, first.readBytes())
        assertArrayEquals(b, second.readBytes())
        assertTrue(empty.isFile && empty.length() == 0L)
    }


    @Test fun verifiesDeclaredPaddingWithoutCreatingOrReadingPaddingFiles() {
        val root = File(work, "cross-seed-padded").apply { mkdirs() }
        val a = ByteArray(9_001).also { Random(63).nextBytes(it) }
        val b = ByteArray(20_123).also { Random(64).nextBytes(it) }
        val first = File(root, "a.bin").apply { writeBytes(a) }
        val second = File(root, "z.bin").apply { writeBytes(b) }
        val paddingLength = 7_383
        val padFile = File(root, ".pad/$paddingLength")
        fun definition(privateTorrent: Boolean, nonzeroPadding: Boolean = false): ByteArray {
            val padding = ByteArray(paddingLength)
            if (nonzeroPadding) padding[1] = 1
            val pieces = (a + padding + b).asList().chunked(16 * 1024).flatMap { chunk ->
                java.security.MessageDigest.getInstance("SHA-1").digest(chunk.toByteArray()).asList()
            }.toByteArray()
            val rows = "d6:lengthi${a.size}e4:pathl5:a.binee" +
                "d4:attr1:p6:lengthi${paddingLength}e4:pathl4:.pad${paddingLength.toString().length}:$paddingLength" +
                "ee" + "d6:lengthi${b.size}e4:pathl5:z.binee"
            val prefix = "d4:infod5:filesl" + rows + "e4:name${root.name.length}:${root.name}" +
                "12:piece lengthi16384e6:pieces${pieces.size}:"
            return prefix.toByteArray() + pieces + (if (privateTorrent) "7:privatei1eee" else "ee").toByteArray()
        }
        val original = definition(true)
        val candidate = definition(false)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(original, work) as LocalAddResult.AddedStopped).status.infoHash
        val port = EngineLocalDetailsPort(engine)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        fun report(bytes: ByteArray) = LocalCrossSeedComparison.compareReport(port, hash, source,
            SharedTorrentDocument.readStream(bytes.inputStream()))
        val matching = report(candidate)
        assertEquals(LocalCrossSeedComparison.Result.MATCHING_LAYOUT, matching.result)
        val ticket = requireNotNull(matching.verification)
        assertEquals(listOf(false, true, false), ticket.members.map { it.padding })
        assertEquals(listOf(0, 2), requireNotNull(port.files(hash)).map { it.index })
        assertFalse(padFile.exists())
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        assertFalse(padFile.exists())
        // A contradictory same-geometry definition is refused before reading.
        assertEquals(LocalCrossSeedComparison.Result.DIFFERENT_PAYLOAD, report(definition(false, true)).result)
        assertNull(report(definition(false, true)).verification)

        // Different declared root, reversed physical order, no candidate
        // padding and different piece geometry. Only the original bytes exist.
        val reorderedBytes = b + a
        val reorderedPieces = reorderedBytes.asList().chunked(32 * 1024).flatMap { chunk ->
            java.security.MessageDigest.getInstance("SHA-1").digest(chunk.toByteArray()).asList()
        }.toByteArray()
        val alternateRoot = "candidate-other-root"
        val reorderedRows = "d6:lengthi${b.size}e4:pathl5:z.binee" +
            "d6:lengthi${a.size}e4:pathl5:a.binee"
        val reorderedPrefix = "d4:infod5:filesl" + reorderedRows + "e4:name${alternateRoot.length}:$alternateRoot" +
            "12:piece lengthi32768e6:pieces${reorderedPieces.size}:"
        val reordered = report(reorderedPrefix.toByteArray() + reorderedPieces + "ee".toByteArray())
        assertEquals(LocalCrossSeedComparison.Result.REARRANGED_LAYOUT, reordered.result)
        val reorderedTicket = requireNotNull(reordered.verification)
        assertTrue(reorderedTicket.mappingRequired)
        assertEquals(listOf(1, 0), reorderedTicket.candidateSourceOrdinals)
        assertEquals(reorderedBytes.size.toLong(), reorderedTicket.length)
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, reorderedTicket))
        assertFalse(File(work, alternateRoot).exists())

        val changed = b.copyOf().also { it[0] = it[0].inc() }
        second.writeBytes(changed)
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, reorderedTicket))
        assertArrayEquals(changed, second.readBytes())
        second.writeBytes(b)
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, reorderedTicket))
        assertFalse(File(work, alternateRoot).exists())
        assertEquals(listOf(hash), engine.completeIdentityInventory())
        assertTrue(requireNotNull(engine.status(hash)).stopped)
        assertArrayEquals(a, first.readBytes())
        assertArrayEquals(b, second.readBytes())
        assertFalse(padFile.exists())
    }

}
