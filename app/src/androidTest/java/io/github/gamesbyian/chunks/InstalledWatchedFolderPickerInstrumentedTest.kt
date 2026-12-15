package io.github.gamesbyian.chunks

import android.app.job.JobScheduler
import android.content.ClipboardManager
import android.content.Intent
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual DocumentsUI selection with a local debug DocumentsProvider. */
@RunWith(AndroidJUnit4::class)
class InstalledWatchedFolderPickerInstrumentedTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val folderName = "Watched fixture ${UUID.randomUUID().toString().take(8)}"
    private val reviewedName = "Cafe\u0301 雪.torrent"
    private val directory get() = File(FixtureDocumentsProvider.baseDir(context), folderName)
    private val tree get() = DocumentsContract.buildTreeDocumentUri(
        FixtureDocumentsProvider.authority(context), "root/$folderName")
    private val scheduler get() = context.getSystemService(JobScheduler::class.java)
    private var ownsDirectory = false

    private enum class Stage(val label: String) {
        PREPARED("prepared"), ACTIVITY("activity"), NAVIGATED("navigated"), PICKER_LAUNCHED("picker-launched"),
        GRANT_CONFIRMED("grant-confirmed"), SELECTION_READ("selection-read"),
        GRANT_VERIFIED("grant-verified"), SCAN_DISPATCHED("scan-dispatched"),
        SELECT_TEXT_DISPATCHED("select-text-dispatched"), COPY_DISPATCHED("copy-dispatched"),
        COPY_VERIFIED("copy-verified"), DONE_DISPATCHED("done-dispatched"),
        REVIEW_DISPATCHED("review-dispatched"), REVIEW_VERIFIED("review-verified"),
        RETIRING("retiring"), RETIRED("retired")
    }

    private enum class PickerCase(val label: String) {
        REVIEW("review"), REVOCATION("revocation")
    }

    private fun record(stage: Stage) {
        Log.i(ForegroundFocusWitness.TAG, "CHUNKS_SAFE_DIAG watched-fixture stage=${stage.label}")
    }

    @Before fun createOwnedFixture() {
        assertNull("The previous fixture must retire its selection first", LocalWatchedFolder(context).selected())
        assertNull("The previous fixture must retire its job first",
            scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID))
        assertTrue("Create this case's unique provider folder", directory.mkdirs())
        ownsDirectory = true
        record(Stage.PREPARED)
    }

    @After fun cleanFixture() {
        if (!ownsDirectory) return
        record(Stage.RETIRING)
        val store = LocalWatchedFolder(context)
        val selected = store.selected()
        if (selected == tree) {
            assertTrue("Retire this case's watched-folder selection", store.forget())
            assertTrue("Synchronize the retired selection with Android", LocalWatchedFolderBackground.sync(context, store))
        } else {
            assertNull("An unexpected watched-folder selection must be preserved", selected)
        }
        val jobId = LocalWatchedFolderBackground.JOB_ID
        val device = UiDevice.getInstance(instrumentation)
        val absentJob = Regex("unknown\\([A-Za-z0-9]+/jid$jobId\\)")
        rule.waitUntil(10_000) {
            scheduler.getPendingJob(jobId) == null &&
                scheduledCheckState(device, jobId).lineSequence().any { absentJob.matches(it.trim()) }
        }
        AndroidTreeReadGrants.releaseUnused(context, tree)
        assertNull("No owned selection remains after cleanup", store.selected())
        assertFalse("The exact provider grant must be gone",
            context.contentResolver.persistedUriPermissions.any { it.uri == tree })
        assertTrue("Delete only this case's provider folder", directory.deleteRecursively())
        assertFalse("The owned provider folder must be gone", directory.exists())
        record(Stage.RETIRED)
    }

    @Test fun selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview() {
        val data = "Disposable watched-folder picker witness".toByteArray()
        val originalName = "chunks-watched-picker.bin"
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            originalName, listOf(TorrentMetainfoBuilder.Entry(listOf(originalName), data.size.toLong()) {
                data.inputStream()
            }), trackerTiers = emptyList(), pieceLength = 16 * 1024))
        val document = File(directory, reviewedName).apply { writeBytes(torrent.torrent) }
        File(directory, "Ignore.txt").writeText("This is not a .torrent.")
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            chooseFixtureFolder(scenario, PickerCase.REVIEW)

            rule.waitUntil(15_000) { LocalWatchedFolder(context).selected() == tree }
            record(Stage.SELECTION_READ)
            val grant = context.contentResolver.persistedUriPermissions.single { it.uri == tree }
            assertTrue(grant.isReadPermission)
            assertFalse(grant.isWritePermission)
            record(Stage.GRANT_VERIFIED)
            assertNull(LocalEngineHolder.current()?.status(torrent.infoHashV1))

            LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.watch_folder.scan"))
            record(Stage.SCAN_DISPATCHED)
            LazyComposeActions.activateOnce(rule, hasText("Select watched folder text") and hasClickAction())
            record(Stage.SELECT_TEXT_DISPATCHED)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            // Compose can expose the action before its separate dialog window has input focus.
            atPickerBoundary(scenario, PickerCase.REVIEW, "before-copy") {
                var activity: MainActivity? = null
                scenario.onActivity { activity = it }
                rule.awaitClipboardDialogFocus(requireNotNull(activity), UiDevice.getInstance(instrumentation))
            }
            LazyComposeActions.activateOnce(rule, hasText("Copy file name") and hasClickAction())
            record(Stage.COPY_DISPATCHED)
            atPickerBoundary(scenario, PickerCase.REVIEW, "copy-readback") {
                rule.waitUntil(5_000) {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() == reviewedName
                }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            }
            record(Stage.COPY_VERIFIED)
            scenario.onActivity {
                assertNull(ViewModelProvider(it)[LocalAddAttemptOwner::class.java].reviewedTorrent.value)
            }
            assertNull(LocalEngineHolder.current()?.status(torrent.infoHashV1))
            LazyComposeActions.activateOnce(rule, hasText("Done") and hasClickAction())
            record(Stage.DONE_DISPATCHED)
            val review = hasText("Review ${document.name} in Add") and hasClickAction()
            LazyComposeActions.activateOnce(rule, review)
            record(Stage.REVIEW_DISPATCHED)
            rule.waitUntil(15_000) {
                var correct = false
                scenario.onActivity {
                    correct = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                        .reviewedTorrent.value?.preview?.infoHashV1 == torrent.infoHashV1
                }
                correct
            }
            scenario.onActivity {
                val owner = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                val pending = requireNotNull(owner.reviewedTorrent.value)
                assertEquals(originalName, pending.preview.name)
                assertNull(pending.originalDocument)
                assertNull(owner.session.attemptedTicket)
            }
            assertNull(LocalEngineHolder.current()?.status(torrent.infoHashV1))
            assertArrayEquals(torrent.torrent, document.readBytes())
            record(Stage.REVIEW_VERIFIED)
        }
    }

    @Test fun androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation() {
        val store = LocalWatchedFolder(context)
        val existing = File(directory, "Before.torrent").apply { writeText("existing fixture bytes") }
        val jobId = LocalWatchedFolderBackground.JOB_ID
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            chooseFixtureFolder(scenario, PickerCase.REVOCATION)
            rule.waitUntil(15_000) { store.selected() == tree }
            record(Stage.SELECTION_READ)
            assertNull(scheduler.getPendingJob(jobId))
            LazyComposeActions.activateOnce(rule, hasText("Check folder in background") and hasClickAction())
            rule.waitUntil(15_000) { scheduler.getPendingJob(jobId)?.isPersisted == true }
            runScheduledCheck(jobId)
            rule.waitUntil(15_000) { store.backgroundStatus(tree).checked == true }
            assertEquals(0, store.backgroundStatus(tree).waiting)
            val device = UiDevice.getInstance(instrumentation)
            rule.waitUntil(10_000) { !Regex("\\bactive\\b").containsMatchIn(scheduledCheckState(device, jobId)) }

            // A list-only check finds a document candidate without opening or parsing its contents.
            val added = File(directory, "After.torrent").apply { writeText("new fixture bytes") }
            runScheduledCheck(jobId)
            rule.waitUntil(15_000) { store.backgroundStatus(tree).waiting == 1 }
            LazyComposeActions.activateOnce(rule, hasText("Stop background folder checks") and hasClickAction())
            rule.waitUntil(15_000) { scheduler.getPendingJob(jobId) == null }
            assertFalse(store.backgroundStatus(tree).enabled)
            assertTrue(AndroidTreeReadGrants.hasRead(context, tree))
            assertEquals("existing fixture bytes", existing.readText())
            assertEquals("new fixture bytes", added.readText())
            scenario.onActivity {
                val owner = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                assertNull(owner.reviewedTorrent.value)
                assertNull(owner.session.attemptedTicket)
            }
        }
    }

    private fun scheduledCheckState(device: UiDevice, jobId: Int): String =
        device.executeShellCommand("cmd jobscheduler get-job-state -u current ${context.packageName} $jobId").trim()

    private fun runScheduledCheck(jobId: Int) {
        val output = UiDevice.getInstance(instrumentation)
            .executeShellCommand("cmd jobscheduler run -f -u current ${context.packageName} $jobId")
        assertTrue("Android did not start the scheduled watched-folder check", output.contains("Running job"))
    }

    private fun atPickerBoundary(
        scenario: ActivityScenario<MainActivity>, case: PickerCase, boundary: String, action: () -> Unit
    ) {
        try {
            action()
        } catch (failure: Throwable) {
            runCatching {
                val lifecycle = runCatching { scenario.state.name }.getOrDefault("unavailable")
                val owner = runCatching {
                    var activity: MainActivity? = null
                    scenario.onActivity { activity = it }
                    rule.installedFocusOwnerFields(requireNotNull(activity), UiDevice.getInstance(instrumentation))
                }.getOrDefault(
                    "attached=unavailable focused=unavailable otherFocused=unavailable wm=unavailable input=unavailable"
                )
                Log.i(ForegroundFocusWitness.TAG,
                    "CHUNKS_SAFE_DIAG watched-picker-focus-owner case=${case.label} stage=$boundary " +
                        "lifecycle=$lifecycle $owner")
            }
            throw failure
        }
    }

    private fun chooseFixtureFolder(scenario: ActivityScenario<MainActivity>, case: PickerCase) {
        record(Stage.ACTIVITY)
        val picker = DebugFixtureFolderPicker(
            folderName, listOf(reviewedName, "Before.torrent", "Ignore.txt"), "watched"
        )
        fun activityFocused(): Boolean {
            var focused = false
            scenario.onActivity { focused = it.hasWindowFocus() }
            return focused
        }
        fun requirePickerForeground(boundary: String) = atPickerBoundary(scenario, case, boundary) {
            picker.requireForeground(boundary, ::activityFocused)
        }
        requirePickerForeground("before-navigation")
        val options = hasTestTag(ChunksSemantics.FOOTER_OPTIONS)
        val ready = hasClickAction() and isEnabled()
        val optionsTimeoutMillis = 30_000L
        val optionsDeadline = SystemClock.elapsedRealtime() + optionsTimeoutMillis
        // Activity focus can become true before Compose has attached the footer.
        rule.waitUntil(optionsTimeoutMillis) {
            val node = rule.onAllNodes(options).fetchSemanticsNodes(atLeastOneRootRequired = false).singleOrNull()
            node != null && ready.matches(node)
        }
        LazyComposeActions.activateOnce(rule, options,
            timeoutMillis = (optionsDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L),
            scrollToTarget = false)
        LazyComposeActions.activateOnce(rule, hasText("Downloads & storage") and hasClickAction())
        record(Stage.NAVIGATED)
        requirePickerForeground("before-launch")
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.watch_folder.choose"))
        record(Stage.PICKER_LAUNCHED)
        picker.choose()
        record(Stage.GRANT_CONFIRMED)
    }
}
