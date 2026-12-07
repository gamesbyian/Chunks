package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.content.ContentValues
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTrackerSummary
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/** Native Compose rendering of the experimental on-local engine surfaces. */
@RunWith(AndroidJUnit4::class)
class LocalEngineScreenInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun capture(name: String) {
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ChunksAddAtlas")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        resolver.openOutputStream(uri).use { stream ->
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, requireNotNull(stream)))
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    }

    @Test fun reviewNamesDestinationAndAddsStopped() {
        var confirmed = 0
        val destination = File("/storage/emulated/0/Android/data/io.github.gamesbyian.chunks/files/Downloads")
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    LocalAddReview(TorrentMetainfoPreview("Internet Archive public sample", "a".repeat(40), 3,
                        734_003_200, 262_144), destination, busy = false, onCancel = {})
                    UniversalAddSubmitAction(onClick = { confirmed++ }, enabled = true)
                }
            }
        }
        rule.onNodeWithText("Saves into:", substring = true).assertExists()
        rule.onNodeWithText("Nothing downloads until you press Start.", substring = true).assertExists()
        capture("local-engine-add-review-real-compose")
        rule.onNodeWithText("Add transfer").performClick()
        assertEquals(1, confirmed)
    }

    @Test fun pendingOrStaleAddReviewDisablesSubmissionButAllowsCancellation() {
        var confirmed = 0
        var cancelled = 0
        val destination = File("/storage/emulated/0/Android/data/io.github.gamesbyian.chunks/files/Downloads")
        rule.setContent {
            MaterialTheme {
                Column {
                    LocalAddReview(
                        TorrentMetainfoPreview("Retained after an uncertain Add", "c".repeat(40),
                            1, 1_024, 16_384),
                        destination, busy = true,
                        onCancel = { cancelled++ }
                    )
                    UniversalAddSubmitAction(onClick = { confirmed++ }, enabled = false)
                }
            }
        }
        rule.onNodeWithText("Retained after an uncertain Add").assertExists()
        rule.onNodeWithText("Add transfer").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").assertIsEnabled().performClick()
        assertEquals(0, confirmed)
        assertEquals(1, cancelled)
    }

    @Test fun transferCardOffersDistinctExplicitDeleteDataWithoutSendingKeepData() {
        var kept = 0
        var deleted = 0
        val status = LocalTransferStatus("c".repeat(40), "Existing media",
            LocalTransferState.SEEDING, stopped = true, progressPpm = 1_000_000,
            wantedBytes = 1000, doneBytes = 1000, payloadDownloadedBytes = 1000,
            payloadUploadedBytes = 0, peers = 0, savePath = "/chosen", error = null)
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    LocalTransferCard(status, busy = false, onToggle = {},
                        onRemove = { kept++ }, onRemoveData = { deleted++ },
                        previewRemoveData = { io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview.Reviewed(1) })
                }
            }
        }
        rule.onNodeWithContentDescription("Remove transfer Existing media from this device").performClick()
        rule.onNodeWithText("including matching files that were already there before Add",
            substring = true).assertExists()
        rule.onNodeWithText("Remove transfer and data").performScrollTo().assertIsEnabled().performClick()
        assertEquals(0, kept)
        assertEquals(1, deleted)
        rule.onNodeWithText("Remove transfer, keep data").assertDoesNotExist()
    }

    @Test fun realHardlinkBlocksDeleteAtDispatchAndReviewWhileKeepPreservesBothNames() {
        val root = Files.createTempDirectory(context.filesDir.toPath(), "local-remove-review-").toFile()
        val bytes = ByteArray(16_385) { (it * 17).toByte() }
        val payload = File(root, "payload.bin").apply { writeBytes(bytes) }
        val sibling = File(root, "second-name.bin")
        val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            local.start()
            val torrent = TorrentBuilder().path(payload).pieceSize(16 * 1024)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val added = local.addStopped(torrent, root) as LocalAddResult.AddedStopped
            val review = requireNotNull(local.status(added.status.infoHash))
            var dispatched: LocalDeleteDataDispatch? = null
            var kept = false
            rule.setContent {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        LocalTransferCard(review, busy = false, onToggle = {},
                            onRemove = {
                                kept = local.removeKeepingDataIfMatching(
                                    review.infoHash, review.name, review.savePath, review.nativeReviewToken)
                            },
                            onRemoveData = {
                                dispatched = local.removeWithDataIfMatching(
                                    review.infoHash, review.name, review.savePath, review.nativeReviewToken).dispatch
                            },
                            previewRemoveData = { withContext(Dispatchers.IO) { local.previewDeleteWithData(it) } })
                    }
                }
            }
            fun openReview() {
                rule.onNodeWithContentDescription("Remove transfer ${review.name} from this device").performClick()
            }
            openReview()
            val deleteLabel = "Remove transfer and data"
            rule.waitUntil(5_000) { rule.onAllNodesWithText(deleteLabel).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(deleteLabel).performScrollTo().assertIsEnabled()
            linkDisposableFixture(payload, sibling)
            assertTrue(Files.isSameFile(sibling.toPath(), payload.toPath()))
            assertEquals(2L, Os.lstat(payload.absolutePath).st_nlink)
            rule.onNodeWithText(deleteLabel).performClick()
            assertEquals(LocalDeleteDataDispatch.REFUSED, dispatched)
            assertEquals(listOf(review.infoHash), local.completeIdentityInventory())

            openReview()
            val warning = "A payload file has multiple hardlinks"
            rule.waitUntil(5_000) {
                rule.onAllNodesWithText(warning, substring = true).fetchSemanticsNodes().size == 1
            }
            rule.onNodeWithText("Remove transfer and data (unavailable)").assertIsNotEnabled()
            rule.onNodeWithText("Remove transfer, keep data").performScrollTo().assertIsEnabled().performClick()
            assertTrue(kept)
            assertNull(local.status(review.infoHash))
            assertTrue(Files.isSameFile(sibling.toPath(), payload.toPath()))
            assertArrayEquals(bytes, payload.readBytes())
            assertArrayEquals(bytes, sibling.readBytes())
        } finally {
            local.close()
            root.deleteRecursively()
        }
    }

    private fun linkDisposableFixture(payload: File, sibling: File) {
        try {
            Os.link(payload.absolutePath, sibling.absolutePath)
            return
        } catch (denial: ErrnoException) {
            if (denial.errno != OsConstants.EACCES && denial.errno != OsConstants.EPERM) throw denial
            android.util.Log.i("ChunksLocalRemove", "CHUNKS_LOCAL_DELETE_FIXTURE app_link_denied errno=${denial.errno}")
        }
        // An app-domain denial cannot exercise Chunks' guard. Use the
        // debug emulator's fixture-only shell to plant the competing name.
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText().trim() }
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertEquals("1", shell("getprop ro.debuggable"))
        val safeFixturePath = Regex("/data/(user/[0-9]+|data)/io\\.github\\.gamesbyian\\.chunks/files/" +
            "local-remove-review-[0-9]+/(payload|second-name)\\.bin")
        check(safeFixturePath.matches(payload.absolutePath) && safeFixturePath.matches(sibling.absolutePath))
        assertEquals("Debug emulator could not plant the real second name", "0", shell(
            "su 0 /system/bin/ln ${payload.absolutePath} ${sibling.absolutePath} >/dev/null 2>&1; echo \$?"
        ))
    }

    @Test fun transferCardRequiresConfirmationBeforeSessionOnlyRemoval() {
        var removed = 0
        val status = LocalTransferStatus("b".repeat(40), "Internet Archive public sample",
            LocalTransferState.DOWNLOADING, stopped = false, progressPpm = 420_000, wantedBytes = 1000,
            doneBytes = 420, payloadDownloadedBytes = 420, payloadUploadedBytes = 64, peers = 3,
            savePath = "/x", error = null)
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    LocalTransferCard(status, busy = false, onToggle = {}, onRemove = { removed++ })
                }
            }
        }
        // The state is a labelled pill, never colour alone; numbers sit beside it.
        rule.onNodeWithText("Downloading").assertExists()
        rule.onNodeWithText("42% · 3 peers").assertExists()
        rule.onNodeWithText("Verified on disk 420 B of 1000 B", substring = true).assertExists()
        // Chunk boundaries are decorative; TalkBack receives continuous 42% progress.
        rule.onNode(SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo(0.42f, 0f..1f)
        )).assertExists()
        rule.onNodeWithText("Stop").assertExists()
        rule.onNodeWithText("Remove…").performClick()
        assertEquals(0, removed)
        rule.onNodeWithText("leaves downloaded files in their current folder", substring = true).assertExists()
        rule.onNodeWithText("Infohash: " + "b".repeat(40)).assertExists()
        rule.onNodeWithText("Current folder: /x").assertExists()
        capture("local-engine-remove-confirm-real-compose")
        rule.onNodeWithText("Remove transfer, keep data").performScrollTo().performClick()
        assertEquals(1, removed)
    }

    @Test fun localRemovalReviewClosesWhenTheSameHashChangesLocationOrName() {
        var removed = 0
        var status by mutableStateOf(LocalTransferStatus("a".repeat(40), "Original",
            LocalTransferState.DOWNLOADING, stopped = false, progressPpm = 0, wantedBytes = 1000,
            doneBytes = 0, payloadDownloadedBytes = 0, payloadUploadedBytes = 0, peers = 0,
            savePath = "/first", error = null))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    LocalTransferCard(status, busy = false, onToggle = {}, onRemove = { removed++ })
                }
            }
        }
        rule.onNodeWithText("Remove…").performScrollTo().performClick()
        rule.onNodeWithText("Current folder: /first").assertExists()
        rule.runOnIdle { status = status.copy(savePath = "/second") }
        rule.onNodeWithText("Remove transfer, keep data").assertDoesNotExist()
        assertEquals(0, removed)
        rule.onNodeWithText("Remove…").performScrollTo().performClick()
        rule.onNodeWithText("Current folder: /second").assertExists()
        rule.runOnIdle { status = status.copy(name = "Changed") }
        rule.onNodeWithText("Remove transfer, keep data").assertDoesNotExist()
        assertEquals(0, removed)
    }

    @Test fun localRemovalReviewDoesNotSurviveStaleOrBusyInventory() {
        var removed = 0
        var busy by mutableStateOf(false)
        val status = LocalTransferStatus("a".repeat(40), "Original",
            LocalTransferState.DOWNLOADING, stopped = false, progressPpm = 0, wantedBytes = 1000,
            doneBytes = 0, payloadDownloadedBytes = 0, payloadUploadedBytes = 0, peers = 0,
            savePath = "/first", error = null)
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    LocalTransferCard(status, busy = busy, onToggle = {}, onRemove = { removed++ })
                }
            }
        }
        rule.onNodeWithText("Remove…").performScrollTo().performClick()
        rule.onNodeWithText("Remove transfer, keep data").assertExists()
        rule.runOnIdle { busy = true }
        rule.onNodeWithText("Remove transfer, keep data").assertDoesNotExist()
        rule.runOnIdle { busy = false }
        rule.onNodeWithText("Remove transfer, keep data").assertDoesNotExist()
        rule.onNodeWithText("Remove…").performScrollTo().performClick()
        rule.onNodeWithText("Remove transfer, keep data").assertExists()
        assertEquals(0, removed)
    }

    @Test fun nativePerTransferPayloadRatesAreVisibleOnRunningCards() {
        val transfer = LocalTransferStatus("9".repeat(40), "Live peer fixture",
            LocalTransferState.DOWNLOADING, stopped = false, progressPpm = 25_000,
            wantedBytes = 1_000_000, doneBytes = 25_000,
            payloadDownloadedBytes = 25_000, payloadUploadedBytes = 2_000,
            peers = 1, savePath = "/x", error = null,
            downloadPayloadRateBytesPerSecond = 4096,
            uploadPayloadRateBytesPerSecond = 2048)
        rule.setContent {
            MaterialTheme {
                LocalTransferCard(transfer, busy = false, onToggle = {}, onRemove = {})
            }
        }
        rule.onNodeWithText("Live payload ↓", substring = true).assertExists()
        rule.onNodeWithText("↑", substring = true).assertExists()
        rule.onNodeWithText("Verified on disk", substring = true).assertExists()
    }

    @Test fun trackerlessStoppedCardOffersExplicitRepairWithoutStartingOrRemoving() {
        var repairs = 0
        var starts = 0
        var removals = 0
        val stopped = LocalTransferStatus("e".repeat(40), "Saved before tracker fix",
            LocalTransferState.DOWNLOADING, stopped = true, progressPpm = 0,
            wantedBytes = 1000, doneBytes = 0, payloadDownloadedBytes = 0,
            payloadUploadedBytes = 0, peers = 0, savePath = "/x", error = null,
            trackers = LocalTrackerSummary(total = 0, working = 0, updating = 0, failing = 0))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    LocalTransferCard(stopped, busy = false, onToggle = { starts++ },
                        onRemove = { removals++ }, onRepairTrackers = { repairs++ })
                }
            }
        }
        rule.onNodeWithContentDescription(
            "More details for Saved before tracker fix on this device"
        ).performScrollTo().performClick()
        rule.onNodeWithText("Repair missing trackers from original .torrent…")
            .performScrollTo().performClick()
        assertEquals(1, repairs)
        assertEquals(0, starts)
        assertEquals(0, removals)
    }

    @Test fun staleNativeInventoryCannotOpenLegacyTrackerRepairPicker() {
        var repairs = 0
        val saved = LocalTransferStatus("e".repeat(40), "Stale saved torrent",
            LocalTransferState.DOWNLOADING, stopped = true, progressPpm = 0,
            wantedBytes = 1_000, doneBytes = 0, payloadDownloadedBytes = 0,
            payloadUploadedBytes = 0, peers = 0, savePath = "/x", error = null,
            trackers = LocalTrackerSummary(total = 0, working = 0, updating = 0, failing = 0))
        rule.setContent {
            MaterialTheme {
                LocalTransferCard(saved, busy = true, onToggle = {},
                    onRemove = {}, onRepairTrackers = { repairs++ })
            }
        }
        rule.onNodeWithContentDescription(
            "More details for Stale saved torrent on this device"
        ).performClick()
        rule.onNodeWithText("Repair missing trackers from original .torrent…")
            .assertIsNotEnabled()
        assertEquals(0, repairs)
    }

    @Test fun runningOrAlreadyTrackedTorrentNeverOffersLegacyRepair() {
        val tracked = LocalTransferStatus("e".repeat(40), "Already healthy",
            LocalTransferState.DOWNLOADING, stopped = true, progressPpm = 10_000,
            wantedBytes = 1000, doneBytes = 10, payloadDownloadedBytes = 10,
            payloadUploadedBytes = 0, peers = 0, savePath = "/x", error = null,
            trackers = LocalTrackerSummary(total = 1, working = 0, updating = 1, failing = 0))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    LocalTransferCard(tracked, busy = false, onToggle = {},
                        onRemove = {}, onRepairTrackers = {})
                }
            }
        }
        rule.onNodeWithText("Repair missing trackers from original .torrent…")
            .assertDoesNotExist()
    }

    @Test fun staleInventoryDisablesNativeTransferMutationsAndFileSelection() {
        var toggles = 0
        var removals = 0
        val status = LocalTransferStatus("f".repeat(40), "Previously observed transfer",
            LocalTransferState.SEEDING, stopped = false, progressPpm = 1_000_000,
            wantedBytes = 1000, doneBytes = 1000, payloadDownloadedBytes = 1000,
            payloadUploadedBytes = 2000, peers = 2, savePath = "/x", error = null)
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    LocalTransferCard(status, busy = true, onToggle = { toggles++ },
                        onRemove = { removals++ },
                        files = listOf(LocalTransferFile(0, "complete.bin", 1000, 1000, true)),
                        filesShown = true, onShowFiles = { toggles++ },
                        onFileWanted = { _, _ -> toggles++ })
                }
            }
        }
        rule.onNodeWithText("Previously observed transfer").assertExists()
        rule.onNodeWithText("Stop").assertIsNotEnabled()
        rule.onNodeWithText("Remove…").assertIsNotEnabled()
        rule.onNodeWithText("Hide files").assertIsNotEnabled()
        rule.onNodeWithText("complete.bin").assertExists().assertIsNotEnabled()
        assertEquals(0, toggles)
        assertEquals(0, removals)
    }

    @Test fun fileSelectionReportsEachToggleAndMarksSkippedFiles() {
        val toggles = mutableListOf<Pair<Int, Boolean>>()
        val files = listOf(
            LocalTransferFile(0, "Season 1/Episode 01.mkv", 734_003_200, 367_001_600, wanted = true),
            LocalTransferFile(2, "Season 1/Sample.mkv", 10_485_760, 0, wanted = false))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    LocalFileSelection(files, busy = false) { index, wanted -> toggles += index to wanted }
                }
            }
        }
        rule.onNodeWithText("Episode 01.mkv").assertExists()
        rule.onNodeWithText("skipped", substring = true).assertExists()
        capture("local-engine-file-selection-real-compose")
        rule.onNodeWithText("Episode 01.mkv").performClick()
        rule.onNodeWithText("Sample.mkv").performClick()
        assertEquals(listOf(0 to false, 2 to true), toggles)
    }

    @Test fun perFilePriorityRequiresExplicitFileReviewAndKeepsSkippedFilesUntouched() {
        val changes = mutableListOf<Pair<Int, Int>>()
        val files = listOf(
            LocalTransferFile(0, "Season 1/Feature.mkv", 1024, 0, true, priority = 4),
            LocalTransferFile(1, "Season 1/Skipped.mkv", 128, 0, false, priority = 0))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(16.dp)) {
                    LocalFileSelection(
                        files = files, busy = false, transferKey = "priority-review",
                        onFileWanted = { _, _ -> },
                        onFilePriority = { reviewed, priority ->
                            changes += reviewed.index to priority
                        })
                }
            }
        }
        rule.onNodeWithText("Priority: Normal").assertExists()
        rule.onNodeWithText("Skipped.mkv").assertExists()
        assertEquals(0, changes.size)
        rule.onNodeWithText("Priority: Normal").performClick()
        rule.onNodeWithText("Change download priority for Feature.mkv", substring = true)
            .assertExists()
        rule.onNodeWithText("High").performScrollTo().performClick()
        assertEquals(listOf(0 to 7), changes)
        // The skipped file has no priority editor, so it cannot be
        // unintentionally selected or scheduled by this control.
        rule.onNodeWithText("Priority: Normal").assertExists()
        assertEquals(1, changes.size)
    }

    @Test fun busyFilePriorityCannotBeEditedUntilInventoryIsFresh() {
        var changes = 0
        rule.setContent {
            MaterialTheme {
                LocalFileSelection(
                    files = listOf(LocalTransferFile(0, "Movie.mkv",
                        1024, 0, true, priority = 1)),
                    busy = true, transferKey = "stale-priorities",
                    onFileWanted = { _, _ -> },
                    onFilePriority = { _, _ -> changes++ })
            }
        }
        rule.onNodeWithText("Priority: Low").assertIsNotEnabled()
        assertEquals(0, changes)
    }

    @Test fun episodeFocusNeedsExplicitSecondTapAndNeverChangesWantedSelection() {
        var plans = 0
        var received: io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner.Plan? = null
        val season = listOf(
            LocalTransferFile(10, "Season/Series S01E03.mkv", 8192, 0, true, 4),
            LocalTransferFile(20, "Season/Series S01E01.mkv", 8192, 0, true, 4),
            LocalTransferFile(30, "Season/Series S01E02.mkv", 8192, 0, true, 4),
            LocalTransferFile(40, "Season/Series S01E04.mkv", 8192, 0, false, 0))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(16.dp)) {
                    LocalFileSelection(files = season, busy = false,
                        transferKey = "focus-preview",
                        onFileWanted = { _, _ -> },
                        onFocusEpisodes = { plan -> plans++; received = plan })
                }
            }
        }
        rule.onNodeWithText("Focus first unfinished episode (one time)")
            .performScrollTo().performClick()
        rule.onNodeWithText("Detected first episode: Series S01E01.mkv",
            substring = true).assertExists()
        assertEquals(0, plans)
        rule.onNodeWithText("Confirm episode focus").performScrollTo().performClick()
        assertEquals(1, plans)
        assertEquals(20, received?.firstEpisode?.index)
        assertEquals(listOf(20, 30, 10), received?.orderedEpisodes?.map { it.index })
        assertEquals(true, season[3].wanted == false)
    }

    @Test fun finishInOrderReviewReordersAndOnlyStartsOnExplicitConfirm() {
        var confirmed: Pair<io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode, List<Int>>? = null
        val season = listOf(
            LocalTransferFile(10, "Season/Series S01E03.mkv", 8192, 0, true, 4),
            LocalTransferFile(20, "Season/Series S01E01.mkv", 8192, 0, true, 4),
            LocalTransferFile(30, "Season/Series S01E02.mkv", 8192, 0, true, 4))
        val suggestion = requireNotNull(
            io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.suggest(season))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(16.dp)) {
                    FinishInOrderReview(season, suggestion.order, suggestion.source, busy = false,
                        onConfirm = { mode, order -> confirmed = mode to order }, onCancel = {})
                }
            }
        }
        rule.onNodeWithText("1. Series S01E01.mkv").assertExists()
        rule.onNodeWithText("Finish first", substring = true).performScrollTo().performClick()
        rule.onNodeWithContentDescription("Move Series S01E03.mkv earlier")
            .performScrollTo().performClick()
        assertEquals(null, confirmed)
        rule.onNodeWithText("Start Finish in Order").performScrollTo().performClick()
        assertEquals(io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode.FINISH_FIRST,
            confirmed?.first)
        assertEquals(listOf(20, 10, 30), confirmed?.second)
    }

    @Test fun sequentialPlaybackIsOfferedOnlyWhereSupportedAndExplainsItsCost() {
        var confirmed: io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode? = null
        var supported by mutableStateOf(false)
        val season = listOf(
            LocalTransferFile(10, "Season/Series S01E02.mkv", 8192, 0, true, 4),
            LocalTransferFile(20, "Season/Series S01E01.mkv", 8192, 0, true, 4))
        val suggestion = requireNotNull(
            io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.suggest(season))
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    FinishInOrderReview(season, suggestion.order, suggestion.source, busy = false,
                        onConfirm = { mode, _ -> confirmed = mode }, onCancel = {},
                        sequentialSupported = supported)
                }
            }
        }
        rule.onNodeWithText("Sequential Playback", substring = true).assertDoesNotExist()
        supported = true
        rule.waitForIdle()
        rule.onNodeWithText("less helpful to other peers", substring = true).performScrollTo().performClick()
        rule.onNodeWithText("Start Finish in Order").performScrollTo().performClick()
        assertEquals(io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK, confirmed)
    }

    @Test fun selectionPagesReachEveryFileWithoutRenderingHugeLists() {
        val selected = mutableListOf<Pair<Int, Boolean>>()
        val files = (0 until 85).map { index ->
            LocalTransferFile(index, "Archive/File %03d.txt".format(index), 100L, 0L, true)
        }
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    LocalFileSelection(files, busy = false, onFileWanted = { index, wanted ->
                        selected += index to wanted
                    }, transferKey = "fixture")
                }
            }
        }
        rule.onNodeWithText("Files page 1 of 3 (85 matching files)").assertExists()
        rule.onNodeWithText("File 040.txt").assertDoesNotExist()
        rule.onNodeWithText("Previous page").assertIsNotEnabled()
        rule.onNodeWithText("Next page").performClick()
        rule.onNodeWithText("Files page 2 of 3 (85 matching files)").assertExists()
        rule.onNodeWithTag("local-file-toggle-40").performScrollTo().performClick()
        rule.onNodeWithText("File 080.txt").assertDoesNotExist()
        rule.onNodeWithText("Next page").performScrollTo().performClick()
        rule.onNodeWithText("Files page 3 of 3 (85 matching files)").assertExists()
        rule.onNodeWithTag("local-file-toggle-84").performScrollTo().performClick()
        rule.onNodeWithText("Next page").performScrollTo().assertIsNotEnabled()
        assertEquals(listOf(40 to false, 84 to false), selected)
        // The filtered row still carries original file index 84.
        rule.onNodeWithText("Search this transfer's files").performScrollTo()
            .performTextReplacement("Flie 084.txt")
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Showing 1 of 85 file paths · filtered").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("File 040.txt").assertDoesNotExist()
        rule.onNodeWithTag("local-file-toggle-84").performScrollTo().performClick()
        assertEquals(listOf(40 to false, 84 to false, 84 to false), selected)
    }

    @Test fun speedLimitsRefuseInvalidInputAndSaveKibibytes() {
        val prefs = context.getSharedPreferences("local-engine", android.content.Context.MODE_PRIVATE)
        val before = prefs.all.toMap()
        try {
            prefs.edit().remove("download-limit").remove("upload-limit").commit()
            rule.setContent {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(16.dp)) { LocalSpeedLimits() }
                }
            }
            rule.onNodeWithText("Speed limits").assertExists()
            rule.onNodeWithText("Download").performTextReplacement("fast")
            rule.onNodeWithText("Save speed limits").assertIsNotEnabled()
            rule.onNodeWithText("Download").performTextReplacement("512")
            rule.onNodeWithText("Upload").performTextReplacement("64")
            rule.onNodeWithText("Save speed limits").assertIsEnabled()
            capture("local-engine-speed-limits-real-compose")
            rule.onNodeWithText("Save speed limits").performClick()
            // Native settings now require confirmed readback before durable save.
            // Never accept the older optimistic "Saved"/"Applied" strings.
            rule.waitUntil(10_000) {
                rule.onAllNodesWithText(
                    "Speed limits verified (if the engine is running) and saved on this device."
                ).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(512 * 1024, prefs.getInt("download-limit", -1))
            assertEquals(64 * 1024, prefs.getInt("upload-limit", -1))
        } finally {
            val editor = prefs.edit().remove("download-limit").remove("upload-limit")
            (before["download-limit"] as? Int)?.let { editor.putInt("download-limit", it) }
            (before["upload-limit"] as? Int)?.let { editor.putInt("upload-limit", it) }
            editor.commit()
            LocalEngineHolder.current()?.setRateLimits(LocalEngineHolder.rateLimitsPreferred(context))
        }
    }

    @Test fun copyReviewRendersNatively() {
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    LocalZipExtractionConfirm(
                        LocalZipExtractionPlan("Internet Archive public sample", "Movies", "Internet Archive public sample",
                            744_488_960, 3, 52_000_000_000, copy = true),
                        onConfirm = {}, onDismiss = {})
                }
            }
        }
        rule.onNodeWithText("Copy to new folder").assertIsEnabled()
        capture("local-engine-copy-review-real-compose")
    }
}
