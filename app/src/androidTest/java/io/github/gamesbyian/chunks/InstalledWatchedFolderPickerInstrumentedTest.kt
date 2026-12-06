package io.github.gamesbyian.chunks

import android.app.job.JobScheduler
import android.content.Intent
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.File
import java.util.regex.Pattern
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual DocumentsUI selection with a local debug DocumentsProvider. */
@RunWith(AndroidJUnit4::class)
class InstalledWatchedFolderPickerInstrumentedTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val folderName = "Watched folder picker fixture"
    private val directory get() = File(FixtureDocumentsProvider.baseDir(context), folderName)

    @After fun cleanFixture() {
        val store = LocalWatchedFolder(context)
        store.forget()
        LocalWatchedFolderBackground.sync(context, store)
        directory.deleteRecursively()
    }

    @Test fun selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview() {
        assertTrue(LocalWatchedFolder(context).forget())
        assertTrue(directory.isDirectory || directory.mkdirs())
        val data = "Disposable watched-folder picker witness".toByteArray()
        val originalName = "chunks-watched-picker.bin"
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            originalName, listOf(TorrentMetainfoBuilder.Entry(listOf(originalName), data.size.toLong()) {
                data.inputStream()
            }), trackerTiers = emptyList(), pieceLength = 16 * 1024))
        val document = File(directory, "Review this file.torrent").apply { writeBytes(torrent.torrent) }
        File(directory, "Ignore.txt").writeText("This is not a .torrent.")
        val tree = DocumentsContract.buildTreeDocumentUri(
            FixtureDocumentsProvider.authority(context), "root/$folderName")

        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            chooseFixtureFolder(scenario)

            rule.waitUntil(15_000) { LocalWatchedFolder(context).selected() == tree }
            val grant = context.contentResolver.persistedUriPermissions.single { it.uri == tree }
            assertTrue(grant.isReadPermission)
            assertFalse(grant.isWritePermission)
            assertNull(LocalEngineHolder.current()?.status(torrent.infoHashV1))

            LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.watch_folder.scan"))
            val review = hasText("Review ${document.name} in Add") and hasClickAction()
            LazyComposeActions.activateOnce(rule, review)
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
        }
    }

    @Test fun androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation() {
        val store = LocalWatchedFolder(context)
        assertTrue(store.forget())
        assertTrue(directory.isDirectory || directory.mkdirs())
        val existing = File(directory, "Before.torrent").apply { writeText("existing fixture bytes") }
        val tree = DocumentsContract.buildTreeDocumentUri(
            FixtureDocumentsProvider.authority(context), "root/$folderName")
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val jobId = LocalWatchedFolderBackground.JOB_ID
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            chooseFixtureFolder(scenario)
            rule.waitUntil(15_000) { store.selected() == tree }
            assertNull(scheduler.getPendingJob(jobId))
            LazyComposeActions.activateOnce(rule, hasText("Check folder in background") and hasClickAction())
            rule.waitUntil(15_000) { scheduler.getPendingJob(jobId)?.isPersisted == true }
            runScheduledCheck(jobId)
            rule.waitUntil(15_000) { store.backgroundStatus(tree).checked == true }
            assertEquals(0, store.backgroundStatus(tree).waiting)
            val device = UiDevice.getInstance(instrumentation)
            rule.waitUntil(10_000) {
                val state = device.executeShellCommand("cmd jobscheduler get-job-state -u current ${context.packageName} $jobId")
                Regex("\\bactive\\b").find(state) == null
            }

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

    private fun runScheduledCheck(jobId: Int) {
        val output = UiDevice.getInstance(instrumentation)
            .executeShellCommand("cmd jobscheduler run -f -u current ${context.packageName} $jobId")
        assertTrue("Android did not start the scheduled watched-folder check", output.contains("Running job"))
    }

    private fun chooseFixtureFolder(scenario: ActivityScenario<MainActivity>) {
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
        LazyComposeActions.activateOnce(rule, hasText("Downloads & storage") and hasClickAction())
        val device = UiDevice.getInstance(instrumentation)
        fun activityFocused(): Boolean {
            var focused = false
            scenario.onActivity { focused = it.hasWindowFocus() }
            return focused
        }
        val focusDeadline = SystemClock.elapsedRealtime() + 15_000L
        while (!activityFocused() && SystemClock.elapsedRealtime() < focusDeadline) SystemClock.sleep(100)
        if (!activityFocused()) {
            pickerWitness(device, stage = "before-launch")
            error("Chunks did not acquire window focus before the system folder chooser")
        }
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.watch_folder.choose"))

        val roots = By.res(Pattern.compile(".*:id/roots_list"))
        val showRoots = By.desc("Show roots")
        // DocumentsUI restores the drawer state asynchronously. Wait for either
        // the drawer itself or the action that opens it after a cold launch.
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        while (SystemClock.elapsedRealtime() < deadline &&
            device.findObject(roots) == null && device.findObject(showRoots) == null) {
            SystemClock.sleep(100)
        }
        if (device.findObject(roots) == null) {
            requireNotNull(device.findObject(showRoots)) {
                pickerWitness(device, stage = "roots")
                "Android system folder chooser roots were unavailable"
            }.click()
            assertNotNull("Android folder chooser roots must be open",
                device.wait(Until.findObject(roots), 15_000L))
        }
        requireNotNull(device.wait(Until.findObject(By.text("Chunks debug fixture")), 15_000L)) {
            "The local fixture provider was absent from Android folder chooser"
        }.click()
        requireNotNull(device.wait(Until.findObject(By.text(folderName)), 15_000L)) {
            "The exact fixture folder was absent from its provider"
        }.click()
        requireNotNull(device.wait(Until.findObject(By.text(Pattern.compile("(?i)^use this folder$"))), 15_000L)) {
            "Android did not offer the selected folder"
        }.click()
        requireNotNull(device.wait(Until.findObject(By.text(Pattern.compile("(?i)^allow$"))), 15_000L)) {
            "Android did not ask for confirmation of this folder grant"
        }.click()
    }

    private fun pickerWitness(device: UiDevice, stage: String) {
        val surface = when (device.currentPackageName) {
            "com.android.documentsui", "com.google.android.documentsui" -> "documents-ui"
            context.packageName -> "chunks"
            else -> "other"
        }
        Log.i("ChunksFocusWitness", "CHUNKS_SAFE_DIAG watched-picker stage=$stage surface=$surface")
    }
}
