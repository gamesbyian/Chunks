package io.github.gamesbyian.chunks.visual

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.Checkbox
import io.github.gamesbyian.chunks.RadioButton
import io.github.gamesbyian.chunks.ChunkedProgressBar
import io.github.gamesbyian.chunks.ChunksProgressStyle
import io.github.gamesbyian.chunks.MouldedShapes
import io.github.gamesbyian.chunks.ChunksBanner
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.ChunksTone
import io.github.gamesbyian.chunks.LocalFileSelection
import io.github.gamesbyian.chunks.LocalStoragePanel
import io.github.gamesbyian.chunks.model.DeviceSpaceSnapshot
import io.github.gamesbyian.chunks.model.LocalFolderInventory
import io.github.gamesbyian.chunks.LocalTransferCard
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.StatusPill
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** JVM render of shared components for comparison with reference sheet 05. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h1600dp-xxhdpi")
class ChunksComponentRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun status(name: String, state: LocalTransferState, stopped: Boolean, ppm: Int,
                       peers: Int, error: String? = null) =
        LocalTransferStatus("c".repeat(40), name, state, stopped = stopped, progressPpm = ppm,
            wantedBytes = 38_600_000_000, doneBytes = 38_600_000_000L * ppm / 1_000_000,
            payloadDownloadedBytes = 0, payloadUploadedBytes = 1_400_000, peers = peers,
            savePath = "/storage/emulated/0/Download/Chunks", error = error,
            downloadPayloadRateBytesPerSecond = if (!stopped && ppm < 1_000_000) 5_280_000 else 0)

    @Test fun componentSheet() {
        rule.setContent {
            ChunksTheme { androidx.compose.material3.Surface {
                Column(Modifier.fillMaxWidth().background(ChunksColors.Background).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusPill("Downloading", ChunksTone.ACTIVE)
                        StatusPill("Sharing", ChunksTone.COMPLETE)
                        StatusPill("Stopped", ChunksTone.PAUSED)
                        StatusPill("Error", ChunksTone.ERROR)
                        StatusPill("Unknown", ChunksTone.INACTIVE)
                    }
                    for ((tone, value) in listOf(ChunksTone.ACTIVE to 0.68f, ChunksTone.PAUSED to 0.58f,
                            ChunksTone.COMPLETE to 1f, ChunksTone.ERROR to 0.2f, ChunksTone.INACTIVE to 0f))
                        ChunkedProgressBar(value, Modifier.fillMaxWidth(), tone = tone)
                    // Observed chunks of different widths, one still growing; the same as last known; finished.
                    val seen = listOf(120_000, 180_000, 420_000, 500_000)
                    ChunkedProgressBar(0.53f, Modifier.fillMaxWidth(), chunkEnds = seen)
                    ChunkedProgressBar(0.53f, Modifier.fillMaxWidth(), chunkEnds = seen, fresh = false)
                    ChunkedProgressBar(1f, Modifier.fillMaxWidth(), tone = ChunksTone.COMPLETE, chunkEnds = seen + 790_000 + 1_000_000)
                    LocalTransferCard(status("Our Planet S01 (2160p)", LocalTransferState.DOWNLOADING, false, 320_000, 42),
                        busy = false, onToggle = {}, onRemove = {})
                    LocalTransferCard(status("Creative Assets Collection", LocalTransferState.SEEDING, false, 1_000_000, 18),
                        busy = false, onToggle = {}, onRemove = {})
                    LocalTransferCard(status("Sci Fi Pack (2024)", LocalTransferState.DOWNLOADING, true, 580_000, 0),
                        busy = false, onToggle = {}, onRemove = {})
                    ChunksBanner("Connection unsuccessful", "Login rejected. Check the username/password for this rTorrent instance.", ChunksTone.ERROR)
                    ChunksBanner("Large download", "This torrent is larger than the free space reported for this folder.", ChunksTone.PAUSED)
                    Text("End of sheet")
                }
            } }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/components.png")
    }

    @Test fun cachedChoiceGeometryRepaintsAndKeepsNativeSemantics() {
        var checked by mutableStateOf(false)
        var selected by mutableStateOf(false)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.background(ChunksColors.Background)) {
                    Checkbox("fixture-check", checked, { checked = it }, Modifier.testTag("choice-check"))
                    RadioButton("fixture-radio", selected, { selected = !selected }, Modifier.testTag("choice-radio"))
                }
            }
        }
        val check = rule.onNodeWithTag("choice-check").assertIsOff()
        val radio = rule.onNodeWithTag("choice-radio")
        fun center(node: androidx.compose.ui.test.SemanticsNodeInteraction): Color =
            node.captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
        val blankCheck = center(check)
        val blankRadio = center(radio)
        check.performClick().assertIsOn()
        radio.performClick().assertIsSelected()
        assertTrue(center(check) != blankCheck)
        assertTrue(center(radio) != blankRadio)
        check.performClick().assertIsOff()
        radio.performClick().assertIsNotSelected()
        // Capture the silhouettes after any interaction feedback has faded.
        // The platform ripple fades in real time, which Compose's test clock does not drive, so wait
        // for both faces to return to their blank colour. A face that stays marked times out here.
        rule.waitUntil(10_000) {
            rule.mainClock.advanceTimeBy(100)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            center(check) == blankCheck && center(radio) == blankRadio
        }
    }

    /** Each transfer's own outline: narrow, card and Details sizes, from empty to complete, in both themes. */
    @Test fun progressBarsDark() = progressBars(io.github.gamesbyian.chunks.AppTheme.DARK)
    @Test fun progressBarsLight() = progressBars(io.github.gamesbyian.chunks.AppTheme.LIGHT)

    private fun progressBars(theme: io.github.gamesbyian.chunks.AppTheme) {
        rule.setContent {
            Column {
                ChunksTheme(theme) {
                    Column(Modifier.fillMaxWidth().background(ChunksColors.Surface).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val seen = listOf(120_000, 180_000, 420_000, 500_000)
                        val done = seen + 790_000 + 1_000_000
                        listOf(0f, .03f, .53f, .53f, .995f, 1f, 1f).forEachIndexed { at, value ->
                            androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                val ends = if (at == 2 || at == 6) (if (value == 1f) done else seen) else emptyList()
                                val tone = if (value == 1f) ChunksTone.COMPLETE else ChunksTone.ACTIVE
                                ChunkedProgressBar(value, Modifier.weight(1f), tone = tone, chunkEnds = ends, shape = MouldedShapes.seed("narrow$at"))
                                ChunkedProgressBar(value, Modifier.weight(3f), tone = tone, chunkEnds = ends, shape = MouldedShapes.seed("wide$at"))
                            }
                        }
                        ChunkedProgressBar(.53f, Modifier.fillMaxWidth(), height = ChunksProgressStyle.DetailHeight, chunkEnds = seen, shape = 5)
                        ChunkedProgressBar(1f, Modifier.fillMaxWidth(), tone = ChunksTone.COMPLETE, height = ChunksProgressStyle.DetailHeight, chunkEnds = done, shape = 9)
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/progress-bars-${theme.name.lowercase()}.png")
    }

    @Test fun advancingProgressRepaintsTheFilledChunks() {
        val fill = Color(0xffbd35dd)
        var progress by mutableFloatStateOf(.25f)
        rule.setContent {
            ChunksTheme {
                ChunkedProgressBar(progress, Modifier.testTag("live-progress"), activeColor = fill,
                    chunkEnds = listOf(150_000, 500_000))
            }
        }
        val bar = rule.onNodeWithTag("live-progress")
        fun filledOnCenterline(): Int {
            val pixels = bar.captureToImage().toPixelMap()
            return (0 until pixels.width).count { pixels[it, pixels.height / 2] == fill }
        }
        val before = filledOnCenterline()
        rule.runOnIdle { progress = .75f }
        assertTrue(before > 0)
        assertTrue(filledOnCenterline() > 2 * before)
    }

    @Test fun fileRows() {
        val files = listOf(
            LocalTransferFile(0, "The Wanderer/The.Wanderer.2024.mkv", 8_400_000_000, 5_712_000_000, true),
            LocalTransferFile(1, "The Wanderer/Sample.mkv", 542_000_000, 542_000_000, true),
            LocalTransferFile(2, "The Wanderer/Soundtrack/01 Theme.flac", 42_000_000, 0, true),
            LocalTransferFile(3, "The Wanderer/Poster.jpg", 2_000_000, 0, false),
            LocalTransferFile(4, "The Wanderer/Extras.zip", 1_200_000_000, 0, true),
            LocalTransferFile(5, "The Wanderer/Subtitles/en.srt", 80_000, 80_000, true))
        rule.setContent {
            ChunksTheme { androidx.compose.material3.Surface {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LocalFileSelection(files, busy = false, transferKey = "render",
                        onFilePriority = { _, _ -> }, onFileWanted = { _, _ -> })
                }
            } }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/file-rows.png")
    }

    @Test fun storagePanel() {
        rule.setContent {
            ChunksTheme { androidx.compose.material3.Surface {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    LocalStoragePanel(readSpace = { DeviceSpaceSnapshot(512_000_000_000, 212_000_000_000, false) },
                        readFolder = { LocalFolderInventory(38_600_000_000, 156, true) })
                }
            } }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/storage.png")
    }
}
