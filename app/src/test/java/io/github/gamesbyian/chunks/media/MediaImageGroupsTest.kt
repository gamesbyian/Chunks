package io.github.gamesbyian.chunks.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.media.artwork.ArtworkDiskCache
import io.github.gamesbyian.chunks.media.artwork.ArtworkRepository
import io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider
import io.github.gamesbyian.chunks.media.ui.MediaIdentifyPanel
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** O144: one chosen image for an artist, author or film series the provider itself identifies. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h2000dp")
class MediaImageGroupsTest {
    @get:Rule val rule = createComposeRule()
    private val clock = FakeClock()
    private var settings = MediaPrivacySettings(onlineLookupConsent = false)
    private val dir: File = Files.createTempDirectory("groups").toFile()
    private val http = FakeMediaHttp().on("/ws/2/release-group", body = fixture("mb-releasegroup-search-ok-computer.json"))
    private fun k(n: Int) = MediaTransferKey("local|" + "%040x".format(n))
    private val radiohead = MediaCreatorRef("musicbrainz:artist:a74b1b7f-71a5-4011-9441-d0b5e4122711", "Radiohead")
    private val various = MediaCreatorRef("musicbrainz:artist:89ad4ac3-39f7-470e-963a-56509c546377", "Various Artists")

    private fun controller(): TransferMediaController {
        val mb = MusicBrainzProvider()
        return TransferMediaController(
            MediaEnrichmentService(listOf(mb), http, FileMediaQueryCache(File(dir, "q.json")), { clock.now }, clock::sleep),
            ArtworkRepository(http, ArtworkDiskCache(File(dir, "art")), hostPolicyFor = { mb.info.artworkHostPolicy }, memoryBytes = 4_000_000),
            { FileTransferMediaAssignmentStore(File(dir, "assign.json")) }, { settings }, { MediaNetworkState(true, false) },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now },
            ruleStoreFactory = { FileMediaRuleStore(File(dir, "rules.json")) },
            automationStoreFactory = { FileMediaAutomationPreferences(File(dir, "automation.json")) })
    }

    private fun album(id: String, title: String, vararg by: MediaCreatorRef) = MediaCandidate(
        MediaMetadataCacheKey("musicbrainz", "release-group", id), MediaKind.MUSIC_ALBUM, title, creators = by.map { it.name },
        creatorRefs = by.toList(), attribution = MediaAttribution("MusicBrainz", "CC0", null))

    private fun png(color: Int): ByteArray {
        val b = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888); Canvas(b).drawColor(color)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun library(c: TransferMediaController) {
        listOf("Radiohead - OK Computer (1997) [FLAC]" to album("1", "OK Computer", radiohead),
            "Radiohead - Kid A (2000) [FLAC]" to album("2", "Kid A", radiohead),
            "Radiohead Tribute - Covers (2001) [FLAC]" to album("3", "Covers", MediaCreatorRef("musicbrainz:artist:0000", "Radiohead")),
            "Radiohead - Amnesiac (2001) [FLAC]" to album("4", "Amnesiac", radiohead),
            "Radiohead - The Bends (1995) [FLAC]" to album("5", "The Bends", radiohead)).forEachIndexed { i, (name, match) ->
            c.observe(k(i + 1), name); c.choose(k(i + 1), match)
        }
    }

    @Test fun anImageReachesOnlyConfirmedReleasesByTheSameArtistAndCanBeUndone() {
        val c = controller()
        library(c)
        val hidden = MediaTransferKey("remote|" + "%040x".format(9))
        c.observe(hidden, "Radiohead - Pablo Honey (1993)", isAuthorized = { false }); c.choose(hidden, album("9", "Pablo Honey", radiohead))
        assertTrue("nothing is offered before an image is chosen", c.imageGroups(k(1)).isEmpty())
        c.importUserImage(k(1), png(Color.RED)); c.importUserImage(k(5), png(Color.GREEN))
        val group = c.imageGroups(k(1)).single()
        assertEquals("releases by Radiohead", group.label)
        val preview = c.groupPreview(k(1), group)
        assertEquals("the same name under another ID is another artist", listOf(k(4), k(2)), preview.open.map { it.key })
        assertEquals("one has its own image", 1, preview.kept)
        c.applyImageToGroup(k(1), group, listOf(k(2), k(5), k(3), hidden))
        val image = c.observe(k(1), "Radiohead - OK Computer (1997) [FLAC]").value.assignment!!.userArtwork
        val kidA = c.observe(k(2), "Radiohead - Kid A (2000) [FLAC]")
        assertEquals(image, kidA.value.assignment!!.userArtwork)
        assertEquals("each keeps its own identity", "Kid A", kidA.value.match!!.title)
        assertNotNull(kidA.value.artwork)
        for (n in listOf(3, 4)) assertNull(c.observe(k(n), "").value.assignment!!.userArtwork)
        assertEquals(1, c.appliedUndoCount(k(1)))
        c.undoApplied(k(1))
        assertNull(kidA.value.assignment!!.userArtwork)
        assertEquals("Kid A", kidA.value.match!!.title)
    }

    @Test fun aSavedImageFillsLaterMatchesOutlivesItsTransferAndEndsWithTheRule() {
        val c = controller()
        library(c)
        c.importUserImage(k(1), png(Color.RED))
        val group = c.imageGroups(k(1)).single()
        c.saveGroupImage(k(1), group)
        val image = c.groupImages().single().image
        c.removeUserImage(k(1))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val restarted = controller()
        assertEquals(listOf(MediaGroupImageRule(group, image, clock.now)), restarted.groupImages())
        val later = restarted.observe(k(20), "Radiohead - OK Computer (1997) [FLAC]")
        assertEquals("OK Computer", later.value.match!!.title)
        assertEquals(image, later.value.assignment!!.userArtwork)
        assertEquals("Your image for releases by Radiohead", later.value.assignment!!.lastMessage)
        assertNotNull("the picture outlived the transfer it came from", later.value.artwork)
        restarted.removeUserImage(k(20))
        assertEquals("its own match is still there", MediaAssignmentState.AUTOMATIC, later.value.state)
        restarted.removeGroupImageNow(group.ref.id)
        assertTrue(restarted.groupImages().isEmpty())
        assertNull(restarted.observe(k(21), "Radiohead - OK Computer (1997) [MP3]").value.assignment!!.userArtwork)
    }

    @Test fun groupsComeOnlyFromIdentifiedWorkCredits() {
        assertTrue(MediaImageGroup.of(album("1", "Now", various)).isEmpty())
        val film = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "1"), MediaKind.MOVIE, "Alien",
            creatorRefs = listOf(MediaCreatorRef("tmdb:director:578", "Ridley Scott")),
            franchise = MediaCreatorRef("tmdb:collection:8091", "Alien Collection"), attribution = MediaAttribution("TMDB", "x", null))
        assertEquals(listOf("films in Alien Collection"), MediaImageGroup.of(film).map { it.label })
        assertTrue(MediaImageGroup.of(film.copy(kind = MediaKind.ADULT)).isEmpty())
    }

    @Test fun theOfferIsReviewedBeforeAnythingChanges() {
        val c = controller()
        library(c)
        c.importUserImage(k(1), png(Color.RED))
        val group = c.imageGroups(k(1)).single()
        val preview = c.groupPreview(k(1), group)
        var applied: List<MediaTransferKey>? = null
        var saved = 0
        val state = c.observe(k(1), "Radiohead - OK Computer (1997) [FLAC]").value
        rule.setContent { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScrollForTest()) {
            MediaIdentifyPanel(state, settings, onEnableLookup = {}, onLookup = {}, onSearch = { _, _, _ -> }, onChoose = {},
                onReset = {}, groupImages = listOf(group to preview),
                onApplyGroupImage = { _, _, targets -> applied = targets }, onSaveGroupImage = { saved++ })
        } }
        rule.onNodeWithText("More options").performScrollTo().performClick()
        rule.onNodeWithText("Use this image for other releases by Radiohead…").performScrollTo().performClick()
        assertNull(applied)
        rule.onNodeWithText("Radiohead - Kid A (2000) [FLAC]").performScrollTo().performClick()
        rule.onNodeWithText("Use this image for 2").performScrollTo().performClick()
        assertEquals(listOf(k(4), k(5)), applied)
        rule.onNodeWithText("Also use it for ones identified later").performScrollTo().performClick()
        assertEquals(1, saved)
    }
}

@androidx.compose.runtime.Composable
private fun androidx.compose.ui.Modifier.verticalScrollForTest() =
    this.verticalScroll(androidx.compose.foundation.rememberScrollState())
