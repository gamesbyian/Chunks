package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalRenameFolderSource
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * O103 on Android: Local Details' "Rename a file on this device…" renames one complete file of a
 * stopped, seeded job in its own folder through the engine. The file keeps its inode, the native
 * stopped check verifies it, an occupied name is refused without replacing anything, and the
 * SQLite-backed engine restores the new name after a cold reopen and seeds again.
 */
@RunWith(AndroidJUnit4::class)
class InstalledLocalFileRenameTest {
    @get:Rule val rule = createComposeRule()

    private fun identity(file: File): Any? =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()

    /**
     * The hosted runtime receipt keeps only exception classes and code locations, never
     * messages. Each fixed outcome therefore fails on its own line, so the failure location
     * alone says which outcome arrived.
     */
    private fun expectOutcome(expected: String, actual: String) {
        if (actual.startsWith(expected)) return
        when {
            "could not be saved first" in actual -> fail(actual)
            "The transfer changed since review" in actual -> fail(actual)
            "The file changed since review" in actual -> fail(actual)
            "folder changed since review" in actual -> fail(actual)
            "Stop the transfer" in actual -> fail(actual)
            "let it check its files once" in actual -> fail(actual)
            "Only a complete, verified file" in actual -> fail(actual)
            "folder cannot be confirmed" in actual -> fail(actual)
            "unavailable or has shared backing" in actual -> fail(actual)
            "already exists" in actual -> fail(actual)
            "cannot rename a file without risk" in actual -> fail(actual)
            "could not be recorded first" in actual -> fail(actual)
            "changed while it was reserved" in actual -> fail(actual)
            "Finish checking or restore" in actual -> fail(actual)
            "Another change" in actual -> fail(actual)
            "The new name could not be confirmed" in actual -> fail(actual)
            "The renamed file could not be confirmed" in actual -> fail(actual)
            "restart the app's engine" in actual -> fail(actual)
            "was not admitted" in actual -> fail(actual)
            "could not be read back" in actual -> fail(actual)
            "saved transfer state cannot carry" in actual -> fail(actual)
            "saved transfer state is too large" in actual -> fail(actual)
            "saved transfer state is unavailable" in actual -> fail(actual)
            "Saved engine state is unavailable" in actual -> fail(actual)
            "piece check could not be queued" in actual -> fail(actual)
            "backing paths cannot be confirmed" in actual -> fail(actual)
            "still reserves this destination" in actual -> fail(actual)
            "selected file changed since it was checked" in actual -> fail(actual)
            "That file cannot be renamed" in actual -> fail(actual)
            "Torrent metadata" in actual || "Torrent file layout" in actual -> fail(actual)
            "original file names is not available" in actual -> fail(actual)
            "The transfer is no longer listed" in actual -> fail(actual)
            actual.startsWith("The rename could not be confirmed") -> fail(actual)
            actual.startsWith("Renamed, but the check did not verify") -> fail(actual)
            actual.startsWith("Renamed. The check is still running") -> fail(actual)
            actual.startsWith("Not renamed:") -> fail(actual)
            else -> fail(actual)
        }
    }

    @Test fun confirmedRenameKeepsTheFileVerifiesItAndSurvivesAColdEngineReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        exerciseRename(context, context.filesDir)
    }

    @Test fun primaryAppDownloadsRenameIsHeldOnAndroid10AndVerifiedOnNewerAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val downloads = requireNotNull(LocalDownloadPlaces.appDownloads(context))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            assertFalse(downloads in LocalDownloadPlaces.fileRenameRoots(context))
            return
        }
        exerciseRename(context, downloads)
    }

    @Test fun renameSmallestFileAfterPagingAndPathSearchRetainsAllLargerSiblings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        exerciseRename(context, context.filesDir, paged = true)
    }

    @Test fun aVideoItsSubtitleAndTheirFolderAreRenamedInPrivateStorageAndReturned() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        exerciseFolder(context, context.filesDir)
    }

    @Test fun aVideoItsSubtitleAndTheirFolderAreRenamedInAppDownloadsAndReturned() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val downloads = requireNotNull(LocalDownloadPlaces.appDownloads(context))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return assertFalse(downloads in LocalDownloadPlaces.fileRenameRoots(context))
        exerciseFolder(context, downloads)
    }

    private fun exerciseFolder(context: Context, root: File) {
        val place = Files.createTempDirectory(root.toPath(), "rename-folder-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "rename-folder-state-").toFile()
        val folder = File(place, "Show/Staffel 01").apply { check(mkdirs()) }
        val declared = listOf("Show.1x03.mkv", "Show.1x03.en.srt").mapIndexed { index, name ->
            File(folder, name).apply { writeBytes(Random(index).nextBytes(70_000 + index)) }
        }
        val before = declared.map { identity(it) to it.readBytes().toList() }
        val definition = TorrentBuilder().path(File(place, "Show")).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state,
            fileRenameRoots = { LocalDownloadPlaces.fileRenameRoots(context) })).also { it.start() }
        fun seeding(device: LocalTorrentEngine, hash: String) {
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            val end = System.currentTimeMillis() + 30_000
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                assertTrue("seeding", System.currentTimeMillis() < end)
                Thread.sleep(100)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        }
        fun files(device: LocalTorrentEngine, hash: String) =
            requireNotNull(LocalFileRenamePlan.capture(EngineLocalDetailsPort(device), hash).first)
        fun renameFolder(device: LocalTorrentEngine, hash: String, path: String, name: String) {
            val review = requireNotNull(LocalFolderRenamePlan.capture(EngineLocalDetailsPort(device), hash).first)
            val choice = review.folders.single { it.path == path }
            assertTrue("the name is suggested", choice.suggestions.any { it.second == name })
            val source = LocalRenameFolderSource.capture(review.registration, path, choice.files).first
            expectOutcome("Folder renamed. Every piece", LocalFolderRenamePlan.message(device.renameFolder(requireNotNull(source), name)))
        }
        fun holds(directory: String, vararg names: String) {
            val now = names.map { File(place, "Show/$directory/$it") }
            assertEquals("the same files, renamed in place", before, now.map { identity(it) to it.readBytes().toList() })
            assertEquals(listOf(directory), File(place, "Show").list()!!.toList())
        }
        var device = engine()
        try {
            val hash = (device.addStoppedChecked(definition, place) as LocalAddResult.AddedStopped).status.infoHash
            seeding(device, hash)
            val plex = files(device, hash).let { review ->
                val video = review.files.single { it.path.endsWith(".mkv") }
                listOf(LocalFileRenamePlan.Change(review.sources.getValue(video.index), "Show.s01e03.mkv")) +
                    LocalFileRenamePlan.withCompanions(review, video, "Show.s01e03.mkv")
            }
            expectOutcome("Renamed 2 files. Every piece",
                LocalFileRenamePlan.message(device.renameFiles(plex.map { it.source to it.name }), plex.size))
            holds("Staffel 01", "Show.s01e03.mkv", "Show.s01e03.en.srt")
            // An existing folder, even an empty one, is never replaced.
            val occupied = File(place, "Show/Season 01").apply { check(mkdir()) }
            val review = requireNotNull(LocalFolderRenamePlan.capture(EngineLocalDetailsPort(device), hash).first)
            val season = review.folders.single { it.path == "Show/Staffel 01" }
            val source = requireNotNull(LocalRenameFolderSource.capture(review.registration, season.path, season.files).first)
            assertEquals(LocalFileRelink.Refused(LocalExclusiveRename.FOLDER_EXISTS), device.renameFolder(source, "Season 01"))
            assertTrue(occupied.delete())
            renameFolder(device, hash, "Show/Staffel 01", "Season 01")
            holds("Season 01", "Show.s01e03.mkv", "Show.s01e03.en.srt")
            seeding(device, hash)

            device.close()
            device = engine()
            assertTrue(device.restoreProblems.toString(), device.restoreProblems.isEmpty())
            seeding(device, hash)
            val originals = files(device, hash).originals
            expectOutcome("Renamed 2 files. Every piece",
                LocalFileRenamePlan.message(device.renameFiles(originals.map { it.source to it.name }), originals.size))
            renameFolder(device, hash, "Show/Season 01", "Staffel 01")
            holds("Staffel 01", declared[0].name, declared[1].name)
            seeding(device, hash)
        } finally {
            device.close()
            assertTrue("Remove the folder rename place", place.deleteRecursively())
            assertTrue("Remove the folder rename state", state.deleteRecursively())
        }
    }

    private fun exerciseRename(context: Context, root: File, paged: Boolean = false) {
        val place = Files.createTempDirectory(root.toPath(), "rename-place-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "rename-state-").toFile()
        val bytes = Random(78).nextBytes(if (paged) 4096 else 150_001)
        val directory = if (paged) File(place, "season").apply { check(mkdir()) } else place
        val siblings = if (!paged) emptyMap() else (1..50).associate { index ->
            val data = Random(index).nextBytes(8192)
            File(directory, "other-$index.bin").apply { writeBytes(data) } to data
        }
        val declared = File(directory, "Show.S01E03.720p.x264-GRP.mkv").apply { writeBytes(bytes) }
        val renamed = File(directory, "Show - S01E03 - Third.720p.x264-GRP.mkv")
        val definition = TorrentBuilder().path(if (paged) directory else declared).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val occupant = File(directory, "occupied.mkv").apply { writeBytes(ByteArray(5) { 4 }) }
        val paths = (siblings.keys + renamed).map { it.relativeTo(place).path }.sorted()
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = state,
            fileRenameRoots = { LocalDownloadPlaces.fileRenameRoots(context) })).also { it.start() }
        fun seeding(device: LocalTorrentEngine, hash: String) {
            val end = System.currentTimeMillis() + 30_000
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                assertTrue("seeding", System.currentTimeMillis() < end)
                Thread.sleep(100)
            }
        }
        var first: LocalTorrentEngine? = engine()
        var second: LocalTorrentEngine? = null
        val readback = LocalFixtureReadback(rule)
        var primaryFailure: Throwable? = null
        try {
            val device = requireNotNull(first)
            val hash = (device.addStoppedChecked(definition, place) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            seeding(device, hash)
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
            val inode = identity(declared)
            rule.setContent { ChunksTheme { Column { LocalFileRename(hash, engine = { EngineLocalDetailsPort(device) }) } } }
            fun outcome(): String? = rule.onAllNodesWithTag("local.fileRename.message").fetchSemanticsNodes()
                .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("")
                ?.takeUnless { it.startsWith("Renaming") }
            fun attempt(name: String): String {
                // The screen's next confirmed list observation releases the readback latch.
                readback.accept(device, hash)
                rule.onNodeWithTag("local.fileRename.begin").performClick()
                if (paged) {
                    rule.waitUntil(20_000) { rule.onAllNodesWithTag("local.fileRename.next").fetchSemanticsNodes().isNotEmpty() }
                    if (name == occupant.name) rule.onNodeWithTag("local.fileRename.next").performClick()
                    else {
                        rule.onNodeWithTag("local.fileRename.search").performTextReplacement("SEASON/show.s01")
                        rule.onNodeWithTag("local.fileRename.find").performClick()
                    }
                }
                rule.waitUntil(20_000) { rule.onAllNodesWithTag("local.fileRename.name").fetchSemanticsNodes().isNotEmpty() }
                rule.onNodeWithTag("local.fileRename.name").performTextReplacement(name)
                rule.onNodeWithTag("local.fileRename.review").performClick()
                readback.expectAfterDispatch(device, hash)
                rule.onNodeWithTag("local.fileRename.confirm").performClick()
                rule.waitUntil(150_000) { outcome() != null }
                return requireNotNull(outcome())
            }
            // An occupied name is refused and nothing is replaced.
            val refused = attempt(occupant.name)
            expectOutcome("Not renamed: A file with the new name already exists", refused)
            assertArrayEquals(ByteArray(5) { 4 }, occupant.readBytes())
            assertArrayEquals(bytes, declared.readBytes())

            // The engine's own probe must read the free name as absent on this device.
            assertTrue("the new name reads as absent", LocalExclusiveRename.absent(renamed.toPath()))
            assertFalse("the occupied name reads as present", LocalExclusiveRename.absent(occupant.toPath()))
            val done = attempt(renamed.name)
            expectOutcome("Renamed. Every piece", done)
            assertFalse(declared.exists())
            assertEquals("the same file, renamed in place", inode, identity(renamed))
            assertArrayEquals(bytes, renamed.readBytes())
            assertEquals(paths, device.files(hash)?.map { it.path }?.sorted())
            assertEquals(1_000_000, device.status(hash)?.progressPpm)
            assertTrue(device.status(hash)!!.stopped)
            readback.accept(device, hash)

            device.close()
            first = null
            val reopened = engine().also { second = it }
            assertTrue(reopened.restoreProblems.toString(), reopened.restoreProblems.isEmpty())
            assertEquals(paths, reopened.files(hash)?.map { it.path }?.sorted())
            assertEquals(LocalCommandOutcome.VERIFIED, reopened.resume(hash).outcome)
            seeding(reopened, hash)
            assertArrayEquals(bytes, renamed.readBytes())
            assertEquals(setOf(renamed.name, occupant.name) + siblings.keys.map { it.name }, directory.list()!!.toSet())
            siblings.forEach { (file, data) -> assertArrayEquals(data, file.readBytes()) }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            readback.tearDown(primaryFailure,
                { first?.close() }, { second?.close() },
                { assertTrue("Remove the rename test place", place.deleteRecursively()) },
                { assertTrue("Remove the rename engine state", state.deleteRecursively()) })
        }
    }
}
