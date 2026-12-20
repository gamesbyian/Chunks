package io.github.gamesbyian.chunks

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * TRANSFER-FILE-RECOVERY per-file reattachment on Android: a file of a stopped Local job is
 * renamed in its own folder; the canonical renamed-file check selects it through a real
 * DocumentsProvider, the explicit confirmation reattaches it in place, the native recheck
 * verifies it, and the SQLite-backed engine restores the exact layout after a cold reopen.
 */
@RunWith(AndroidJUnit4::class)
class InstalledLocalFileReattachTest {
    @get:Rule val rule = createComposeRule()

    @Test fun confirmedReattachmentVerifiesInPlaceAndSurvivesAColdEngineReopen() = exercise(v2Only = false)
    @Test fun pureV2ReattachmentRequiresMerkleProofAndColdReadback() = exercise(v2Only = true)
    @Test fun hybridReattachmentRequiresBothHashesAndColdReadback() = exercise(null)

    @Test fun hybridBatchRefusesOneChangedGrantAndCommitsBothMappingsTogether() = batch(false)
    @Test fun v1SharedBoundaryReattachesBothEqualLengthFilesInReversePickerOrder() = batch(true)

    @Test fun renamedFolderVerifiesSharedV1PiecesAndRestoresAllTwelveFilesCold() = folderRecovery(1)
    @Test fun renamedFolderChecksEveryPureV2FileAndRefusesAChangedLastMember() = folderRecovery(2)
    @Test fun renamedFolderVerifiesBothHybridDigestFamiliesBeforeOneCommit() = folderRecovery(3)

    private fun folderRecovery(kind: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val place = Files.createTempDirectory(context.filesDir.toPath(), "folder-review").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "folder-state").toFile()
        val original = File(place, "series").apply { check(mkdir()) }
        val renamed = File(place, "renamed")
        val bytes = List(12) { Random(140 + it).nextBytes(5001 + it) }
        bytes.forEachIndexed { index, data -> File(original, "$index.bin").writeBytes(data) }
        val definition = TorrentBuilder().path(original).pieceSize(16384).apply {
            if (kind == 1) flags(TorrentBuilder.V1_ONLY)
            if (kind == 2) flags(TorrentBuilder.V2_ONLY)
        }.generate().entry().bencode()
        val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(definition).identity
        val hash = identity.legacyLocator()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state,
            fileRenameRoots = { LocalDownloadPlaces.fileRenameRoots(context) })
        val device = LocalTorrentEngine(config)
        val readback = LocalFixtureReadback(rule)
        var failure: Throwable? = null
        try {
            device.start()
            val added = if (kind == 1) device.addStoppedChecked(definition, place)
                else device.addStoppedChecked(definition, place, identity)
            assertTrue(added is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                check(System.nanoTime() < deadline)
                Thread.sleep(60)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
            val row = requireNotNull(device.status(hash))
            val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(identity, row.nativeReviewToken, row.savePath)
            val port = EngineLocalDetailsPort(device)
            assertTrue(original.renameTo(renamed))
            val bystander = File(renamed, "extra").apply { writeText("untouched") }
            fun checkName(name: String) = LocalFolderReattachment.check(port, owner, name) { false }
            assertTrue(checkName("../renamed") == null)
            assertTrue(LocalFolderReattachment.check(port, owner.copy(token = "old"), renamed.name) { false } == null)
            assertTrue(port.fileRenamePlaceProblem(owner.place) == null)
            assertEquals(owner, LocalCrossSeedComparison.capture(port, hash)?.owner())
            assertTrue(port.status(hash)?.stopped == true)
            val saved = requireNotNull(port.comparisonMetainfo(hash))
            val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(saved)
            assertEquals(identity, preview.identity)
            val roster = requireNotNull(port.files(hash))
            assertEquals(12, roster.size)
            assertTrue(roster.all { it.wanted && it.registration == owner && it.path.startsWith("series/") })
            assertEquals(roster, port.declaredRelinkRoster(owner, roster))
            val root = requireNotNull(LocalReattachmentBackingProof.Place.observe(place))
            assertTrue(root.current())
            assertTrue(io.github.gamesbyian.chunks.engine.LocalExclusiveRename.absent(original.toPath()))
            val replacement = requireNotNull(LocalReattachmentBackingProof.Place.observe(renamed))
            assertTrue(replacement.current())
            for (item in roster) {
                val path = "renamed/${item.path.substringAfter('/')}"
                val pin = LocalPinnedReadIdentity.from(android.system.Os.lstat(File(root.root, path).path))
                assertEquals(item.sizeBytes, pin.size)
                assertTrue(LocalReattachmentBackingProof.stillCurrent(root, path, pin))
            }
            val stale = requireNotNull(checkName(renamed.name))
            assertTrue(LocalFolderReattachment.apply(port, stale) { true } is LocalFileReattachment.Outcome.Refused)
            val last = File(renamed, "11.bin")
            last.writeBytes(ByteArray(bytes.last().size))
            assertTrue(checkName(renamed.name) == null)
            assertTrue(LocalFolderReattachment.apply(port, stale) { false } is LocalFileReattachment.Outcome.Refused)
            last.writeBytes(bytes.last())
            assertTrue(original.mkdir())
            assertTrue(checkName(renamed.name) == null)
            assertTrue(original.delete())
            assertEquals(row.nativeReviewToken, device.status(hash)?.nativeReviewToken)
            readback.accept(device, hash)
            val access = DetailCopyOwner(Any()) { true }
            rule.setContent { ChunksTheme { Column { LocalFolderReattachmentPanel(owner, access) { port } } } }
            rule.onNodeWithText("Check a renamed folder…").performClick()
            rule.onNodeWithTag("local.folderMatch").performTextReplacement(renamed.name)
            rule.onNodeWithText("Read and check folder").performClick()
            val use = "Use verified folder and recheck"
            rule.waitUntil(20_000) { rule.onAllNodesWithText(use).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(row.nativeReviewToken, device.status(hash)?.nativeReviewToken)
            readback.expectAfterDispatch(device, hash)
            rule.onNodeWithText(use).performClick()
            rule.waitUntil(120_000) {
                rule.onAllNodesWithText("All 12 mapped files verified", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            readback.accept(device, hash)
            device.close()
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val restored = requireNotNull(cold.status(hash))
                assertTrue(restored.stopped)
                assertEquals(identity, cold.readVerifiedInfohashes(hash)?.identity)
                assertEquals(1_000_000, cold.recheckRegistration(restored).status?.progressPpm)
                assertEquals(bytes.indices.map { "renamed/$it.bin" }.sorted(), cold.files(hash)?.map { it.path }?.sorted())
                bytes.forEachIndexed { index, data -> assertArrayEquals(data, File(renamed, "$index.bin").readBytes()) }
                assertFalse(original.exists())
                assertEquals("untouched", bystander.readText())
            }
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            readback.tearDown(failure, { device.close() }, { assertTrue(place.deleteRecursively()) },
                { assertTrue(state.deleteRecursively()) })
        }
    }

    private fun batch(v1: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val place = Files.createTempDirectory(base.toPath(), "reattach-group").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "group-state").toFile()
        val folder = File(place, "series").apply { check(mkdir()) }
        val payloads = List(2) { Random(74 + it).nextBytes(49153) }
        val old = payloads.mapIndexed { i, bytes -> File(folder, "$i.bin").apply { writeBytes(bytes) } }
        val next = old.indices.map { File(folder, "episode-$it.bin") }
        val definition = TorrentBuilder().path(folder).pieceSize(16384)
            .apply { if (v1) flags(TorrentBuilder.V1_ONLY) }.generate().entry().bencode()
        val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(definition).identity
        val hash = identity.legacyLocator()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        val readback = LocalFixtureReadback(rule)
        val request = AtomicInteger(-1)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) { request.set(requestCode) }
        }
        val activity = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val grants = next.reversed().map { DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
            "root/${it.relativeTo(base).invariantSeparatorsPath}") }
        fun verify(engine: LocalTorrentEngine) {
            val row = requireNotNull(if (v1) engine.exactStatus(hash) else engine.exactStatus(identity))
            assertTrue(row.stopped)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            assertEquals(1_000_000, engine.status(hash)?.progressPpm)
            assertEquals(next.map { "series/${it.name}" }.sorted(), engine.files(hash)?.map { it.path }?.sorted())
            old.forEachIndexed { i, file ->
                assertEquals("bystander-$i", file.readText())
                assertArrayEquals(payloads[i], next[i].readBytes())
            }
        }
        val device = LocalTorrentEngine(config)
        var failure: Throwable? = null
        try {
            device.start()
            val added = if (v1) device.addStoppedChecked(definition, place)
                else device.addStoppedChecked(definition, place, identity)
            assertTrue(added is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                check(System.nanoTime() < deadline)
                Thread.sleep(60)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
            old.forEachIndexed { i, file ->
                assertTrue(file.renameTo(next[i]))
                file.writeText("bystander-$i")
            }
            val row = requireNotNull(device.status(hash))
            val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(identity, row.nativeReviewToken, row.savePath)
            val port = EngineLocalDetailsPort(device)
            val stale = requireNotNull(LocalSelectedFileSearch.check(context.contentResolver, grants, owner, { port }) { false }?.together)
            if (v1) {
                assertTrue(stale.all { it.review.window.siblings.size == 1 })
                assertFalse(LocalFileReattachment.coversSiblings(stale.take(1)))
            }
            next.first().writeBytes(ByteArray(payloads.first().size))
            assertTrue(LocalFileReattachment.reattachAll(context.contentResolver, stale, { port }) is LocalFileReattachment.Outcome.Refused)
            assertEquals(row.nativeReviewToken, device.status(hash)?.nativeReviewToken)
            assertEquals(old.map { "series/${it.name}" }.sorted(), device.files(hash)?.map { it.path }?.sorted())
            next.first().writeBytes(payloads.first())
            rule.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides activity) {
                    ChunksTheme { Column {
                        LocalRenamedFileReview(hash, DetailCopyOwner(owner) { true }, owner = owner, engine = { port })
                    } }
                }
            }
            rule.onNodeWithText("Find matches in selected files…").performClick()
            rule.waitUntil(20_000) { request.get() != -1 }
            rule.runOnIdle {
                val data = Intent().apply {
                    clipData = android.content.ClipData.newRawUri("one", grants.first()).apply {
                        addItem(android.content.ClipData.Item(grants.last()))
                    }
                }
                registry.dispatchResult(request.getAndSet(-1), Activity.RESULT_OK, data)
            }
            val label = "Review 2 matches together"
            rule.waitUntil(30_000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText(label).performClick()
            next.forEach { rule.onNodeWithText("Use · series/${it.name}", substring = true).assertExists() }
            readback.expectAfterDispatch(device, hash)
            rule.onNodeWithText("Use these files").performClick()
            fun outcome() = rule.onAllNodesWithTag(RENAMED_FILE_MESSAGE_TAG).fetchSemanticsNodes()
                .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("")
                ?.takeUnless { it.startsWith("Reattaching") }
            rule.waitUntil(150_000) { outcome() != null }
            val terminal = requireNotNull(outcome())
            assertTrue(terminal, terminal.contains("All 2 mapped files verified"))
            readback.accept(device, hash)
            verify(device)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            readback.tearDown(failure, { device.close() })
        }
        try {
            LocalTorrentEngine(config).use { cold -> cold.start(); verify(cold) }
        } finally {
            assertTrue(place.deleteRecursively())
            assertTrue(state.deleteRecursively())
        }
    }

    private fun exercise(v2Only: Boolean?) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val place = Files.createTempDirectory(base.toPath(), "reattach-place-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "reattach-state-").toFile()
        val bytes = Random(77).nextBytes(150_001)
        val declared = File(place, "Show.S01E02.720p.x264-GRP.mkv").apply { writeBytes(bytes) }
        val renamed = File(place, "Show - S01E02.720p.x264-GRP.mkv")
        val definition = TorrentBuilder().path(declared).pieceSize(16 * 1024)
            .apply { if (v2Only != null) flags(if (v2Only) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY) }.generate().entry().bencode()
        val identity = if (v2Only == false) null
            else io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(definition).identity
        val request = AtomicInteger(-1)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) { request.set(requestCode) }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        fun uri(file: File): Uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
            "root/${file.relativeTo(base).invariantSeparatorsPath}")
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = state)).also { it.start() }
        var first: LocalTorrentEngine? = engine()
        var second: LocalTorrentEngine? = null
        val readback = LocalFixtureReadback(rule)
        var primaryFailure: Throwable? = null
        try {
            val device = requireNotNull(first)
            val added = if (identity == null) device.addStoppedChecked(definition, place)
                else device.addStoppedChecked(definition, place, identity)
            val hash = (added as LocalAddResult.AddedStopped).status.infoHash
            // The recovery case: a job that has checked and seeded its files, then is stopped
            // and has one renamed outside Chunks. A never-started Add still owns its first check.
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            val seeded = System.currentTimeMillis() + 30_000
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                assertTrue("seeding before the rename", System.currentTimeMillis() < seeded)
                Thread.sleep(100)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
            assertTrue(declared.renameTo(renamed))
            val canary = ByteArray(bytes.size) { 0x33 }
            declared.writeBytes(canary)
            val registration = requireNotNull(device.status(hash))
            val reviewed = io.github.gamesbyian.chunks.engine.LocalFolderOwner(
                identity ?: io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null),
                registration.nativeReviewToken, registration.savePath)
            if (identity != null) {
                val port = EngineLocalDetailsPort(device)
                val check = requireNotNull(LocalRenamedFileCheck.capture(port, hash, owner = reviewed)).single()
                assertEquals(LocalRenamedFileCheck.Result.MISMATCH,
                    LocalRenamedFileCheck.check(context.contentResolver, uri(declared), check, { port }))
                val unrelated = LocalPinnedReadIdentity.from(android.system.Os.lstat(declared.path))
                assertEquals(LocalRenamedFileCheck.Result.CHANGED, LocalRenamedFileCheck.check(
                    context.contentResolver, uri(renamed), check, { port }, expected = unrelated))
                assertArrayEquals(canary, declared.readBytes())
            }
            val before = EngineLocalDetailsPort(device)
            val saved = requireNotNull(LocalRenamedFileCheck.capture(before, hash, owner = reviewed)).single()
            var offer: LocalFileReattachment.Offer? = null
            val selected = uri(renamed)
            assertEquals(LocalRenamedFileCheck.Result.MATCH, LocalRenamedFileCheck.check(
                context.contentResolver, selected, saved, { before }, matched = { fd, pins ->
                    offer = LocalFileReattachment.offer(saved, listOf(selected), before, fd, pins) { false }
                }))
            assertEquals(renamed.name, requireNotNull(offer).relative)
            val previous = File(place, "previous.bin")
            assertTrue(renamed.renameTo(previous))
            previous.copyTo(renamed)
            val blocked = LocalFileReattachment.reattach(context.contentResolver, requireNotNull(offer), { before })
            assertTrue(blocked is LocalFileReattachment.Outcome.Refused)
            assertEquals(reviewed.token, device.status(hash)?.nativeReviewToken)
            assertEquals(listOf(declared.name), device.files(hash)?.map { it.path })
            assertArrayEquals(bytes, previous.readBytes())
            assertArrayEquals(canary, declared.readBytes())
            val activeOwner = androidx.compose.runtime.mutableStateOf(reviewed)
            rule.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    androidx.compose.runtime.key(activeOwner.value) {
                        ChunksTheme { Column {
                            LocalRenamedFileReview(hash, DetailCopyOwner(activeOwner.value) { true },
                                owner = activeOwner.value, engine = { EngineLocalDetailsPort(device) })
                        } }
                    }
                }
            }
            fun pick(chosen: File, batch: Boolean = false) {
                val button = if (batch) "Find matches in selected files…" else "Check a renamed file…"
                rule.onNodeWithText(button).performClick()
                rule.waitUntil(20_000) { request.get() != -1 }
                rule.runOnIdle {
                    val data = if (batch) Intent().apply {
                        clipData = android.content.ClipData.newRawUri("one", uri(previous)).apply {
                            addItem(android.content.ClipData.Item(uri(declared)))
                            addItem(android.content.ClipData.Item(uri(chosen)))
                        }
                    } else Intent().setData(uri(chosen))
                    registry.dispatchResult(request.getAndSet(-1), Activity.RESULT_OK, data)
                }
                if (batch) {
                    val label = "Review ${declared.name} → ${chosen.name}"
                    rule.waitUntil(30_000) {
                        rule.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
                    }
                    rule.onNodeWithText("Matches in this folder · 2", substring = true).assertExists()
                    assertTrue(rule.onAllNodesWithText("Review 2 matches together").fetchSemanticsNodes().isEmpty())
                    rule.onNodeWithText("Review ${declared.name} → ${previous.name}", substring = true).assertExists()
                    assertEquals(reviewed.token, device.status(hash)?.nativeReviewToken)
                    rule.onNodeWithText(label, substring = true).performClick()
                } else {
                    rule.waitUntil(30_000) {
                        rule.onAllNodesWithText("Use this file for the transfer…").fetchSemanticsNodes().isNotEmpty()
                    }
                    rule.onNodeWithText("Use this file for the transfer…").performClick()
                }
                rule.onNodeWithText("Use · ${chosen.name}", substring = true).assertExists()
                readback.expectAfterDispatch(device, hash)
                rule.onNodeWithText("Use this file").performClick()
                // Wait for the terminal outcome (the engine's own check is bounded at 120 s) and
                // report whatever it says, so a refusal or an unverified result is diagnosable.
                fun outcome(): String? = rule.onAllNodesWithTag(RENAMED_FILE_MESSAGE_TAG).fetchSemanticsNodes()
                    .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("")
                    ?.takeUnless { it.startsWith("Reattaching") }
                rule.waitUntil(150_000) { outcome() != null }
                val terminal = requireNotNull(outcome())
                assertTrue("reattachment outcome: $terminal", terminal.startsWith("Reattached. ") &&
                    terminal.contains("every piece of it verified"))
                assertEquals(listOf(chosen.name), device.files(hash)?.map { it.path })
                assertEquals(1_000_000, device.status(hash)?.progressPpm)
                assertTrue(device.status(hash)!!.stopped)
                assertArrayEquals(canary, declared.readBytes())
                assertArrayEquals(bytes, chosen.readBytes())
                // As the screen's observation pump does after a settled change: a fresh list read
                // releases the process-wide fence, which this bare composable has no pump for.
                val fence = LocalMutationFence.revision
                assertTrue(fence.blocksMutations())
                readback.accept(device, hash)
                assertFalse(fence.blocksMutations())

            }
            val grants = listOf(uri(renamed), uri(previous))
            assertEquals(null, LocalSelectedFileSearch.check(context.contentResolver, grants, reviewed,
                { before }) { true })
            assertEquals(null, LocalSelectedFileSearch.check(context.contentResolver, grants + uri(renamed),
                reviewed, { before }) { false })
            pick(renamed, batch = true)
            val next = requireNotNull(device.status(hash))
            assertTrue(next.nativeReviewToken != reviewed.token)
            val replacement = File(place, if (identity == null) "Pilot.mkv" else "Pilot.bin").apply { writeBytes(bytes) }
            rule.runOnIdle { activeOwner.value = reviewed.copy(token = next.nativeReviewToken) }
            pick(replacement)
            assertArrayEquals(bytes, renamed.readBytes())

            device.close()
            first = null
            val reopened = engine().also { second = it }
            assertTrue(reopened.restoreProblems.toString(), reopened.restoreProblems.isEmpty())
            if (identity != null) assertEquals(identity, reopened.exactStatus(identity)?.verifiedV2Identity)
            assertEquals(listOf(replacement.name), reopened.files(hash)?.map { it.path })
            val returned = File(place, "temporarily-offline.bin")
            val observed = io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromLocal(
                io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, requireNotNull(reopened.status(hash)))
            assertTrue(replacement.renameTo(returned))
            returned.copyTo(replacement)
            assertEquals(LocalCommandOutcome.REFUSED, reopened.recheckDetail(observed).outcome)
            assertEquals(false, reopened.pendingReattachment(hash)?.canRestore)
            assertEquals(LocalCommandOutcome.REFUSED, reopened.resume(hash).outcome)
            assertArrayEquals(bytes, returned.readBytes())
            assertTrue(replacement.delete())
            assertTrue(returned.renameTo(replacement))
            assertEquals(LocalCommandOutcome.REFUSED,
                reopened.recheckDetail(observed.copy(localRegistration = next.nativeReviewToken)).outcome)
            assertEquals(LocalCommandOutcome.REFUSED, reopened.recheckStopped(hash).outcome)
            val checked = reopened.recheckDetail(observed)
            assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
            assertEquals(1_000_000, checked.status?.progressPpm)
            assertEquals(null, reopened.pendingReattachment(hash))
            assertEquals(LocalCommandOutcome.VERIFIED, reopened.resume(hash).outcome)
            val end = System.currentTimeMillis() + 30_000
            while (reopened.status(hash)?.state != LocalTransferState.SEEDING) {
                assertTrue("seeding after reopen", System.currentTimeMillis() < end)
                Thread.sleep(100)
            }
            assertArrayEquals(canary, declared.readBytes())
            assertArrayEquals(bytes, renamed.readBytes())
            if (identity != null) {
                val seededRow = requireNotNull(reopened.exactStatus(identity))
                // Remote inventory still refuses a mapped filename.
                assertEquals(null, LocalLibraryCopySource.of(reopened, seededRow))
                val result = LocalSingleLibraryMediaStoreCopy.copyNew(context, reopened, hash, seededRow.nativeReviewToken)
                val uri = requireNotNull(result.publishedUri) { result.message }
                try {
                    assertEquals(LocalSingleLibraryMediaStoreCopy.State.COPIED, result.state)
                    assertArrayEquals(bytes, requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() })
                } finally {
                    assertEquals(1, context.contentResolver.delete(uri, null, null))
                }
                assertArrayEquals(canary, declared.readBytes())
            }
            assertArrayEquals(bytes, replacement.readBytes())
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            readback.tearDown(primaryFailure,
                { first?.close() }, { second?.close() },
                { assertTrue("Remove the reattachment test place", place.deleteRecursively()) },
                { assertTrue("Remove the reattachment engine state", state.deleteRecursively()) })
        }
    }
}
