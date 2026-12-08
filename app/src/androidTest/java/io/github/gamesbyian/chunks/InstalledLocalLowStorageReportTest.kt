package io.github.gamesbyian.chunks

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.StatFs
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.nio.file.Files
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalLowStorageReportTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun copiesRecordedNativeHoldAndExactVolumeBytes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksLowStorageReport") == "authorized" &&
            Build.HARDWARE in setOf("ranchu", "goldfish"))
        val activity = rule.activity
        val context = activity.applicationContext
        val engine = LocalEngineHolder.get(context)
        val store = LocalSpaceGuardStore(context)
        val original = store.read()
        assertEquals(emptyList<String>(), engine.completeIdentityInventory())
        assertTrue(!original.settings.enabled && original.marks.isEmpty())
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "local-storage-report").toFile()
        val source = root.resolve("storage-report-source.bin")
        val target = root.resolve("transfer-target").apply { check(mkdir()) }
        val bytes = ByteArray(65536) { (it * 17).toByte() }
        source.writeBytes(bytes)
        val privateDefinition = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(source.name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(source.name), bytes.size.toLong()) { source.inputStream() }),
            emptyList(), private = true, pieceLength = 16_384))
        val hash = privateDefinition.infoHashV1
        try {
            val freeBefore = StatFs(target.path).availableBytes
            val floor = LocalSpaceGuardPolicy.FLOORS.last()
            assertTrue(freeBefore in 128L * 1024 * 1024 until floor)
            assertTrue(engine.addStopped(privateDefinition.torrent, target) is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.DOWNLOADING }
            assertTrue(store.setSettings(LocalSpaceGuardPolicy.Settings(enabled = true, floorBytes = floor)))
            rule.runOnUiThread { LocalEngineService.start(activity) }
            val expectedMarks = mapOf(hash to LocalSpaceGuardPolicy.Mark.HELD)
            rule.waitUntil(30_000) { store.read().marks == expectedMarks && engine.status(hash)?.stopped == true }

            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
            LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.DOWNLOADS.tag))
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            press("Review low-storage report")
            val contents = hasText("Local low-storage protection", substring = true)
            rule.waitUntil(12_000) { rule.onAllNodes(contents).fetchSemanticsNodes().size == 1 }
            val displayed = rule.onNode(contents).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            val freePrefix = "Lowest recorded free space among checked locations · "
            val recorded = displayed.lineSequence().single { it.startsWith(freePrefix) }
                .removePrefix(freePrefix).removeSuffix(" bytes").toLong()
            assertTrue(recorded in 1 until floor)
            assertTrue(abs(StatFs(target.path).availableBytes - recorded) <= 64L * 1024 * 1024)
            assertTrue("Saved free-space floor · $floor bytes" in displayed.lines())
            assertTrue("Confirmed low-storage holds · 1" in displayed.lines())
            assertTrue("Unconfirmed pause requests · 0" in displayed.lines())
            assertTrue(listOf(hash, target.path, source.name).none(displayed::contains))
            rule.waitUntil(12_000) { activity.hasWindowFocus() }
            press("Copy recorded storage report")
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == displayed }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertEquals(expectedMarks, store.read().marks)
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertTrue(engine.status(hash)?.stopped == true)
            assertEquals(0L, engine.status(hash)?.payloadDownloadedBytes)
            assertArrayEquals(bytes, source.readBytes())
            press("Done reviewing storage")
            rule.waitUntil(12_000) { rule.onAllNodes(contents).fetchSemanticsNodes().isEmpty() }
        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            store.setSettings(original.settings)
            engine.removeKeepingData(hash)
            store.writeMarks(original.marks, original.lastFreeBytes)
            root.deleteRecursively()
        }
    }

}
