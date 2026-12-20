package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.snapshots.choicesFor
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.onAllNodesWithText
import org.robolectric.Shadows.shadowOf
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.SnapshotAddDraft
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities.Level
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import org.junit.Assert.assertNull
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class AddFileChoiceTest {
    @get:Rule val rule = createComposeRule()
    private val files = listOf(DeclaredAddFile(0, "Pack/e01.mkv", 700_000_000), DeclaredAddFile(1, "Pack/extras/sample.mkv", 20_000_000))

    @Test fun bep52PayloadOrderUsesTargetIndicesAcrossPaddingGaps() {
        for (hybrid in listOf(false, true)) {
            val request = TorrentMetainfoBuilder.Request("Pack", listOf("a", "b").map { name ->
                TorrentMetainfoBuilder.Entry(listOf(name), 1L) { byteArrayOf(42).inputStream() }
            }, pieceLength = 16384, hybrid = hybrid)
            val bytes = TorrentMetainfoBuilder.buildForShare(request, v2Only = !hybrid).torrent
            val layout = TorrentMetainfoReader.inspectV2(bytes)
            val hash = requireNotNull(layout.identity.v2)
            val row = SnapshotManifestV1.Bep52Inventory(layout.identity, layout.name, hasDefinition = true,
                filePriorities = listOf(Level.SKIP, Level.HIGH))
            val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest(
                "chunks-android", "2026-11-23T00:00:00Z", SnapshotManifestV1.Source.LOCAL, emptyList(), listOf(row)),
                mapOf(hash to bytes)))
            val review = SnapshotAddDraft.Definition.prepare(archive, hash, row, false).reviewed
            val suggestion = requireNotNull(review.snapshotChoices)
            val files = listOf(DeclaredAddFile(0, "Pack/a", 1), DeclaredAddFile(2, "Pack/b", 1))
            val high = listOf(ClientFilePriority.HIGH)
            val choice = requireNotNull(suggestion.match(files, high))
            val imported = requireNotNull(archive.choicesFor(PendingLocalAdd(review.preview, bytes))?.match(files, high))
            assertEquals(choice.skipped, imported.skipped)
            assertEquals(choice.priorities, imported.priorities)
            assertEquals(setOf(0), choice.skipped)
            assertEquals(mapOf(2 to ClientFilePriority.HIGH), choice.priorities)
            assertNull(suggestion.match(listOf(files.first(), files.last().copy(path = "Other/b")), high))
        }
    }

    @Test fun remoteSelectionOnlyKeepsWantedDraftPrioritiesAndClearsFilter() {
        val info = "d4:infod5:filesl" + (1..6).joinToString("") { "d6:lengthi2e4:pathl1:${it}ee" } +
            "e4:name4:root12:piece lengthi16384e6:pieces20:01234567890123456789ee"
        val bytes = info.toByteArray()
        val preview = TorrentMetainfoReader.preview(bytes)
        val hash = preview.infoHashV1
        val item = SnapshotManifestV1.Item(hash, "root", SnapshotManifestV1.Recovery.METAINFO,
            settings = SnapshotManifestV1.Settings(filePriorities =
                listOf(Level.LOW, Level.SKIP, Level.HIGH, Level.NORMAL, Level.NORMAL, Level.SKIP)))
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-11-23T00:00:00Z",
            SnapshotManifestV1.Source.LOCAL, listOf(item))
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(manifest, mapOf(hash to bytes)))
        val review = SnapshotAddDraft.Definition.prepare(archive, hash, null, false).reviewed
        val suggestion = requireNotNull(review.snapshotChoices)
        val layout = requireNotNull(AddFileChoices.declared(preview))
        assertNull(suggestion.matchingLayout(layout.reversed()))
        assertNull(suggestion.matchingLayout(layout.dropLast(1)))
        var skipped by mutableStateOf(setOf(2))
        var levels by mutableStateOf(mapOf(0 to ClientFilePriority.HIGH, 1 to ClientFilePriority.HIGH))
        var allowPriorities = false
        rule.setContent { ChunksTheme {
            AddFileChoice(layout, skipped, expanded = true, enabled = true, onExpanded = {},
                priorityLevels = listOf(ClientFilePriority.HIGH), priorities = levels, snapshotSource = review,
                onPriorityChange = { index, level ->
                    check(allowPriorities)
                    levels = if (level == null) levels - index else levels + (index to level)
                },
                onSkippedChange = { skipped = it; levels = levels - it })
        } }
        rule.onNodeWithText("Use saved file choices").assertDoesNotExist()
        rule.onNodeWithText("Filter by file or folder").performTextReplacement("4")
        rule.onNodeWithText("Skip shown").performClick()
        assertEquals(setOf(2, 3), skipped)
        rule.onNodeWithText("Use saved selection only").performClick()
        rule.onNodeWithText("Clear file filter").assertDoesNotExist()
        rule.onNodeWithText("File selection matches snapshot").assertIsNotEnabled()
        assertEquals(setOf(1, 5), skipped)
        assertEquals(mapOf(0 to ClientFilePriority.HIGH), levels)
        rule.onNodeWithText("Change Low to Normal on 1", substring = true).assertExists()
        rule.runOnIdle { allowPriorities = true }
        rule.onNodeWithText("Use saved selection and supported priorities").performClick()
        rule.onNodeWithText("Supported choices match").assertIsNotEnabled()
        assertEquals(setOf(1, 5), skipped)
        assertEquals(mapOf(2 to ClientFilePriority.HIGH), levels)
    }

    @Test fun openTorrentCanImportChoicesOnlyForTheSameDocumentAndRequiresConfirmation() {
        val bytes = ("d4:infod5:filesl" +
            "d6:lengthi2e4:pathl1:aee" +
            "d4:attr1:p6:lengthi1e4:pathl3:padee" +
            "d6:lengthi2e4:pathl1:bee" +
            "e4:name4:root12:piece lengthi16384e6:pieces20:01234567890123456789ee").toByteArray()
        val preview = TorrentMetainfoReader.preview(bytes)
        val hash = preview.infoHashV1
        val item = SnapshotManifestV1.Item(hash, "root", SnapshotManifestV1.Recovery.METAINFO,
            settings = SnapshotManifestV1.Settings(filePriorities = listOf(Level.LOW, Level.SKIP)))
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-11-23T00:00:00Z",
            SnapshotManifestV1.Source.LOCAL, listOf(item))
        val encoded = SnapshotManifestV1.encode(manifest, mapOf(hash to bytes))
        val checked = SnapshotManifestV1.decode(encoded)
        val altered = ("d7:comment1:x" + String(bytes).drop(1)).toByteArray()
        val sameHash = TorrentMetainfoReader.preview(altered)
        assertEquals(hash, sameHash.infoHashV1)
        assertNull(checked.choicesFor(PendingLocalAdd(sameHash, altered)))
        val uri = android.net.Uri.parse("content://fixture/files.chunksnap")
        val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
        shadowOf(resolver).registerInputStream(uri, encoded.inputStream())
        var request = -1
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) { request = requestCode }
            }
        }
        val layout = requireNotNull(AddFileChoices.declared(preview))
        var skipped by mutableStateOf(emptySet<Int>())
        var levels by mutableStateOf(emptyMap<Int, ClientFilePriority>())
        var source by mutableStateOf(PendingLocalAdd(preview, bytes))
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    AddFileChoice(layout, skipped, true, true, {}, snapshotSource = source,
                        priorityLevels = listOf(ClientFilePriority.LOW), priorities = levels,
                        onPriorityChange = { i, level -> levels = if (level == null) levels - i else levels + (i to level) },
                        onSkippedChange = { skipped = it })
                }
            }
        }
        fun finishPicker() = rule.runOnIdle {
            check(request >= 0)
            registry.activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK,
                android.content.Intent().setData(uri))
        }
        val button = "Load file choices from .chunksnap"
        rule.onNodeWithText(button).performClick()
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onBackground() }
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onForeground() }
        finishPicker()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Use saved file choices").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(skipped.isEmpty() && levels.isEmpty())
        rule.onNodeWithText("Use saved file choices").performClick()
        assertEquals(setOf(2), skipped)
        assertEquals(mapOf(0 to ClientFilePriority.LOW), levels)
        rule.onNodeWithText(button).performClick()
        rule.runOnIdle { source = PendingLocalAdd(sameHash, altered) }
        finishPicker()
        rule.onNodeWithText("File choices match snapshot").assertDoesNotExist()
        rule.onNodeWithText("Use saved file choices").assertDoesNotExist()
    }

    @Test fun archivedChoicesAreOptionalExactAndEditableBeforeAdd() {
        val bytes = ("d4:infod5:filesl" +
            "d6:lengthi2e4:pathl1:aee" +
            "d4:attr1:p6:lengthi1e4:pathl3:padee" +
            "d6:lengthi2e4:pathl1:bee" +
            "e4:name4:root12:piece lengthi16384e6:pieces20:01234567890123456789ee").toByteArray()
        val preview = TorrentMetainfoReader.preview(bytes)
        val hash = preview.infoHashV1
        val item = SnapshotManifestV1.Item(hash, "root", SnapshotManifestV1.Recovery.METAINFO,
            settings = SnapshotManifestV1.Settings(filePriorities = listOf(Level.LOW, Level.SKIP)))
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-11-23T00:00:00Z",
            SnapshotManifestV1.Source.LOCAL, listOf(item))
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(manifest, mapOf(hash to bytes)))
        val review = SnapshotAddDraft.Definition.prepare(archive, hash, null, false).reviewed
        assertNull(review.proposedFiles)
        val suggestion = requireNotNull(review.snapshotChoices)
        val layout = requireNotNull(AddFileChoices.declared(preview))
        val supported = listOf(ClientFilePriority.LOW, ClientFilePriority.HIGH)
        assertNull(suggestion.match(layout, listOf(ClientFilePriority.HIGH)))
        assertNull(suggestion.match(layout.reversed(), supported))
        assertNull(suggestion.match(listOf(layout.first(), layout.last().copy(index = 1)), supported))
        assertNull(suggestion.match(listOf(layout.first(), layout.last().copy(sizeBytes = 3)), supported))
        var skipped by mutableStateOf(emptySet<Int>())
        var levels by mutableStateOf(mapOf(2 to ClientFilePriority.HIGH))
        rule.setContent { ChunksTheme {
            AddFileChoice(layout, skipped, expanded = true, enabled = true, onExpanded = {},
                priorityLevels = supported, priorities = levels, snapshotSource = review,
                onPriorityChange = { i, level -> levels = if (level == null) levels - i else levels + (i to level) },
                onSkippedChange = { skipped = it; levels = levels - it })
        } }
        assertTrue(skipped.isEmpty())
        rule.onNodeWithText("Use saved file choices").performClick()
        rule.onNodeWithText("File choices match snapshot").assertIsNotEnabled()
        assertEquals(setOf(2), skipped)
        assertEquals(mapOf(0 to ClientFilePriority.LOW), levels)
        rule.onNodeWithText("b").performClick()
        assertTrue(skipped.isEmpty())
        assertEquals(mapOf(0 to ClientFilePriority.LOW), levels)
    }

    @Test fun everyFileStartsSelectedAndUntickingOnlyMarksItSkipped() {
        var skipped by mutableStateOf(emptySet<Int>())
        var open by mutableStateOf(false)
        rule.setContent { ChunksTheme { AddFileChoice(files, skipped, open, enabled = true,
            onExpanded = { open = it }, onSkippedChange = { skipped = it }) } }
        rule.onNodeWithText("Files to download (2 of 2", substring = true).assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("sample.mkv").assertExists()
        rule.onNodeWithText("e01.mkv").assertIsOn()
        rule.onNodeWithText("sample.mkv").performClick()
        rule.onNodeWithText("sample.mkv").assertIsOff()
        assertEquals(setOf(1), skipped)
        rule.onNodeWithTag(ChunksSemantics.ADD_FILE_CHOICE).assertExists()
        rule.onNodeWithText("Files to download (1 of 2", substring = true).assertExists()
    }

    @Test fun aHugePackPointsToDetailsInsteadOfAnUnboundedList() {
        val many = (0 until AddFileChoices.MAX_LISTED + 1).map { DeclaredAddFile(it, "Pack/f$it.bin", 1) }
        rule.setContent { ChunksTheme { AddFileChoice(many, emptySet(), expanded = true, enabled = true, onExpanded = {}, onSkippedChange = {}) } }
        rule.onNodeWithText("choose files in its Details", substring = true).assertExists()
        rule.onNodeWithText("f0.bin").assertDoesNotExist()
    }

    @Test fun skippingEveryFileIsFlagged() {
        rule.setContent { ChunksTheme { AddFileChoice(files, setOf(0, 1), expanded = false, enabled = true,
            onExpanded = {}, onSkippedChange = {}) } }
        rule.onNodeWithText("Choose at least one file to download.").assertExists()
    }
    @Test fun withLowAndHighOfferedAWantedFileCyclesNormalHighLowAndASkippedFileHasNoPriority() {
        var skipped by mutableStateOf(emptySet<Int>())
        var levels by mutableStateOf(emptyMap<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>())
        rule.setContent { ChunksTheme { AddFileChoice(files, skipped, expanded = true, enabled = true,
            onExpanded = {},
            priorityLevels = listOf(io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH,
                io.github.gamesbyian.chunks.rpc.ClientFilePriority.LOW),
            priorities = levels.filterKeys { it !in skipped },
            onPriorityChange = { index, level -> levels = if (level == null) levels - index else levels + (index to level) },
            onSkippedChange = { skipped = it; levels = levels - it }) } }
        val first = rule.onNodeWithTag(ChunksSemantics.ADD_FILE_PRIORITY + ".0")
        first.assertHeightIsAtLeast(48.dp).assertTextEquals("Normal").performClick()
        first.assertTextEquals("High").performClick()
        first.assertTextEquals("Low")
        assertEquals(mapOf(0 to io.github.gamesbyian.chunks.rpc.ClientFilePriority.LOW), levels)
        first.performClick()
        first.assertTextEquals("Normal")
        assertEquals(emptyMap<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>(), levels)
        rule.onNodeWithText("sooner or later", substring = true).assertExists()
        // Skipping a raised file drops its level and its control.
        rule.onNodeWithTag(ChunksSemantics.ADD_FILE_PRIORITY + ".1").performClick()
        rule.onNodeWithText("sample.mkv").performClick()
        assertEquals(emptyMap<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>(), levels)
        rule.onNodeWithTag(ChunksSemantics.ADD_FILE_PRIORITY + ".1").assertDoesNotExist()
    }

    @Test fun priorityOutcomeNotesAreHonestAboutStart() {
        assertEquals(null, AddFileChoices.priorityNote(null, 0, true))
        assertEquals("Set the priority of 2 files as chosen.",
            AddFileChoices.priorityNote(io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome.VERIFIED, 2, true))
        assertTrue(AddFileChoices.priorityNote(
            io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome.STALE_REVIEW, 1, true)!!.contains("was not started"))
        assertTrue("never attempted is never confirmed", AddFileChoices.priorityNote(null, 1, false)!!
            .contains("could not be confirmed"))
    }

    @Test fun localFolderSelectionKeepsHiddenChoicesAndUsesNativeIndices() {
        val native = files + DeclaredAddFile(5, "Pack/extras/cover.jpg", 15)
        var skipped by mutableStateOf(setOf(0, 5))
        var enabled by mutableStateOf(true)
        rule.setContent { ChunksTheme {
            AddFileChoice(native, skipped, expanded = true, enabled = enabled,
                onExpanded = {}, filterLocalFiles = true, onSkippedChange = { skipped = it })
        } }
        val input = rule.onNodeWithText("Filter by file or folder")
        input.performTextReplacement("EXTRAS/")
        rule.onNodeWithText("e01.mkv").assertDoesNotExist()
        rule.onNodeWithText("Select shown").performClick()
        assertEquals(setOf(0), skipped)
        rule.onNodeWithText("Skip shown").performClick()
        assertEquals(setOf(0, 1, 5), skipped)
        rule.onNodeWithText("Choose at least one file to download.").assertExists()
        input.performTextReplacement("unlisted")
        rule.onNodeWithText("Select shown").assertDoesNotExist()
        rule.onNodeWithText("Clear file filter").performClick()
        rule.onNodeWithText("e01.mkv").assertIsOff()
        enabled = false
        rule.onNodeWithText("Select shown").assertIsNotEnabled()
    }
}
