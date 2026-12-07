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
import androidx.test.uiautomator.StaleObjectException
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
        val device = UiDevice.getInstance(instrumentation)
        var launcherWaitClicked = false
        fun recoverKnownLauncherOnce() {
            if (launcherWaitClicked) return
            val launcher = device.findObject(By.text("Pixel Launcher isn't responding"))
            val wait = if (launcher != null) device.findObject(By.text("Wait")) else null
            if (wait != null) {
                launcherWaitClicked = true
                wait.click()
            }
        }
        fun activityFocused(): Boolean {
            var focused = false
            scenario.onActivity { focused = it.hasWindowFocus() }
            return focused
        }
        // Accessibility can navigate an unfocused Activity. Demand genuine
        // focus before navigation as well as before the single picker launch.
        // Match the existing #1974 external Pixel Launcher recovery exactly;
        // never dismiss an unknown dialog, app ANR or permission prompt.
        fun requireForeground(stage: String) {
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            var nextProbeAt = 0L
            while (!activityFocused() && SystemClock.elapsedRealtime() < deadline) {
                val now = SystemClock.elapsedRealtime()
                if (!launcherWaitClicked && now >= nextProbeAt) {
                    nextProbeAt = now + 500L
                    recoverKnownLauncherOnce()
                }
                SystemClock.sleep(100)
            }
            if (!activityFocused()) {
                pickerWitness(device, stage, launcherWaitClicked)
                error("Chunks did not acquire window focus for the system folder chooser")
            }
        }
        requireForeground("before-navigation")
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
        LazyComposeActions.activateOnce(rule, hasText("Downloads & storage") and hasClickAction())
        requireForeground("before-launch")
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.watch_folder.choose"))

        val roots = By.res(Pattern.compile(".*:id/roots_list"))
        val showRoots = By.desc("Show roots")
        val toolbar = By.res(Pattern.compile(".*:id/toolbar"))
        fun pickerForeground() = device.currentPackageName in
            setOf("com.android.documentsui", "com.google.android.documentsui")
        // DocumentsUI can close a restored drawer after the first visible
        // frame. Only dispatch the provider navigation once, but permit
        // bounded drawer opening when the real Show roots action is visible
        // and the drawer is absent on successive observations.
        val providerDeadline = SystemClock.elapsedRealtime() + 25_000L
        var selectedProvider = false
        var folderAlreadyOpen = false
        var drawerOpens = 0
        var nextOpenAt = 0L
        var closedSince = 0L
        while (!selectedProvider && SystemClock.elapsedRealtime() < providerDeadline) {
            val now = SystemClock.elapsedRealtime()
            if (!pickerForeground()) {
                recoverKnownLauncherOnce()
                closedSince = 0L
                SystemClock.sleep(100)
                continue
            }
            val drawer = device.findObject(roots)
            if (drawer != null) {
                closedSince = 0L
                val row = try {
                    drawer.findObject(By.text("Chunks debug fixture"))
                } catch (_: StaleObjectException) {
                    null
                }
                if (row != null) {
                    // An uncertain provider click remains a failure.
                    row.click()
                    selectedProvider = true
                    continue
                }
            } else {
                // An actual picker can restore the last visited provider or
                // directory. Do not force a redundant trip through roots.
                // The exact returned tree and persisted read-only grant are
                // still independently asserted in both caller journeys.
                val bar = device.findObject(toolbar)
                val atFolder = try {
                    bar?.findObject(By.text(folderName)) != null &&
                        device.findObject(By.text(Pattern.compile("(?i)^use this folder$"))) != null
                } catch (_: StaleObjectException) { false }
                val atRoot = try {
                    bar?.findObject(By.text("Chunks debug fixture")) != null &&
                        device.findObject(By.text(folderName)) != null
                } catch (_: StaleObjectException) { false }
                if (atFolder || atRoot) {
                    folderAlreadyOpen = atFolder
                    selectedProvider = true
                    continue
                }
                if (closedSince == 0L) closedSince = now
                if (now - closedSince >= 500L && now >= nextOpenAt && drawerOpens < 2) {
                    val action = device.findObject(showRoots)
                    if (action != null && device.findObject(roots) == null) {
                        action.click()
                        drawerOpens++
                        nextOpenAt = now + 2_000L
                        closedSince = 0L
                    }
                }
            }
            SystemClock.sleep(100)
        }
        if (!selectedProvider) {
            folderWitness(device, "provider-row", roots, drawerOpens, launcherWaitClicked)
            error("The local fixture provider was absent from the Android folder chooser drawer")
        }
        if (!folderAlreadyOpen) {
            requireNotNull(device.wait(Until.findObject(By.text(folderName)), 15_000L)) {
                folderWitness(device, "folder-row", roots, drawerOpens, launcherWaitClicked)
                "The exact fixture folder was absent from its provider"
            }.click()
        }
        requireNotNull(device.wait(Until.findObject(By.text(Pattern.compile("(?i)^use this folder$"))), 15_000L)) {
            "Android did not offer the selected folder"
        }.click()
        requireNotNull(device.wait(Until.findObject(By.text(Pattern.compile("(?i)^allow$"))), 15_000L)) {
            "Android did not ask for confirmation of this folder grant"
        }.click()
    }

    // Only coarse fixture-specific state is exported. Never dump provider
    // rows, document names, paths, URIs or the accessibility hierarchy.
    private fun folderWitness(
        device: UiDevice, stage: String, roots: androidx.test.uiautomator.BySelector,
        drawerOpens: Int, launcherWaitClicked: Boolean,
    ) {
        val providerRow = try {
            val uri = DocumentsContract.buildChildDocumentsUri(FixtureDocumentsProvider.authority(context), "root")
            val id = DocumentsContract.Document.COLUMN_DOCUMENT_ID
            val mime = DocumentsContract.Document.COLUMN_MIME_TYPE
            context.contentResolver.query(uri, arrayOf(id, mime), null, null, null)?.use { rows ->
                var present = false
                while (rows.moveToNext()) {
                    if (rows.getString(0) == "root/$folderName" &&
                        rows.getString(1) == DocumentsContract.Document.MIME_TYPE_DIR) present = true
                }
                if (present) "present" else "absent"
            } ?: "unavailable"
        } catch (_: Exception) {
            "unavailable"
        }
        val surface = when (device.currentPackageName) {
            "com.android.documentsui", "com.google.android.documentsui" -> "documents-ui"
            "com.google.android.apps.nexuslauncher", "com.android.launcher3" -> "launcher"
            "com.android.systemui" -> "system-ui"
            "android" -> "framework"
            "com.android.permissioncontroller", "com.google.android.permissioncontroller" -> "permission-controller"
            context.packageName -> "chunks"
            null -> "unavailable"
            else -> "other"
        }
        val showRootsVisible = device.findObject(By.desc("Show roots")) != null
        val drawerOpen = device.findObject(roots) != null
        val folderVisible = device.findObject(By.text(folderName)) != null
        val childVisible = listOf("Review this file.torrent", "Before.torrent", "Ignore.txt").any {
            device.findObject(By.text(it)) != null
        }
        val launcherAnr = device.findObject(By.text("Pixel Launcher isn't responding")) != null
        Log.i("ChunksFocusWitness", "CHUNKS_SAFE_DIAG watched-root stage=$stage providerRow=$providerRow " +
            "drawerOpen=$drawerOpen folderVisible=$folderVisible childVisible=$childVisible drawerOpens=$drawerOpens " +
            "surface=$surface showRootsVisible=$showRootsVisible launcherAnr=$launcherAnr waitClicked=$launcherWaitClicked")
    }

    private fun pickerWitness(device: UiDevice, stage: String, launcherWaitClicked: Boolean) {
        val surface = when (device.currentPackageName) {
            "com.android.documentsui", "com.google.android.documentsui" -> "documents-ui"
            "com.google.android.apps.nexuslauncher", "com.android.launcher3" -> "launcher"
            context.packageName -> "chunks"
            else -> "other"
        }
        val launcherAnr = device.findObject(By.text("Pixel Launcher isn't responding")) != null
        Log.i("ChunksFocusWitness", "CHUNKS_SAFE_DIAG watched-picker stage=$stage surface=$surface " +
            "launcherAnr=$launcherAnr waitClicked=$launcherWaitClicked")
    }
}
