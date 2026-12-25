package io.github.gamesbyian.chunks

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PicturePreviewTest {
    @get:Rule val rule = createComposeRule()

    private fun png(width: Int, height: Int) = ByteArrayOutputStream().use { out ->
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }

    @Test fun picturesAreReducedAndOtherBytesGiveNothing() {
        val shown = requireNotNull(PicturePreview.decode(png(2_560, 1_000)))
        assertEquals(1_280 to 500, shown.width to shown.height)
        assertEquals(Color.RED, shown.getPixel(640, 250))
        assertEquals("a small picture is not enlarged", 3 to 2, PicturePreview.target(3, 2))
        assertNull(PicturePreview.decode("not a picture".toByteArray()))
        assertNull(PicturePreview.decode(png(40, 40).copyOf(60)))
        assertTrue(runCatching { PicturePreview.target(60_000, 60_000) }.isFailure)
        assertEquals("a 200 megapixel photo", 1_280 to 960, PicturePreview.target(16_384, 12_288, jpeg = true))
        assertTrue("others are held whole while they are reduced", runCatching { PicturePreview.target(16_384, 12_288) }.isFailure)
        assertTrue(PicturePreview.eligible("Show/Cover.JPG", 10))
        assertFalse(PicturePreview.eligible("cover.jpg", PicturePreview.MAX_BYTES + 1L))
        assertFalse(PicturePreview.eligible("cover.svg", 10))
    }

    @Test fun aMappedPictureIsReadAgainAndMustStillMatchBeforeItIsShown() {
        val image = png(64, 32)
        var answer: ByteArray? = null
        val digest = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        val file = MappingCheck.Found("Show/cover.png", MappedTree.Node("cover", "cover.png", false, image.size.toLong(), "content://x/cover", null), digest)
        assertTrue(file.pictureEligible() && !file.mediaEligible())
        rule.setContent { ChunksTheme { MappedMediaReview(file, DetailCopyOwner("studio") { true }, {}) { _, _ ->
            answer?.let { bytes -> object : io.github.gamesbyian.chunks.media.inspection.MediaByteSource {
                override val size = bytes.size.toLong()
                override fun read(offset: Long, length: Int) = bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
            } }
        } } }
        assertEquals(0, rule.onAllNodesWithTag("picture-preview").fetchSemanticsNodes().size)
        answer = image
        rule.onNodeWithText("Read and compare file").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("picture-preview").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("picture-preview").assertIsDisplayed()
    }
}
