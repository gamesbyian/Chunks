package io.github.gamesbyian.chunks

import android.app.job.JobScheduler
import android.content.ClipboardManager
import android.content.Intent
import android.provider.DocumentsContract
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.File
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
    private val reviewedName = "Cafe\u0301 雪.torrent"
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
        val document = File(directory, reviewedName).apply { writeBytes(torrent.torrent) }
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
            LazyComposeActions.activateOnce(rule, hasText("Select watched folder text") and hasClickAction())
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            LazyComposeActions.activateOnce(rule, hasText("Copy file name") and hasClickAction())
            rule.waitUntil(5_000) {
                clipboard.primaryClip?.getItemAt(0)?.text?.toString() == reviewedName
            }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            scenario.onActivity {
                assertNull(ViewModelProvider(it)[LocalAddAttemptOwner::class.java].reviewedTorrent.value)
            }
            assertNull(LocalEngineHolder.current()?.status(torrent.infoHashV1))
            LazyComposeActions.activateOnce(rule, hasText("Done") and hasClickAction())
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
        val picker = DebugFixtureFolderPicker(
            folderName, listOf(reviewedName, "Before.torrent", "Ignore.txt"), "watched"
        )
        fun activityFocused(): Boolean {
            var focused = false
            scenario.onActivity { focused = it.hasWindowFocus() }
            return focused
        }
        picker.requireForeground("before-navigation", ::activityFocused)
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
        LazyComposeActions.activateOnce(rule, hasText("Downloads & storage") and hasClickAction())
        picker.requireForeground("before-launch", ::activityFocused)
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.watch_folder.choose"))
        picker.choose()
    }
}
