package io.github.gamesbyian.chunks.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.AppTheme
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.TransferCoreSummary
import io.github.gamesbyian.chunks.media.ui.MediaMetadataSummary
import io.github.gamesbyian.chunks.media.ui.TransferMediaArtwork
import io.github.gamesbyian.chunks.media.ui.repeatsTitle
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The top of Details: name, media line, its panel, bar. Renders go to build/chunks-visual/identity-*.png. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h1400dp-xhdpi")
class DetailsMediaIdentityTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val synopsis = "A contract killer, after being diagnosed with a fast-moving form of dementia, is presented with an opportunity to " +
        "redeem himself by saving the life of his estranged adult son. But to do so, he must race against the police closing in on him " +
        "as well as the ticking clock of his own rapidly deteriorating mind."
    private val movie = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "1"), MediaKind.MOVIE, "Knox Goes Away", 2024,
        attribution = MediaAttribution("TMDB", "TMDB", null), genres = listOf("Crime", "Thriller"), overview = synopsis)
    private var name by mutableStateOf("Knox Goes Away")

    private fun image(width: Int, height: Int): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
        Canvas(it).drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), 0xFF1B2A6B.toInt(),
            0xFFE3A82F.toInt(), Shader.TileMode.CLAMP) })
    }

    private fun show(match: MediaCandidate? = movie, banner: Boolean = false, cover: Boolean = false, theme: AppTheme = AppTheme.DARK,
                     text: Float = 1f, direction: LayoutDirection = LayoutDirection.Ltr) {
        val key = MediaTransferKey("local|" + "ab".repeat(20))
        val poster = if (cover || banner) image(260, 390) else null
        val state = TransferMediaUiState(key, MediaRecognizer.recognize("Knox.Goes.Away.2024.1080p.mkv"),
            assignment = match?.let { TransferMediaAssignment(key, MediaAssignmentState.CHOSEN_BY_USER, it) },
            artwork = poster, poster = poster, banner = if (banner) image(1280, 400) else null)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, text), LocalLayoutDirection provides direction) {
                ChunksTheme(theme) { Surface(Modifier.fillMaxSize(), color = ChunksColors.Surface) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                        MediaMetadataSummary(state, artwork = { TransferMediaArtwork(state, 72.dp, Modifier.testTag("art"), description = "Art",
                            width = if (cover) 320.dp else 480.dp, height = 480.dp) },
                            visibleName = name, summary = { media ->
                                TransferCoreSummary(row(), EnvironmentHue.BLUE, "Seedbox", fresh = true, reserveTitle = false,
                                    nameClient = true, belowTitle = media) { Text(name, Modifier.testTag("name")) }
                            })
                        Text("Below", Modifier.testTag("below"))
                    }
                } }
            }
        }
        rule.waitForIdle()
    }

    private fun row() = UnifiedTransferObservation(key = UnifiedTransferKey.of(EnvironmentId("seedbox"), "ab".repeat(20)), displayName = name,
        originalName = "Knox.Goes.Away.2024.1080p.mkv", sizeBytes = 4_000_000_000, progressPpm = 620_000, started = true,
        downloadBytesPerSecond = 3_400_000, uploadBytesPerSecond = 12_000, peers = 4, hasError = false)

    private fun tagged(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun said(text: String) = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    /** Name, type and year, tab, panel, bar: one below the other, closed and open, and closed again. */
    private fun opensAboveTheBar(render: String, art: Boolean) {
        val picture = if (art) tagged("art") else null
        val closed = tagged("combined-card-progress")
        fun order() {
            assertTrue(said("Movie · 2024").top >= tagged("name").bottom - 1f)
            assertTrue(tagged(ChunksSemantics.DETAILS_MEDIA).bottom <= tagged("combined-card-progress").top + 1f)
        }
        order()
        assertEquals("the title is said once", 1, rule.onAllNodesWithText("Knox Goes Away").fetchSemanticsNodes().size)
        rule.onRoot().captureRoboImage("build/chunks-visual/identity-$render-closed.png")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MEDIA).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitForIdle()
        order()
        val panel = tagged("media-details-panel")
        assertEquals("joined to its tab", tagged(ChunksSemantics.DETAILS_MEDIA).bottom, panel.top, 1.5f)
        assertTrue(panel.bottom <= tagged("combined-card-progress").top + 1f)
        assertTrue(tagged("combined-card-progress").bottom <= tagged("below").top)
        assertEquals("the picture stays", picture, if (art) tagged("art") else null)
        rule.onNodeWithText(synopsis).performScrollTo()
        rule.onNodeWithText("Chosen by you").assertDoesNotExist()
        rule.onRoot().captureRoboImage("build/chunks-visual/identity-$render-open.png")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MEDIA).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(closed.top, tagged("combined-card-progress").top, 1f)
    }

    @Test fun besideACover() { show(cover = true); opensAboveTheBar("cover", true) }
    @Test fun besideACoverInLight() { show(cover = true, theme = AppTheme.LIGHT); opensAboveTheBar("cover-light", true) }
    @Test fun underABanner() { show(banner = true); opensAboveTheBar("banner", false) }
    @Test fun besideCategoryArt() { show(theme = AppTheme.LIGHT); opensAboveTheBar("noart", true) }
    @Test fun rightToLeft() { show(cover = true, direction = LayoutDirection.Rtl); opensAboveTheBar("rtl", true) }
    @Test @Config(sdk = [35], qualifiers = "w320dp-h1400dp-xhdpi") fun narrowWithLargeText() {
        show(cover = true, text = 2f); opensAboveTheBar("large", true)
    }

    @Test fun anUnidentifiedTransferSaysSoAboveItsBar() {
        show(match = null)
        assertTrue(said("Movie · 2024 · Not identified").bottom <= tagged("combined-card-progress").top)
        rule.onRoot().captureRoboImage("build/chunks-visual/identity-unidentified.png")
    }

    @Test fun anotherNameBringsTheIdentifiedTitleBackWhileDetailsIsOpen() {
        show()
        name = "Saturday film"
        rule.waitForIdle()
        assertTrue(said("Knox Goes Away").top >= tagged("name").bottom - 1f)
        assertTrue(said("Knox Goes Away").bottom <= tagged("combined-card-progress").top)
        name = "knox goes away (2024)"
        rule.waitForIdle()
        rule.onNodeWithText("Knox Goes Away").assertDoesNotExist()
        rule.onNodeWithText("Movie · 2024").assertExists()
    }

    @Test fun onlyTheSameTitleIsLeftOut() {
        for (same in listOf("Knox Goes Away", "knox goes away", "KNOX  GOES AWAY", "Knox Goes Away (2024)", "Knox.Goes.Away.2024",
            "Knox Goes Away - 2024", "Knox\u00a0Goes Away", "\uff2bnox Goes Away")) assertTrue(same, repeatsTitle(same, "Knox Goes Away", 2024))
        for (other in listOf("Knox Goes Away 2", "Knox Goes Away (2023)", "Knox", "Goes Away Knox", "Knox Goes Away Extended Edition",
            "Knox Goes Away S01E02", "Knox Goes Away 2024 1080p", "Knox no se va", "")) assertFalse(other, repeatsTitle(other, "Knox Goes Away", 2024))
        assertTrue(repeatsTitle("Spider Man", "Spider-Man", null))
        assertTrue(repeatsTitle("Ocean\u2019s Eleven", "Ocean's Eleven", 2001))
        assertTrue("composed and decomposed", repeatsTitle("Ame\u0301lie", "Am\u00e9lie", 2001))
        assertFalse("an accent is worth showing", repeatsTitle("Amelie", "Am\u00e9lie", 2001))
        assertFalse(repeatsTitle("Blade Runner", "Blade Runner 2049", 2017))
        assertTrue(repeatsTitle("Blade Runner 2049", "Blade Runner 2049", 2017))
        assertFalse(repeatsTitle("Knox Goes Away 2024", "Knox Goes Away", null))
        assertFalse(repeatsTitle("???", "!!!", null))
        assertFalse(repeatsTitle("C", "C++", null))
    }
}
