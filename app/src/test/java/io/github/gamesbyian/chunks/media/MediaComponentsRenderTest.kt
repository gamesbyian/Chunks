package io.github.gamesbyian.chunks.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.ui.semantics.getOrNull
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider
import io.github.gamesbyian.chunks.media.providers.OpenLibraryProvider
import io.github.gamesbyian.chunks.media.providers.TmdbProvider
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import io.github.gamesbyian.chunks.media.ui.MediaCategoryTile
import io.github.gamesbyian.chunks.media.ui.MediaIdentifyPanel
import io.github.gamesbyian.chunks.media.ui.MediaMetadataSummary
import io.github.gamesbyian.chunks.media.ui.matchFactLines
import io.github.gamesbyian.chunks.media.ui.MediaPrivacySettingsPanel
import io.github.gamesbyian.chunks.media.ui.TransferMediaArtwork
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** JVM renders for visual review (build/chunks-visual/media-*.png) plus semantic checks. Not device proof. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h1600dp-xxhdpi")
class MediaComponentsRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun key(n: Int) = MediaTransferKey("local|" + "%040x".format(n))
    private fun state(n: Int, name: String) = TransferMediaUiState(key(n), MediaRecognizer.recognize(name))
    private val attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null)
    private val b5 = MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE, "Babylon 5", 1993,
        season = 2, episode = 7, episodeTitle = "Soul Mates", creators = listOf("TNT"), attribution = attribution)

    private fun fakePoster(): Bitmap {
        val b = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 384f, 384f, 0xFF1B2A6B.toInt(), 0xFFE3A82F.toInt(), Shader.TileMode.CLAMP) })
        c.drawCircle(250f, 120f, 60f, Paint().apply { color = 0xFFFFF4D0.toInt() })
        return b
    }

    private fun matched(n: Int, name: String, candidate: MediaCandidate, st: MediaAssignmentState = MediaAssignmentState.AUTOMATIC) =
        state(n, name).copy(assignment = TransferMediaAssignment(key(n), st, candidate), artwork = fakePoster())

    @Test fun categoryTileGallery() {
        rule.setContent {
            ChunksTheme { Surface {
                Column(Modifier.background(ChunksColors.Background).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    MediaKind.entries.chunked(5).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { row.forEach { MediaCategoryTile(it, 72.dp) } }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { MediaKind.entries.take(9).forEach { MediaCategoryTile(it, 40.dp) } }
                }
            } }
        }
        rule.onRoot().captureRoboImage("build/chunks-visual/media-category-tiles.png")
    }

    @androidx.compose.runtime.Composable
    private fun DemoRow(s: TransferMediaUiState, title: String, progress: Float) {
        Row(Modifier.fillMaxWidth().background(ChunksColors.Surface).padding(10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            TransferMediaArtwork(s, 64.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = ChunksColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text("${(progress * 100).toInt()}% · 2.1 MB/s", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            }
        }
    }

    private fun rows() = listOf(
        matched(1, "Babylon.5.S02E07.Soul.Mates.1080p.WEB-DL.mkv", b5) to "Babylon.5.S02E07.Soul.Mates.1080p.WEB-DL.mkv",
        state(2, "Radiohead - OK Computer (1997) [FLAC]").copy(recognition = MediaRecognizer.recognize("Radiohead - OK Computer (1997) [FLAC]",
            listOf(MediaFileHint("01.flac", 10)))) to "Radiohead - OK Computer (1997) [FLAC]",
        state(3, "ubuntu-24.04-desktop-amd64.iso") to "ubuntu-24.04-desktop-amd64.iso",
        state(4, "Something.XXX.1080p.mp4").copy(artwork = fakePoster()) to "Private transfer",
        state(5, "random_stuff") to "random_stuff")

    @Test fun transferRowsAt412() {
        rule.setContent { ChunksTheme { Surface { Column(Modifier.background(ChunksColors.Background).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows().forEachIndexed { i, (s, t) -> DemoRow(s, t, 0.2f * (i + 1)) }
        } } } }
        rule.onRoot().captureRoboImage("build/chunks-visual/media-rows-412dp.png")
        // Artwork is decorative: no node carries the tile's content description; the row name is the label.
        rule.onAllNodesWithText("MOVIE").fetchSemanticsNodes().isEmpty().let { assertTrue(it) }
    }

    @Test @Config(qualifiers = "w320dp-h1400dp-xhdpi", fontScale = 2.0f)
    fun transferRowsAt320With200PercentText() {
        rule.setContent { ChunksTheme { Surface { Column(Modifier.background(ChunksColors.Background).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows().forEachIndexed { i, (s, t) -> DemoRow(s, t, 0.2f * (i + 1)) }
        } } } }
        rule.onRoot().captureRoboImage("build/chunks-visual/media-rows-320dp-200pct.png")
    }

    @Test fun detailSummaryStates() {
        rule.setContent { ChunksTheme { Surface { Column(Modifier.background(ChunksColors.Background).padding(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            MediaMetadataSummary(matched(1, "Babylon.5.S02E07.Soul.Mates.1080p.WEB-DL.mkv", b5))
            MediaMetadataSummary(matched(5, "Blade.Runner.1982.The.Final.Cut.REMASTERED.1080p.BluRay.mkv", MediaCandidate(
                MediaMetadataCacheKey("tmdb", "movie", "78"), MediaKind.MOVIE, "Blade Runner", 1982, attribution = MediaAttribution("TMDB", "TMDB", null),
                genres = listOf("Science Fiction", "Drama"), overview = "In the smog-choked dystopian Los Angeles of 2019, blade runner Rick Deckard is " +
                    "called out of retirement to terminate a quartet of replicants who have escaped to Earth seeking their creator for a way to " +
                    "extend their short life spans, while he falls for a replicant who does not know what she is.",
                creatorRefs = listOf(MediaCreatorRef("tmdb:writer:5", "Hampton Fancher"), MediaCreatorRef("tmdb:cast:3", "Harrison Ford"),
                    MediaCreatorRef("tmdb:cast:585", "Rutger Hauer")),
                franchise = MediaCreatorRef("tmdb:collection:422837", "Blade Runner Collection")))
                .copy(poster = Bitmap.createScaledBitmap(fakePoster(), 260, 390, true)))
            MediaMetadataSummary(matched(2, "Radiohead - OK Computer (1997) [FLAC]", MediaCandidate(MediaMetadataCacheKey("musicbrainz", "release-group", "b1392450-e666-3926-a536-22c65f834433"),
                MediaKind.MUSIC_ALBUM, "OK Computer", 1997, creators = listOf("Radiohead"), attribution = MediaAttribution("MusicBrainz", "CC0", null)),
                MediaAssignmentState.CHOSEN_BY_USER))
            MediaMetadataSummary(state(3, "The.Office.S03.720p.WEB-DL").copy(assignment = TransferMediaAssignment(key(3), MediaAssignmentState.SUGGESTED,
                suggestions = listOf(b5))))
            MediaMetadataSummary(state(4, "random_stuff").copy(assignment = TransferMediaAssignment(key(4), MediaAssignmentState.COULDNT_IDENTIFY)))
        } } } }
        rule.onRoot().captureRoboImage("build/chunks-visual/media-detail-summary.png")
        rule.onNodeWithText("Blade Runner").assertExists()
        rule.onNodeWithText("Movie · 1982").assertExists()
        // Nothing beyond the title, type and year stands in the header.
        for (later in listOf("Genres", "Starring", "Deckard", "Chosen by you", "TVmaze"))
            rule.onAllNodesWithText(later, substring = true).fetchSemanticsNodes().let { assertTrue(later, it.isEmpty()) }
    }

    @Test fun mediaDetailsStayClosedUntilAskedForAndThenHoldEverything() {
        val m = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "78"), MediaKind.MOVIE, "Blade Runner", 1982,
            attribution = MediaAttribution("TMDB", "TMDB", null), genres = listOf("Science Fiction", "Drama"),
            overview = "In the smog-choked dystopian Los Angeles of 2019, blade runner Rick Deckard is called out of retirement to terminate a " +
                "quartet of replicants who have escaped to Earth seeking their creator for a way to extend their short life spans, while he " +
                "falls for a replicant who does not know what she is.",
            creatorRefs = listOf(MediaCreatorRef("tmdb:writer:5", "Hampton Fancher"), MediaCreatorRef("tmdb:cast:3", "Harrison Ford"),
                MediaCreatorRef("tmdb:cast:585", "Rutger Hauer")), franchise = MediaCreatorRef("tmdb:collection:422837", "Blade Runner Collection"))
        rule.setContent { ChunksTheme { Surface { Column(Modifier.background(ChunksColors.Background).padding(12.dp)) {
            MediaMetadataSummary(matched(5, "Blade.Runner.1982.mkv", m, MediaAssignmentState.CHOSEN_BY_USER))
        } } } }
        rule.onNodeWithText("Genres: Science Fiction, Drama").assertDoesNotExist()
        rule.onNodeWithText("Media details", substring = true).assertHeightIsAtLeast(48.dp).performClick()
        // Who chose it stands in Identification.
        rule.onNodeWithText("Chosen by you").assertDoesNotExist()
        rule.onNodeWithText("Part of: Blade Runner Collection").assertExists()
        rule.onNodeWithText("Written by: Hampton Fancher").assertExists()
        rule.onNodeWithText("Starring: Harrison Ford, Rutger Hauer").assertExists()
        rule.onNodeWithText("Genres: Science Fiction, Drama").assertExists()
        rule.onNodeWithText("Source: TMDB").assertExists()
        // The whole synopsis at once, with nothing more to open.
        val lines = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        rule.onNodeWithText("who does not know what she is.", substring = true).fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(lines)
        assertTrue(lines.single().lineCount > 4 && !lines.single().hasVisualOverflow)
        rule.onNodeWithText("Show", substring = true).assertDoesNotExist()
        rule.onRoot().captureRoboImage("build/chunks-visual/media-details-open.png")
    }

    /** Type and year at the left, "Media details" at the right of the same line, its contents directly below both. */
    private fun detailsBesideTheYear(name: String, theme: io.github.gamesbyian.chunks.AppTheme, oneLine: Boolean) {
        val m = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "10023"), MediaKind.MOVIE, "Critters", 1986,
            attribution = MediaAttribution("TMDB", "TMDB", null), genres = listOf("Comedy", "Horror"), overview = "Small, hungry visitors land on a farm.")
        rule.setContent { ChunksTheme(theme) { Surface(color = ChunksColors.Background) { Column(Modifier.padding(12.dp)) {
            MediaMetadataSummary(matched(5, "Critters.1986.1080p.mkv", m))
            Text("Critters.1986.1080p.mkv")
        } } } }
        fun box(text: String) = rule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
        val facts = box("Movie · 1986"); val toggle = box("Media details")
        if (oneLine) { assertTrue(toggle.left > facts.left); assertEquals(facts.center.y, toggle.center.y, 2f) }
        else assertTrue(toggle.top >= facts.bottom - 1f)
        rule.onRoot().captureRoboImage("build/chunks-visual/media-row-$name-closed.png")
        rule.onNodeWithText("Media details").assertHeightIsAtLeast(48.dp).performClick()
        assertTrue(box("Genres: Comedy, Horror").top >= toggle.bottom - 1f)
        assertTrue(box("Genres: Comedy, Horror").bottom <= box("Critters.1986.1080p.mkv").top)
        assertEquals("Expanded", rule.onNodeWithText("Media details").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.onRoot().captureRoboImage("build/chunks-visual/media-row-$name-open.png")
    }

    @Test fun mediaDetailsStandBesideTheYear() = detailsBesideTheYear("dark", io.github.gamesbyian.chunks.AppTheme.DARK, true)
    @Test fun mediaDetailsStandBesideTheYearInLight() = detailsBesideTheYear("light", io.github.gamesbyian.chunks.AppTheme.LIGHT, true)
    @Test @Config(qualifiers = "w320dp-h1600dp-xxhdpi", fontScale = 2f)
    fun mediaDetailsWrapBelowTheYearWithLargeText() = detailsBesideTheYear("320-200pct", io.github.gamesbyian.chunks.AppTheme.DARK, false)

    @Test fun identifiedFactsAndSummaryAreSelectableAndCopy() {
        val m = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "78"), MediaKind.MOVIE, "Blade Runner", 1982,
            attribution = MediaAttribution("TMDB", "TMDB", null), overview = "Deckard hunts replicants.", genres = listOf("Drama"))
        rule.setContent { ChunksTheme { Surface { MediaMetadataSummary(matched(5, "Blade.Runner.1982.mkv", m)) } } }
        rule.onNodeWithText("Media details", substring = true).performClick()
        fun action(label: String) = rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("has $label") { n ->
            n.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.CustomActions)?.any { it.label == label } == true
        })
        val facts = action("Select all text").fetchSemanticsNodes().last()
        rule.runOnIdle { assertTrue(facts.config[androidx.compose.ui.semantics.SemanticsActions.CustomActions].single { it.label == "Select all text" }.action()) }
        rule.waitForIdle()
        rule.onNodeWithText("Copy selected text").assertHeightIsAtLeast(48.dp).performClick()
        val clip = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSystemService(android.content.ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        assertTrue(clip, clip.contains("Genres: Drama") && clip.contains("Deckard hunts replicants."))
    }

    @Test fun chosenImageNamesListOnlyWhatWasChosen() {
        val a = TransferMediaAssignment(key(1), MediaAssignmentState.CHOSEN_BY_USER, b5)
        assertNull(io.github.gamesbyian.chunks.media.ui.chosenImageNames(a))
        assertEquals("detail poster", io.github.gamesbyian.chunks.media.ui.chosenImageNames(a.copy(userPosterUrl = "https://x/p.jpg")))
        assertEquals("detail poster, banner and tile crop", io.github.gamesbyian.chunks.media.ui.chosenImageNames(
            a.copy(userPosterUrl = "https://x/p.jpg", userBannerUrl = "https://x/b.jpg", squareCrop = 0)))
    }

    @Test fun matchLinksOpenOnlyTheProvidersOwnPageAndAStatedImdbTitle() {
        val m = b5.copy(attribution = MediaAttribution("TVmaze", "CC BY-SA", "https://www.tvmaze.com/shows/475/babylon-5"),
            crossReferences = listOf(MediaMetadataCacheKey("imdb", "title", "tt0105946"), MediaMetadataCacheKey("thetvdb", "series", "70726")))
        assertEquals(listOf("Open on TVmaze" to "https://www.tvmaze.com/shows/475/babylon-5", "Open on IMDb" to "https://www.imdb.com/title/tt0105946/"),
            io.github.gamesbyian.chunks.media.ui.matchLinks(m))
        assertEquals(emptyList<Pair<String, String>>(), io.github.gamesbyian.chunks.media.ui.matchLinks(m.copy(
            attribution = MediaAttribution("TVmaze", "CC", "https://evil.example/x"), crossReferences = emptyList())))
        assertEquals(emptyList<Pair<String, String>>(), io.github.gamesbyian.chunks.media.ui.matchLinks(m.copy(kind = MediaKind.ADULT)))
        rule.setContent { ChunksTheme { Surface { MediaMetadataSummary(matched(6, "Babylon.5.S02E07.mkv", m)) } } }
        rule.onNodeWithText("Media details", substring = true).performClick()
        rule.onNodeWithText("Open on TVmaze").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Open on IMDb").assertHeightIsAtLeast(48.dp)
    }

    @Test fun galleryImageFactsStateSizeAndLanguage() {
        val c = io.github.gamesbyian.chunks.media.ArtworkCandidate("tmdb", "https://image.tmdb.org/t/p/w500/a.jpg",
            io.github.gamesbyian.chunks.media.ArtworkRole.POSTER, 1000, 1500, "fr")
        assertEquals(", 1000×1500, French", io.github.gamesbyian.chunks.media.ui.imageFacts(c))
        assertEquals("", io.github.gamesbyian.chunks.media.ui.imageFacts(c.copy(width = null, language = null)))
    }

    @Test fun matchFactsComeOnlyFromProviderIdentities() {
        val ep = b5.copy(creatorRefs = listOf(MediaCreatorRef("tvmaze:person:73284", "J. Michael Straczynski"),
            MediaCreatorRef("tvmaze:cast:25300", "Bruce Boxleitner")), genres = emptyList())
        assertEquals(listOf("Episode written by: J. Michael Straczynski", "Starring: Bruce Boxleitner"), matchFactLines(ep))
        // Name-only creators (e.g. a network) are never presented as credits.
        assertEquals(emptyList<String>(), matchFactLines(b5.copy(creators = listOf("TNT"), genres = emptyList(), creatorRefs = emptyList())))
    }

    @Test fun recognizedMovieWithoutConsentExplainsUnverifiedStageAndOptionalCorrection() {
        val guessed = state(9, "Hackers.1995.1080p.BluRay.mkv")
            .copy(automaticMessage = "Online identification needs your consent in Options")
        rule.setContent { ChunksTheme { Surface {
            Column { MediaMetadataSummary(guessed) }
        } } }
        rule.onNodeWithText("Hackers").assertDoesNotExist()
        rule.onNodeWithText("Movie · 1995 · Not identified").assertExists()
        rule.onNodeWithText("Media details", substring = true).performClick()
        rule.onNodeWithText("Looks like: Hackers (from the name, unverified)").assertExists()
        rule.onNodeWithText("Online identification needs your consent in Options").assertExists()
        assertTrue(rule.onAllNodesWithText("Not identified").fetchSemanticsNodes().isEmpty())
    }

    @Test fun identifyPanelConsentOffThenSuggestions() {
        var enabled = 0; var chosen: MediaCandidate? = null
        val office = { id: String, year: Int -> MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", id), MediaKind.TV_SERIES, "The Office", year,
            creators = listOf(if (id == "526") "NBC" else "BBC Two"), attribution = attribution) }
        val suggested = state(3, "The.Office.S03.720p.WEB-DL").copy(assignment = TransferMediaAssignment(key(3), MediaAssignmentState.SUGGESTED,
            suggestions = listOf(office("526", 2005), office("1292", 2001)), attempts = listOf(ProviderAttempt("tvmaze", "Found 10"))))
        var consent by androidx.compose.runtime.mutableStateOf(false)
        rule.setContent { ChunksTheme { Surface { Column(Modifier.background(ChunksColors.Background).padding(12.dp).verticalScroll(rememberScrollState())) {
            MediaIdentifyPanel(suggested, MediaPrivacySettings(onlineLookupConsent = consent), onEnableLookup = { enabled++ }, onLookup = {},
                onSearch = { _, _, _ -> }, onChoose = { chosen = it }, onReset = {})
        } } } }
        rule.onRoot().captureRoboImage("build/chunks-visual/media-identify-consent-off.png")
        rule.onNodeWithText("Turn on online lookup…").performClick(); assertEquals(1, enabled)
        consent = true
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/media-identify-suggestions.png")
        rule.onNodeWithText("BBC Two", substring = true).performClick()
        assertEquals("1292", chosen!!.ref.externalId)
        rule.onNodeWithText("More options").performClick()
        rule.onNodeWithText("Look up again").assertHeightIsAtLeast(48.dp)
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading).and(SemanticsMatcher.expectValue(SemanticsProperties.Text,
            listOf(androidx.compose.ui.text.AnnotatedString("Possible matches"))))).assertExists()
    }

    @Test fun privacySettingsPanel() {
        var latest by androidx.compose.runtime.mutableStateOf(MediaPrivacySettings(onlineLookupConsent = false))
        val providers = listOf(TvMazeProvider(), TmdbProvider { null }, MusicBrainzProvider(), OpenLibraryProvider()).map { it.info }
        rule.setContent { ChunksTheme { Surface { Column(Modifier.background(ChunksColors.Background).padding(12.dp).verticalScroll(rememberScrollState())) {
            MediaPrivacySettingsPanel(latest, providers, configured = { false }, onChange = { latest = it(latest) }, onSetProviderKey = { _, _ -> },
                cacheSummary = "Cached: 0.0 MB artwork · 0 lookups", onClearData = {})
        } } } }
        rule.onRoot().captureRoboImage("build/chunks-visual/media-settings.png")
        // The automatic feature can be disabled before online consent ever exists.
        rule.onNodeWithText("Identify automatically").performClick()
        assertEquals(false, latest.automaticLookup)
        assertEquals(false, latest.onlineLookupConsent)
        // Grant, revoke and regrant external lookup consent without overriding opt-out.
        rule.onNodeWithText("Online lookup").performClick()
        assertTrue(latest.onlineLookupConsent)
        assertEquals(false, latest.automaticLookup)
        rule.onNodeWithText("Online lookup").performClick()
        assertEquals(false, latest.onlineLookupConsent)
        rule.onNodeWithText("Online lookup").performClick()
        assertTrue(latest.onlineLookupConsent)
        assertEquals(false, latest.automaticLookup)
        rule.onNodeWithText("Add your key…").assertExists()
        // Per-category automatic switches appear with automatic identification and toggle one family.
        rule.onNodeWithText("Identify automatically").performClick()
        assertTrue(latest.automaticLookup)
        rule.onNodeWithText("Music").performScrollTo().performClick()
        assertEquals(setOf("music"), latest.automaticOffFamilies)
        rule.onNodeWithText("Music").performScrollTo().performClick()
        assertTrue(latest.automaticOffFamilies.isEmpty())
    }
}
