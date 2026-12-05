package io.github.gamesbyian.chunks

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
        LocalWatchedFolder(context).forget()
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
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
            LazyComposeActions.activateOnce(rule, hasText("Downloads & storage") and hasClickAction())
            LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.watch_folder.choose"))

            val device = UiDevice.getInstance(instrumentation)
            val roots = By.res(Pattern.compile(".*:id/roots_list"))
            if (device.findObject(roots) == null) {
                requireNotNull(device.wait(Until.findObject(By.desc("Show roots")), 15_000L)) {
                    "Android system folder chooser did not show its roots action"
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
}
