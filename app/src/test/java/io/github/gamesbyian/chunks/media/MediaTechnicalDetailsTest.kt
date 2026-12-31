package io.github.gamesbyian.chunks.media

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.LocalCompletedMediaFiles
import io.github.gamesbyian.chunks.LocalMediaReadPort
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector
import io.github.gamesbyian.chunks.media.ui.LocalMediaInspectionPicker
import io.github.gamesbyian.chunks.media.ui.MediaTechnicalDetails
import io.github.gamesbyian.chunks.media.ui.mediaFilenameReviewText
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h900dp-xxhdpi")
class MediaTechnicalDetailsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temp = TemporaryFolder()
    private val mkv = javaClass.classLoader!!.getResource("media-fixtures/embedded/tracks.mkv")!!.readBytes()

    @Test fun filenameReviewKeepsFilenameTagsAndCheckedVideoFactsSeparate() {
        val path = "Series/Serie.Cafe\u0301.1x01.1080p.x265.mkv"
        val media = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(mkv)))
        val lines = mediaFilenameReviewText(path, media).lines()
        assertEquals("File name · $path", lines[0])
        assertEquals("Filename tags · 1080p, x265", lines[1])
        assertEquals("Video 1 header · H.264 · 320×180", lines[2])
        assertTrue("Suggested file name · Series/Serie.Cafe\u0301.s01e01.1080p.x265.mkv" in lines)
    }

    @Test fun nothingIsReadUntilInspectIsTappedThenTracksShow() {
        var opens = 0
        rule.setContent { ChunksTheme { Surface { Column(Modifier.background(ChunksColors.Background).padding(12.dp)) {
            MediaTechnicalDetails("Show.S01E01.mkv", { opens++; ByteArrayMediaByteSource(mkv) })
        } } } }
        assertEquals(0, opens)
        rule.onNodeWithText("Inspect media").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Show 5 tracks").assertExists() }.isSuccess }
        rule.onNodeWithText("Show 5 tracks").performClick()
        rule.onRoot().captureRoboImage("build/chunks-visual/media-technical-details.png")
        rule.onNodeWithText("2. Audio — AAC · stereo", substring = true).assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/media-technical-details.png")
        assertEquals(1, opens)
    }

    @Test fun previewFrameIsDecodedOnlyOnRequestAndPrefersAnInformativeFrame() {
        var opens = 0
        val times = mutableListOf<Long>()
        val black = android.graphics.Bitmap.createBitmap(64, 36, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLACK) }
        val scene = android.graphics.Bitmap.createBitmap(64, 36, android.graphics.Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until 64) for (y in 0 until 36) setPixel(x, y, android.graphics.Color.rgb(x * 4, y * 7, 128)) }
        val discarded = ConcurrentLinkedQueue<android.graphics.Bitmap>()
        val grabber = object : VideoPreviewFrame.FrameGrabber {
            override fun grab(data: android.media.MediaDataSource, atUs: Long): android.graphics.Bitmap {
                val head = ByteArray(16)
                assertEquals(16, data.readAt(0, head, 0, 16))
                times += atUs
                return if (times.size == 1) black else scene
            }

            override fun discard(frame: android.graphics.Bitmap) {
                discarded.add(frame)
            }
        }
        rule.setContent { ChunksTheme { Surface { Column(Modifier.verticalScroll(rememberScrollState()).background(ChunksColors.Background).padding(12.dp)) {
            MediaTechnicalDetails("Show.S01E01.mkv", { opens++; ByteArrayMediaByteSource(mkv) }, previewGrabber = grabber)
        } } } }
        rule.onNodeWithText("Inspect media").performClick()
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Generate preview").assertExists() }.isSuccess }
        assertTrue("No frame is decoded before the request", times.isEmpty())
        rule.onNodeWithText("Generate preview").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Frame at", substring = true).assertExists() }.isSuccess }
        assertEquals("The black first frame is skipped", 2, times.size)
        assertEquals(listOf(black), discarded.toList())
        rule.onNodeWithText("does not prove the file is complete", substring = true).assertExists()
        assertEquals(2, opens)
    }

    @Test fun selectedTimeMakesOneBoundedRequestAndDropsARevokedResult() {
        val times = mutableListOf<Long>()
        val bytes = ByteArrayMediaByteSource(mkv)
        val source = object : io.github.gamesbyian.chunks.media.inspection.MediaByteSource by bytes {
            override fun read(offset: Long, length: Int): ByteArray = error("Use the decoder-owned buffer")
        }
        val black = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
        val grabber = VideoPreviewFrame.FrameGrabber { data, atUs ->
            times += atUs
            val target = ByteArray(13) { 9 }
            assertEquals(8, data.readAt(data.size - 8, target, 2, 8))
            assertEquals(mkv.takeLast(8), target.slice(2..9))
            assertEquals(listOf<Byte>(9, 9, 9, 9, 9), target.take(2) + target.takeLast(3))
            black
        }
        val result = requireNotNull(VideoPreviewFrame.generate(source, 60_000, { true }, grabber, 59_999))
        assertEquals(59_999L, result.atMs)
        assertEquals(8L, result.bytesRead)
        for (time in listOf(-1L, 60_000L, Long.MAX_VALUE))
            assertEquals(null, VideoPreviewFrame.generate(source, 60_000, { true }, grabber, time))
        assertEquals(listOf(59_999_000L), times)
        var live = true
        val revoked = VideoPreviewFrame.FrameGrabber { _, _ -> live = false; black }
        assertEquals(null, VideoPreviewFrame.generate(source, 60_000, { live }, revoked, 0))
    }

    @Test fun previewRespectsItsReadBudgetAndRevocation() {
        val huge = object : io.github.gamesbyian.chunks.media.inspection.MediaByteSource {
            override val size = 1L shl 33
            override fun read(offset: Long, length: Int) = ByteArray(length)
        }
        val greedy = io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.FrameGrabber { data, _ ->
            val buf = ByteArray(1 shl 20); var pos = 0L
            while (data.readAt(pos, buf, 0, buf.size) > 0) pos += buf.size // throws once the budget is spent
            android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        }
        assertEquals(null, io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.generate(huge, 60_000, { true }, greedy))
        var calls = 0
        val counting = io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.FrameGrabber { _, _ -> calls++; null }
        assertEquals(null, io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.generate(huge, 60_000, { false }, counting))
        assertEquals("Nothing is decoded once reading is no longer allowed", 0, calls)
        assertEquals(listOf(6_000L, 15_000L, 30_000L), io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.times(60_000))
    }

    @Test fun chapterTitlesAndMillisecondBoundariesAppearOnlyAfterExpanding() {
        val chapters = javaClass.classLoader!!.getResource("media-fixtures/embedded/chapters.mkv")!!.readBytes()
        rule.setContent { ChunksTheme { MediaTechnicalDetails("chapters.mkv", { ByteArrayMediaByteSource(chapters) }) } }
        rule.onNodeWithText("Show 2 chapters").assertDoesNotExist()
        rule.onNodeWithText("Inspect media").performClick()
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Show 2 chapters").assertExists() }.isSuccess }
        rule.onNodeWithText("Show 2 chapters").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("0:00 – 0:00.200 · Ouverture café").assertExists()
        rule.onNodeWithText("0:00.200 – 0:00.450 · Second movement").assertExists()
        rule.onNodeWithText("Hide chapters").performClick()
        rule.onNodeWithText("0:00.200 – 0:00.450 · Second movement").assertDoesNotExist()
    }

    @Test fun colourFactsAppearInTheSelectedFilesTrackDetails() {
        val pq = javaClass.classLoader!!.getResource("media-fixtures/embedded/pq-colour.mkv")!!.readBytes()
        rule.setContent { ChunksTheme { MediaTechnicalDetails("pq-colour.mkv", { ByteArrayMediaByteSource(pq) }) } }
        rule.onNodeWithText("PQ transfer", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Inspect media").performClick()
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Show 1 tracks").assertExists() }.isSuccess }
        rule.onNodeWithText("Show 1 tracks").performClick()
        rule.onNodeWithText("PQ transfer (SMPTE ST 2084)", substring = true).assertExists()
        rule.onNodeWithText("BT.2020 primaries", substring = true).assertExists()
        rule.onNodeWithText("bits per channel", substring = true).assertDoesNotExist()
    }

    @Test fun mediaPickerReadsOnlyTheChosenCompletedPathAndRetiresThePreviousResult() {
        val root = temp.newFolder("same-media-basenames")
        val paths = listOf("Disc A/video.mkv", "Disc B/video.mkv")
        val chapters = javaClass.classLoader!!.getResource("media-fixtures/embedded/chapters.mkv")!!.readBytes()
        val files = listOf(mkv, chapters).mapIndexed { index, bytes ->
            File(root, paths[index]).apply { parentFile.mkdirs(); writeBytes(bytes) }
            LocalTransferFile(index, paths[index], bytes.size.toLong(), bytes.size.toLong(), true)
        }
        val opened = ConcurrentLinkedQueue<String>()
        val reads = object : LocalMediaReadPort by HostMediaReadPort {
            override fun <T> withPinned(path: File, block: (LocalMediaReadPort.Pinned) -> T): T {
                opened += path.relativeTo(root).path
                return HostMediaReadPort.withPinned(path, block)
            }
        }
        val local = LocalCompletedMediaFiles(root.path, files, reads)
        rule.setContent { ChunksTheme { LocalMediaInspectionPicker(local, readAllowed = { true }) } }
        rule.onNodeWithText("Inspect media").assertDoesNotExist()
        rule.onNodeWithText("Choose file for media details").performClick()
        rule.onNodeWithText(paths[1]).performClick()
        assertEquals(emptyList<String>(), opened.toList())
        rule.onNodeWithText("Inspect media").performClick()
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithText("Show 2 chapters").assertExists() }.isSuccess
        }
        assertEquals(setOf(paths[1]), opened.toSet())

        rule.onNodeWithText("Choose file for media details").performClick()
        rule.onNodeWithText(paths[0]).performClick()
        rule.onNodeWithText("Show 2 chapters").assertDoesNotExist()
        rule.onNodeWithText("Inspect media").assertExists()
        assertEquals(setOf(paths[1]), opened.toSet())
    }

    @Test fun unreadableFileSaysUnavailable() {
        rule.setContent { ChunksTheme { MediaTechnicalDetails("x.bin", { ByteArrayMediaByteSource(ByteArray(100)) }) } }
        rule.onNodeWithText("Inspect media").performClick()
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Technical details unavailable for this file.").assertExists() }.isSuccess }
        rule.onNodeWithText("Try again").assertExists()
    }
}
