package io.github.gamesbyian.chunks.exports

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.FixtureFileProvider
import io.github.gamesbyian.chunks.NativeSettingsGroup
import io.github.gamesbyian.chunks.SettingsReportInput
import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.PortableSetup
import io.github.gamesbyian.chunks.PortableSetupPanel
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.snapshots.SnapshotDocumentReaderV1
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** F10.13: the owner-approved Save file action. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w480dp-h1800dp")
class SaveFileTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val resolver get() = ApplicationProvider.getApplicationContext<Context>().contentResolver
    private val bytes = byteArrayOf(1, 2, 3)

    private fun uri(file: File) = Uri.parse("content://save.test${file.path}")
    private lateinit var provider: FixtureFileProvider
    @Before fun setUpProvider() { provider = Robolectric.setupContentProvider(FixtureFileProvider::class.java, "save.test") }

    @Test fun snapshotStreamsFromTheChosenDocumentWithoutWriting() {
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-12-30T09:00:00Z",
            SnapshotManifestV1.Source.RTORRENT, listOf(
                SnapshotManifestV1.Item("7".repeat(40), "Fixture", SnapshotManifestV1.Recovery.INVENTORY)))
        val encoded = SnapshotManifestV1.encode(manifest, emptyMap())
        val file = temp.newFile("snapshot.chunksnap").apply { writeBytes(encoded) }
        provider.beforeWrite = { error("Snapshot inspection is read-only") }
        val verified = kotlinx.coroutines.runBlocking { SnapshotDocumentReaderV1.inspect(resolver, uri(file)) }
        assertEquals(manifest, verified.manifest)
        assertArrayEquals(encoded, file.readBytes())
    }

    @Test fun onlyAnEmptyFileIsWrittenToAndEveryProblemIsTold() {
        val fresh = temp.newFile("fresh")
        assertNull(SaveFile.write(resolver, uri(fresh), bytes))
        assertArrayEquals(bytes, fresh.readBytes())
        val taken = temp.newFile("taken").apply { writeText("mine") }
        assertNotNull(SaveFile.write(resolver, uri(taken), bytes))
        assertEquals("mine", taken.readText())
        assertNotNull(SaveFile.write(resolver, uri(temp.newFile("refuses")), bytes))
        assertNotNull(SaveFile.write(resolver, uri(File(temp.root, "missing")), bytes))
        assertNotNull(SaveFile.write(resolver, Uri.fromFile(fresh), bytes))
    }

    @Test fun providerSizeIsReadByNameBeforeWritingAnEmptyStream() {
        val file = temp.newFile("reported-nonempty")
        provider.metadata = {
            android.database.MatrixCursor(arrayOf("extra", android.provider.OpenableColumns.SIZE)).apply {
                addRow(arrayOf(0, 7L))
            }
        }
        assertNotNull(SaveFile.write(resolver, uri(file), bytes))
        assertEquals(0L, file.length())
    }

    @Test fun aChangedTruncatedOrLongerReadbackIsNeverReportedSaved() {
        val original = ByteArray(20_000) { it.toByte() }
        val mismatches = listOf(
            original.copyOf().also { it[15_000] = 0 },
            original.copyOf(original.size - 1),
            original.copyOf(original.size + 1)
        )
        for ((index, mismatch) in mismatches.withIndex()) {
            val file = temp.newFile("changed-$index")
            provider.beforeRead = { if (it.length() == original.size.toLong()) it.writeBytes(mismatch) }
            assertEquals("The file does not hold what was written. Delete it and try again.",
                SaveFile.write(resolver, uri(file), original))
        }
    }

    @Test fun portableSetupReopensTheSelectedDocumentWithoutWriting() {
        val entry = PortableSetup.Entry(RemoteBackendKind.DELUGE, "Home", "https://d.example.com/json")
        val contents = PortableSetup.exportPlan(listOf(entry)).document().toString(2)
        val fixture = temp.newFile("portable.json").apply { writeText(contents) }
        provider.beforeWrite = { error("A portable review only opens its source for reading") }
        val parsed = kotlinx.coroutines.runBlocking { PortableSetup.readDocument(resolver, uri(fixture)) }
        assertEquals(PortableSetup.Parsed.Ok(listOf(entry), 0), parsed)
        assertEquals(contents, fixture.readText())
    }

    @Test fun nativeReportsReadOnlyTheSelectedAsciiDocument() {
        val values = mapOf(Client.QBITTORRENT_QUEUE to mapOf("downloads" to 3L))
        val report = NativeSettingsGroup.encode("qBittorrent", values).replace("\n", "\r\n")
        val fixture = temp.newFile("native-report.txt").apply { writeText(report) }
        provider.beforeWrite = { error("Native settings import is read-only") }
        kotlinx.coroutines.runBlocking {
            suspend fun read() = SettingsReportInput.readDocument(resolver, uri(fixture)) {
                NativeSettingsGroup.decode("qBittorrent", it)
            }
            assertEquals(values, read())
            assertEquals(report, fixture.readText())
            fixture.writeText("non-ASCII report: é")
            assertNull(read())
        }
    }

    @Test fun aSetupIsSavedWhereThePersonChoosesAndCancellingIsTold() {
        val entry = PortableSetup.Entry(RemoteBackendKind.DELUGE, "Home", "https://d.example.com/json")
        rule.setContent { PortableSetupPanel(listOf(entry), true) { _, _ -> } }
        rule.onNodeWithTag("chunks.connections.portable_setup.export").performClick()
        fun answer(result: Int, data: Intent?) {
            rule.onNodeWithTag("chunks.connections.portable_setup.save_file").performClick()
            rule.waitForIdle()
            val asked = shadowOf(rule.activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, asked.intent.action)
            assertEquals("chunks-setup.json", asked.intent.getStringExtra(Intent.EXTRA_TITLE))
            assertEquals("cloud places are offered too", false, asked.intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
            rule.runOnUiThread { shadowOf(rule.activity).receiveResult(asked.intent, result, data) }
            rule.waitForIdle()
            rule.runOnUiThread {
                assertFalse(rule.activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_CANCELED, null))
            }
        }
        answer(Activity.RESULT_CANCELED, null)
        rule.onNodeWithText("Not saved.").assertIsDisplayed()
        val file = temp.newFile("chosen.json")
        answer(Activity.RESULT_OK, Intent().setData(uri(file)))
        settle()
        rule.onNodeWithText("Saved and checked.").assertIsDisplayed()
        assertEquals(PortableSetup.exportPlan(listOf(entry)).document().toString(2), file.readText())
    }

    private fun settle() {
        val deadline = System.nanoTime() + 10_000_000_000
        while (SaveFile.outcome?.finished != true && System.nanoTime() < deadline) {
            rule.waitForIdle(); shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20)
        }
    }

    @Test fun aNewActivityStillSavesTheFileThatWasAskedFor() {
        rule.runOnUiThread { SaveFile.start(rule.activity, "a.txt", "text/plain", bytes) }
        val request = shadowOf(rule.activity).nextStartedActivityForResult.requestCode
        val old = rule.activity
        rule.activityRule.scenario.recreate()
        assertNotSame(old, rule.activity)
        val file = temp.newFile("a.txt")
        rule.runOnUiThread {
            rule.activity.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent().setData(uri(file)))
            SaveFile.reattach(rule.activity)
        }
        settle()
        assertEquals("Saved and checked.", SaveFile.outcome?.text)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun aSecondRequestNeverChangesTheFileThatIsWaitingForAPlace() {
        val mine = bytes.copyOf()
        rule.runOnUiThread {
            SaveFile.start(rule.activity, "a.bin", "text/plain", mine)
            SaveFile.start(rule.activity, "b.bin", "text/plain", byteArrayOf(9))
        }
        assertEquals("b.bin", SaveFile.outcome?.name)
        assertEquals(false, SaveFile.outcome?.saved)
        mine.fill(0)
        val asked = shadowOf(rule.activity).nextStartedActivityForResult
        assertEquals("a.bin", asked.intent.getStringExtra(Intent.EXTRA_TITLE))
        assertNull(shadowOf(rule.activity).nextStartedActivityForResult)
        val file = temp.newFile("a.bin")
        rule.runOnUiThread { shadowOf(rule.activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(uri(file))) }
        settle()
        assertEquals("a.bin", SaveFile.outcome?.name)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun aLateResultFromAReplacedPickerCannotSaveTheNextExport() {
        rule.runOnUiThread { SaveFile.start(rule.activity, "first.bin", "text/plain", bytes) }
        val old = rule.activity
        val firstRequest = shadowOf(old).nextStartedActivityForResult.requestCode
        rule.activityRule.scenario.recreate()
        assertTrue(old.isDestroyed)

        val firstDestination = temp.newFile("first.bin")
        val nextDestination = temp.newFile("second.bin")
        val nextBytes = byteArrayOf(9)
        rule.runOnUiThread { SaveFile.start(rule.activity, "second.bin", "text/plain", nextBytes) }
        val nextRequest = shadowOf(rule.activity).nextStartedActivityForResult.requestCode
        rule.runOnUiThread {
            rule.activity.activityResultRegistry.dispatchResult(
                firstRequest, Activity.RESULT_OK, Intent().setData(uri(firstDestination))
            )
        }
        rule.waitForIdle()
        assertEquals(false, SaveFile.outcome?.finished)
        assertEquals(0L, firstDestination.length())

        rule.runOnUiThread {
            rule.activity.activityResultRegistry.dispatchResult(
                nextRequest, Activity.RESULT_OK, Intent().setData(uri(nextDestination))
            )
        }
        settle()
        assertEquals(true, SaveFile.outcome?.saved)
        assertEquals(0L, firstDestination.length())
        assertArrayEquals(nextBytes, nextDestination.readBytes())
    }

    @Test fun oneRequestOwnsTheSaveUntilProviderWriteAndReadbackFinish() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.beforeWrite = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val file = temp.newFile("first.bin")
        rule.runOnUiThread { SaveFile.start(rule.activity, "first.bin", "text/plain", bytes) }
        val asked = shadowOf(rule.activity).nextStartedActivityForResult
        rule.runOnUiThread {
            shadowOf(rule.activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(uri(file)))
        }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Save should reach the provider after the picker answers", entered.await(5, TimeUnit.SECONDS))
            rule.runOnUiThread { SaveFile.start(rule.activity, "second.bin", "text/plain", byteArrayOf(9)) }
            assertNull(shadowOf(rule.activity).nextStartedActivityForResult)
            assertEquals("second.bin", SaveFile.outcome?.name)
            assertEquals(false, SaveFile.outcome?.saved)
        } finally {
            release.countDown()
        }
        val deadline = System.nanoTime() + 10_000_000_000
        while (SaveFile.outcome?.name != "first.bin" && System.nanoTime() < deadline) {
            rule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals("first.bin", SaveFile.outcome?.name)
        assertEquals(true, SaveFile.outcome?.saved)
        assertArrayEquals(bytes, file.readBytes())
    }
}
