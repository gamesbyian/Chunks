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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalRenamedFileReviewInstrumentedTest {
    @get:Rule val rule = createComposeRule()

    @Test fun selectedRenamedFileIsCheckedAgainstItsStoppedJobWithoutRelinking() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "renamed-job-").toFile()
        val base = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val chosen = Files.createTempDirectory(base.toPath(), "renamed-candidate-").toFile()
        val source = File(work, "original.bin")
        val bytes = Random(63).nextBytes(99_113)
        source.writeBytes(bytes)
        val definition = TorrentBuilder().path(source).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val selected = File(chosen, "renamed.bin")
        val corrupt = File(chosen, "different.bin")
        val changedBytes = bytes.copyOf().apply { this[lastIndex] = this[lastIndex].inc() }
        corrupt.writeBytes(changedBytes)
        val request = AtomicInteger(-1)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) {
                val intent = contract.createIntent(context, input)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                request.set(requestCode)
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        fun uri(file: File): Uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
            "root/${file.relativeTo(base).invariantSeparatorsPath}")
        // Exercise the Compose action and the real DocumentsProvider through an
        // injected ACTION_OPEN_DOCUMENT result without driving the system picker.
        fun pick(document: Uri, beforeResult: () -> Unit = {}) {
            rule.onNodeWithText("Check a renamed file…").performClick()
            rule.waitUntil(20_000) { request.get() != -1 }
            rule.runOnIdle {
                beforeResult()
                registry.dispatchResult(request.getAndSet(-1), Activity.RESULT_OK, Intent().setData(document))
            }
        }
        fun waitFor(result: LocalRenamedFileCheck.Result) = rule.waitUntil(20_000) {
            rule.onAllNodesWithText(result.message).fetchSemanticsNodes().isNotEmpty()
        }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val job = (engine.addStopped(definition, work) as LocalAddResult.AddedStopped).status
            assertTrue(source.renameTo(selected))
            val port = AtomicReference<LocalDetailsPort?>(EngineLocalDetailsPort(engine))
            fun grants() = context.contentResolver.persistedUriPermissions
                .map { Triple(it.uri, it.isReadPermission, it.isWritePermission) }.toSet()
            val originalGrants = grants()
            fun assertSameRegistration() {
                assertEquals(originalGrants, grants())
                assertEquals(listOf(job.infoHash), engine.completeIdentityInventory())
                val after = requireNotNull(engine.status(job.infoHash))
                assertTrue(after.stopped)
                assertEquals(job.savePath, after.savePath)
                assertEquals(job.nativeReviewToken, after.nativeReviewToken)
                assertEquals(listOf(source.name), engine.files(job.infoHash)?.map { it.path })
                assertFalse(source.exists())
            }
            rule.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    ChunksTheme { Column { LocalRenamedFileReview(job.infoHash, engine = port::get) } }
                }
            }
            val selectedUri = uri(selected)
            pick(selectedUri)
            waitFor(LocalRenamedFileCheck.Result.MATCH)
            pick(uri(corrupt))
            waitFor(LocalRenamedFileCheck.Result.MISMATCH)
            val removed = File(work, "removed-provider-fixture.bin")
            pick(selectedUri) { assertTrue(selected.renameTo(removed)) }
            waitFor(LocalRenamedFileCheck.Result.UNAVAILABLE)
            assertSameRegistration()
            assertFalse(selected.exists())

            pick(uri(corrupt)) { port.set(null) }
            waitFor(LocalRenamedFileCheck.Result.CHANGED)

            assertSameRegistration()
            assertFalse(selected.exists())
            assertArrayEquals(bytes, removed.readBytes())
            assertArrayEquals(changedBytes, corrupt.readBytes())
        } finally {
            engine.close()
            work.deleteRecursively()
            chosen.deleteRecursively()
        }
    }

    @Test fun chooseAnIndependentMultiFileMemberAndCompareItsEveryPieceFromTheProvider() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val place = Files.createTempDirectory(context.cacheDir.toPath(), "multi-renamed-job-").toFile()
        val base = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val chosen = Files.createTempDirectory(base.toPath(), "multi-renamed-candidate-").toFile()
        val series = File(place, "Series").apply { check(mkdir()) }
        val members = linkedMapOf("first.bin" to Random(10).nextBytes(17_777),
            "shared.bin" to Random(11).nextBytes(14_991), "episode.bin" to Random(12).nextBytes(18_017))
        val definition = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Series",
            members.map { (name, bytes) ->
                TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }
            }, pieceLength = 16_384))
        for (name in listOf("first.bin", "shared.bin")) File(series, name).writeBytes(members.getValue(name))
        val candidate = File(chosen, "renamed-episode.bin")
        val selected = members.getValue("episode.bin")
        candidate.writeBytes(selected)
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
            "root/${candidate.relativeTo(base).invariantSeparatorsPath}")
        val request = AtomicInteger(-1)
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                             input: I, options: ActivityOptionsCompat?) {
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, contract.createIntent(context, input).action)
                    request.set(requestCode)
                }
            }
        }
        try {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                val job = (engine.addStoppedChecked(definition.torrent, place) as LocalAddResult.AddedStopped).status
                rule.setContent {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                        ChunksTheme { LocalRenamedFileReview(job.infoHash, engine = { EngineLocalDetailsPort(engine) }) }
                    }
                }
                LazyComposeActions.activateOnce(rule, androidx.compose.ui.test.hasText("Check a renamed file…"))
                rule.waitUntil(20_000) {
                    rule.onAllNodesWithText("These files can be checked without reading other files in the transfer.")
                        .fetchSemanticsNodes().size == 1
                }
                assertEquals("No provider picker before choosing the original file", -1, request.get())
                rule.onNodeWithText("Series/first.bin").assertDoesNotExist()
                rule.onNodeWithText("Series/shared.bin").assertDoesNotExist()
                rule.onNodeWithText("Series/episode.bin").performClick()
                rule.waitUntil(20_000) { request.get() != -1 }
                rule.runOnIdle {
                    owner.activityResultRegistry.dispatchResult(request.getAndSet(-1), Activity.RESULT_OK,
                        Intent().setData(uri))
                }
                val message = "Every torrent piece covering Series/episode.bin matches the selected file. " +
                    "The transfer still uses its current folder."
                rule.waitUntil(20_000) {
                    rule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
                }
                val after = requireNotNull(engine.status(job.infoHash))
                assertEquals(listOf(job.infoHash), engine.completeIdentityInventory())
                assertEquals(job.nativeReviewToken, after.nativeReviewToken)
                assertEquals(job.savePath, after.savePath)
                assertTrue(after.stopped)
                assertFalse(File(series, "episode.bin").exists())
                for (name in listOf("first.bin", "shared.bin"))
                    assertArrayEquals(members.getValue(name), File(series, name).readBytes())
                assertArrayEquals(selected, candidate.readBytes())
            }
        } finally {
            place.deleteRecursively()
            chosen.deleteRecursively()
        }
    }

    @Test fun sharedPieceUsesTheExplicitSiblingDocumentAndRejectsItsWrongBytes() =
        verifySharedPieceDocuments(two = false)

    @Test fun bothEdgesRequireExactIndependentlySelectedSiblingDocuments() = verifySharedPieceDocuments(two = true)

    private fun verifySharedPieceDocuments(two: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val place = Files.createTempDirectory(context.cacheDir.toPath(), "shared-piece-job-").toFile()
        val base = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val chosen = Files.createTempDirectory(base.toPath(), "shared-piece-documents-").toFile()
        val sibling = Random(10).nextBytes(17_777)
        val renamed = Random(11).nextBytes(if (two) 14_500 else 14_991)
        val afterBytes = Random(12).nextBytes(5_000)
        val definition = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Series",
            listOf(
                TorrentMetainfoBuilder.Entry(listOf("first.bin"), sibling.size.toLong()) { sibling.inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("episode.bin"), renamed.size.toLong()) { renamed.inputStream() }
            ) + if (two) listOf(TorrentMetainfoBuilder.Entry(listOf("last.bin"),
                afterBytes.size.toLong()) { afterBytes.inputStream() }) else emptyList(), pieceLength = 16_384))
        val correct = File(chosen, "first.bin").apply { writeBytes(sibling) }
        val moved = File(chosen, "renamed-episode.bin").apply { writeBytes(renamed) }
        val wrongBytes = sibling.copyOf().apply { this[lastIndex] = this[lastIndex].inc() }
        val wrong = File(chosen, "wrong-first.bin").apply { writeBytes(wrongBytes) }
        val last = File(chosen, "last.bin").apply { writeBytes(afterBytes) }
        val wrongAfter = afterBytes.copyOf().apply { this[0] = this[0].inc() }
        val wrongLast = File(chosen, "wrong-last.bin").apply { writeBytes(wrongAfter) }
        val request = AtomicInteger(-1)
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                             input: I, options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                    request.set(requestCode)
                }
            }
        }
        fun pick(file: File) {
            val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
                "root/${file.relativeTo(base).invariantSeparatorsPath}")
            rule.waitUntil(20_000) { request.get() != -1 }
            rule.runOnIdle {
                owner.activityResultRegistry.dispatchResult(request.getAndSet(-1), Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        fun waitFor(text: String) = rule.waitUntil(20_000) {
            rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        fun compare(first: File, last: File) {
            rule.onNodeWithText("Check with sibling documents…").performClick()
            waitFor("Which file was renamed?")
            rule.onNodeWithText("Series/episode.bin").performClick()
            pick(moved)
            waitFor(if (two) "Choose sibling document 1 of 2" else "Choose the sibling document")
            rule.onNodeWithText("Series/first.bin").assertExists()
            assertEquals("The second picker needs its own action", -1, request.get())
            rule.onNodeWithText("Choose file…").performClick()
            pick(first)
            if (two) {
                waitFor("Choose sibling document 2 of 2")
                rule.onNodeWithText("Series/last.bin").assertExists()
                assertEquals(-1, request.get())
                rule.onNodeWithText("Choose file…").performClick()
                pick(last)
            }
        }
        fun grants() = context.contentResolver.persistedUriPermissions
            .map { Triple(it.uri, it.isReadPermission, it.isWritePermission) }.toSet()

        try {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                val job = (engine.addStoppedChecked(definition.torrent, place) as LocalAddResult.AddedStopped).status
                val before = grants()
                rule.setContent {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                        ChunksTheme { LocalRenamedFileReview(job.infoHash, engine = { EngineLocalDetailsPort(engine) }) }
                    }
                }
                compare(correct, last)
                val selection = if (two) "all selected documents" else "both selected documents"
                waitFor("Every torrent piece covering Series/episode.bin matches using $selection. " +
                    "The transfer still uses its current folder.")
                compare(wrong, last)
                val mismatch = "The selected documents do not match the torrent pieces for Series/episode.bin."
                waitFor(mismatch)
                if (two) {
                    compare(correct, wrongLast)
                    waitFor(mismatch)
                    assertArrayEquals(afterBytes, last.readBytes())
                    assertArrayEquals(wrongAfter, wrongLast.readBytes())
                }
                val after = requireNotNull(engine.status(job.infoHash))
                assertEquals(listOf(job.infoHash), engine.completeIdentityInventory())
                assertEquals(job.nativeReviewToken, after.nativeReviewToken)
                assertEquals(job.savePath, after.savePath)
                assertTrue(after.stopped)
                assertFalse(File(place, "Series").exists())
                assertEquals(before, grants())
                assertArrayEquals(renamed, moved.readBytes())
                assertArrayEquals(sibling, correct.readBytes())
                assertArrayEquals(wrongBytes, wrong.readBytes())
            }
        } finally {
            place.deleteRecursively()
            chosen.deleteRecursively()
        }
    }
}
