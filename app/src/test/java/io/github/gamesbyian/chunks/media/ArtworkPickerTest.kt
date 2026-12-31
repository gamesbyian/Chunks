package io.github.gamesbyian.chunks.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.media.artwork.ArtworkDiskCache
import io.github.gamesbyian.chunks.media.artwork.ArtworkRepository
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import io.github.gamesbyian.chunks.media.ui.ArtworkPickerDialog
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The one-step picker, and artwork from a likely match that is never called an identification. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class ArtworkPickerTest {
    @get:Rule val rule = createComposeRule()
    private val clock = FakeClock()
    private var settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
    private val dir: File = Files.createTempDirectory("picker").toFile()
    private val key = MediaTransferKey.of(UnifiedTransferKey.of(EnvironmentId("local"), "d".repeat(40)))

    /** Distinct pictures: every image has its own pattern, so only true duplicates look alike. */
    private fun picture(seed: Int, w: Int = 200, h: Int = 300): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
        val canvas = Canvas(b)
        val random = java.util.Random(seed.toLong())
        for (y in 0 until 8) for (x in 0 until 9) canvas.drawRect(x * w / 9f, y * h / 8f, (x + 1) * w / 9f, (y + 1) * h / 8f,
            Paint().apply { color = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) })
    }
    private fun bytes(b: Bitmap) = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    private val http = FakeMediaHttp()
    private val tv = TvMazeProvider()
    private fun controller() = TransferMediaController(
        MediaEnrichmentService(listOf(tv), http, FileMediaQueryCache(File(dir, "q.json")), { clock.now }, clock::sleep),
        ArtworkRepository(http, ArtworkDiskCache(File(dir, "art")), hostPolicyFor = { tv.info.artworkHostPolicy }, memoryBytes = 8_000_000),
        { FileTransferMediaAssignmentStore(File(dir, "assign.json")) }, { settings }, { MediaNetworkState(true, false) },
        CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now },
        pickerDispatcher = Dispatchers.Unconfined)

    private fun url(name: String) = "https://static.tvmaze.com/uploads/images/original_untouched/1/$name.jpg"
    private fun art(name: String, role: ArtworkRole = ArtworkRole.POSTER, w: Int = 200, h: Int = 300) = ArtworkCandidate("tvmaze", url(name), role, w, h)
    private fun serve(name: String, b: Bitmap) = http.onBytes("/$name.jpg", bytes(b), headers = mapOf("Content-Type" to "image/png"))
    private fun show(id: String, vararg images: ArtworkCandidate) = MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", id), MediaKind.TV_SERIES,
        "Babylon 5", 1994, artwork = images.toList(), attribution = MediaAttribution("TVmaze", "CC BY-SA", null))

    @Test fun thumbnailSignatureDoesNotReleaseAnAlreadySmallBitmap() {
        val bitmap = Bitmap.createBitmap(9, 8, Bitmap.Config.ARGB_8888)
        for (y in 0 until 8) for (x in 0 until 9) {
            bitmap.setPixel(x, y, if (x % 2 == 0) Color.WHITE else Color.BLACK)
        }

        assertEquals(0xAAAAAAAAAAAAAAAAuL.toLong(), ArtworkPicker.lookOf(bitmap))
        assertFalse(bitmap.isRecycled)
        assertEquals(Color.WHITE, bitmap.getPixel(0, 0))
        bitmap.recycle()
    }

    @Test fun openingFillsTheGridAndOnlyUseThisImageChangesAnything() {
        serve("a", picture(1)); serve("b", picture(2)); serve("same", picture(2)); serve("w", picture(3, 640, 360))
        val c = controller()
        val flow = c.observe(key, "Babylon.5.S01E01.mkv")
        c.choose(key, show("475", art("a"), art("b"), art("same"), art("w", ArtworkRole.BANNER, 640, 360), art("gone")))
        val before = flow.value.assignment
        val picker = c.openArtworkPicker(key)
        val state = picker.state.value
        assertEquals("one press fills it, without the duplicate or the missing one", listOf(url("a"), url("b")), state.images.filterNot { it.wide }.map { it.id })
        assertEquals(listOf(url("w")), state.images.filter { it.wide }.map { it.id })
        assertFalse(state.loading)
        assertFalse("nothing chosen yet", state.usable)
        assertFalse(runBlocking { c.applyPicker(picker) })
        picker.choose(ArtworkPickerChoice.Image(url("b")))
        c.closeArtworkPicker(picker)
        assertEquals("leaving changes nothing", before, flow.value.assignment)
        val again = c.openArtworkPicker(key)
        again.choose(ArtworkPickerChoice.Image(url("b")))
        assertTrue(runBlocking { c.applyPicker(again) })
        assertEquals(url("b"), flow.value.assignment!!.userArtwork?.url)
        assertNull("the wide image is its own choice", flow.value.assignment!!.userBannerUrl)
        val wide = c.openArtworkPicker(key)
        wide.choose(ArtworkPickerChoice.Image(url("w")))
        assertTrue(runBlocking { c.applyPicker(wide) })
        assertEquals(url("w"), flow.value.assignment!!.userBannerUrl)
        assertEquals("and leaves the list image alone", url("b"), flow.value.assignment!!.userArtwork?.url)
    }

    @Test fun builtInArtThenAutomaticKeepsTheIdentificationAPersonMade() {
        serve("a", picture(1))
        val c = controller()
        val flow = c.observe(key, "Babylon.5.S01E01.mkv")
        c.choose(key, show("475", art("a")))
        fun apply(choice: ArtworkPickerChoice) {
            val picker = c.openArtworkPicker(key)
            picker.choose(choice)
            assertTrue(runBlocking { c.applyPicker(picker) })
        }
        apply(ArtworkPickerChoice.BuiltIn(MediaKind.TV_SERIES))
        assertEquals(MediaAssignmentState.CATEGORY_ART_BY_USER, flow.value.assignment!!.state)
        apply(ArtworkPickerChoice.Automatic)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, flow.value.assignment!!.state)
        assertEquals("475", flow.value.assignment!!.match!!.ref.externalId)
        assertNull(flow.value.assignment!!.categoryOverride)
    }

    @Test fun lookingUpAgainKeepsAnImagePickedForAProbableMatch() {
        val mine = art("mine")
        val store = FileTransferMediaAssignmentStore(File(dir, "assign.json"))
        store.put(TransferMediaAssignment(key, MediaAssignmentState.SUGGESTED, match = show("475", art("a")),
            suggestions = listOf(show("475", art("a"))), userArtwork = mine))
        http.on("api.tvmaze.com", body = "[]")
        val c = controller()
        val flow = c.observe(key, "Babylon.5.S01E01.mkv")
        c.lookup(key)
        assertFalse(flow.value.busy)
        assertTrue("the provider was really asked", http.requests.any { "api.tvmaze.com" in it.toString() })
        assertEquals(mine.url, FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(key)!!.userArtwork?.url)
    }

    @Test fun savedImagesStayChoosableWhenLookupIsOffAndTheReasonIsSaid() {
        serve("a", picture(1))
        val c = controller()
        c.observe(key, "Babylon.5.S01E01.mkv")
        c.choose(key, show("475", art("a")))
        c.closeArtworkPicker(c.openArtworkPicker(key))
        settings = settings.copy(onlineLookupConsent = false)
        val before = http.requests.size
        val picker = c.openArtworkPicker(key)
        assertEquals(listOf(url("a")), picker.state.value.images.map { it.id })
        assertNotNull(picker.state.value.limit)
        assertEquals(before, http.requests.size)
    }

    @Test fun sameTitleAndYearShowsTheLikelierFilmsArtWithoutCallingItIdentified() {
        fun film(id: String, score: Double, overview: String?, vararg images: ArtworkCandidate) = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", id),
            MediaKind.MOVIE, "The Odyssey", 2026, overview = overview, artwork = images.toList(), providerScore = score,
            attribution = MediaAttribution("TMDB", "TMDB", null))
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "The Odyssey", 2026) as MediaQueryDecision.Allowed).query
        val main = film("1368337", 0.9, "Odysseus sails home after the Trojan War, and his voyage costs him nearly everything.", art("a"))
        val small = film("999001", 0.05, "A student short about a bus journey across an unnamed town one evening.", art("b"))
        val m = MediaCandidateMatcher.match(q, listOf(small, main)) as MediaMatchDecision.Ambiguous
        assertEquals("1368337", m.probable!!.candidate.ref.externalId)
        assertEquals("both stay on offer", 2, m.ranked.size)
        // Neither leads: nothing is picked for the person.
        assertNull((MediaCandidateMatcher.match(q, listOf(small.copy(providerScore = 0.7), main)) as MediaMatchDecision.Ambiguous).probable)
        // The same production listed twice is one answer, not a question.
        val twice = MediaCandidateMatcher.match(q, listOf(main, main.copy(ref = MediaMetadataCacheKey("tmdb", "movie", "1368338"))))
        assertTrue(twice is MediaMatchDecision.Confident)
        assertEquals(1, twice.ranked.size)

        val a = TransferMediaAssignment(key, MediaAssignmentState.SUGGESTED, match = main, suggestions = listOf(main, small))
        assertNull("a likely match names nothing", a.displayMatch)
        assertEquals(main, a.artMatch)
        assertNull("never for adult works", a.copy(match = main.copy(kind = MediaKind.ADULT)).artMatch)
    }

    @Test fun theModalKeepsItsHeaderAndFooterWhileResultsArrive() {
        fun image(i: Int, wide: Boolean = false) = ArtworkPickerImage(art("p$i"), if (wide) picture(i, 640, 360) else picture(i), wide, "TVmaze")
        var state by mutableStateOf(ArtworkPickerState(images = (1..5).map { image(it) },
            sources = listOf(ArtworkPickerSource("tvmaze", "TVmaze", loading = false), ArtworkPickerSource("tmdb", "TMDB"))))
        var applied = 0; var closed = 0
        rule.setContent { ChunksTheme { ArtworkPickerDialog(state, null, { state = state.copy(choice = it) }, emptyList(), {}, { closed++ }, { applied++ }) } }
        rule.onNodeWithText("Use this image").assertIsNotEnabled()
        rule.onNodeWithText("Getting images from TMDB…").assertExists()
        rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Cover from TVmaze", substring = true))[1].performClick()
        rule.onNodeWithText("Use this image").assertIsEnabled()
        rule.runOnIdle { state = state.copy(images = state.images + (6..24).map { image(it) } + image(30, wide = true),
            sources = listOf(ArtworkPickerSource("tvmaze", "TVmaze", loading = false), ArtworkPickerSource("tmdb", "TMDB", loading = false, problem = "didn't answer"))) }
        rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Cover from TVmaze", substring = true))[1].assertIsSelected()
        rule.onNodeWithText("TMDB didn't answer.").assertExists()
        rule.onNodeWithTag(ChunksSemantics.MODAL).captureRoboImage("build/chunks-visual/artwork-picker-412.png")
        rule.onNodeWithText("Use this image").performClick()
        assertEquals(1, applied)
        rule.onNodeWithContentDescription("Close Choose artwork").performClick()
        assertEquals(1, closed)
    }
}
