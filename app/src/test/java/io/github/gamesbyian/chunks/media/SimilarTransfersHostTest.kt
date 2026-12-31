package io.github.gamesbyian.chunks.media

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.SimilarTransfersHost
import io.github.gamesbyian.chunks.media.artwork.ArtworkDiskCache
import io.github.gamesbyian.chunks.media.artwork.ArtworkRepository
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The actual Details relation host must remain a read-only consumer of authorized observations. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h900dp-xxhdpi")
class SimilarTransfersHostTest {
    @get:Rule val rule = createComposeRule()
    private val dir = Files.createTempDirectory("similar-host").toFile()
    private val http = FakeMediaHttp()
    private val clock = FakeClock()
    private var settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
    private val local = EnvironmentId("local")
    private val remote = EnvironmentId("rtorrent:related")
    private val source = row(local, "a", "Babylon.5.S02E07.mkv")
    private val target = row(remote, "b", "Babylon.5.S02E08.mkv")
    private val attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null)

    private fun row(env: EnvironmentId, hashDigit: String, title: String) =
        UnifiedTransferObservation(UnifiedTransferKey.of(env, hashDigit.repeat(40)), title, title,
            null, null, null, null, null, null)

    private fun episode(id: String, number: Int) =
        MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", id), MediaKind.TV_EPISODE,
            "Babylon 5", season = 2, episode = number, attribution = attribution)

    private fun snapshot(row: UnifiedTransferObservation, availability: EnvironmentAvailability = EnvironmentAvailability.LIVE) =
        EnvironmentTransferSnapshot(row.key.environment, availability, availability == EnvironmentAvailability.LIVE, 1234L,
            if (availability == EnvironmentAvailability.LOCKED) emptyList() else listOf(row))

    private fun controller(): TransferMediaController {
        val tv = TvMazeProvider()
        val service = MediaEnrichmentService(listOf(tv), http,
            FileMediaQueryCache(File(dir, "query.json")), { clock.now }, clock::sleep)
        return TransferMediaController(service,
            ArtworkRepository(http, ArtworkDiskCache(File(dir, "art")),
                hostPolicyFor = { tv.info.artworkHostPolicy }, memoryBytes = 4_000_000),
            { FileTransferMediaAssignmentStore(File(dir, "assign.json")) }, { settings },
            { MediaNetworkState(true, false) }, CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now },
            automationStoreFactory = { FileMediaAutomationPreferences(File(dir, "automation.json")) })
    }

    @Test fun openingUnidentifiedDetailsDoesNotAuthorizeProviderLookupEvenWhenAutomaticLookupIsEnabled() {
        settings = settings.copy(automaticLookup = true)
        val c = controller()
        c.onSettingsChanged()
        rule.setContent {
            ChunksTheme {
                CompositionLocalProvider(LocalTransferMediaController provides c) {
                    SimilarTransfersHost(source.key, { listOf(snapshot(source), snapshot(target)) },
                        { it.value }, { ChunksColors.Cyan }, {})
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()
        assertTrue("Similarity itself must not start an identification or artwork request", http.requests.isEmpty())
    }

    @Test fun unidentifiedExactTorrentPairIsNavigableOnlyWhileAuthorizedAndEnabled() {
        settings = settings.copy(automaticLookup = true)
        val c = controller()
        val duplicate = row(remote, "a", "Different display title")
        val inventory = mutableStateOf(listOf(snapshot(source), snapshot(duplicate)))
        var opened: UnifiedTransferKey? = null
        val label = "Also on ${remote.value}"
        rule.setContent {
            ChunksTheme {
                CompositionLocalProvider(LocalTransferMediaController provides c) {
                    SimilarTransfersHost(source.key, { inventory.value },
                        { it.value }, { ChunksColors.Cyan }, { opened = it })
                }
            }
        }
        rule.onNodeWithText(label).assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/details-exact-similar-host-412x900.png")
        rule.runOnIdle {
            inventory.value = listOf(snapshot(source), snapshot(duplicate).copy(inventoryComplete = false))
        }
        rule.onNodeWithText(label).assertExists()
        rule.onNodeWithContentDescription("cached, may be out of date", substring = true).assertDoesNotExist()
        rule.runOnIdle {
            inventory.value = listOf(snapshot(source), snapshot(duplicate, EnvironmentAvailability.STALE))
        }
        rule.onNodeWithContentDescription("cached, may be out of date", substring = true).assertExists()
        rule.onNodeWithContentDescription(label, substring = true).performClick()
        assertEquals(duplicate.key, opened)
        rule.runOnIdle {
            opened = null
            settings = settings.copy(showSimilarTransfers = false)
            c.onSettingsChanged()
        }
        rule.onNodeWithContentDescription(label, substring = true).assertDoesNotExist()
        rule.runOnIdle {
            settings = settings.copy(showSimilarTransfers = true)
            c.onSettingsChanged()
        }
        rule.onNodeWithText(label).assertExists()
        rule.runOnIdle {
            inventory.value = listOf(snapshot(source), snapshot(duplicate, EnvironmentAvailability.LOCKED))
        }
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()
        rule.onNodeWithContentDescription(label, substring = true).assertDoesNotExist()
        assertEquals(null, opened)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun targetCorrectionsAndScopeChangesInvalidateRowsWithoutNewNetworkRequests() {
        val store = FileTransferMediaAssignmentStore(File(dir, "assign.json"))
        store.put(TransferMediaAssignment(MediaTransferKey.of(source.key), MediaAssignmentState.CHOSEN_BY_USER, episode("475", 7)))
        store.put(TransferMediaAssignment(MediaTransferKey.of(target.key), MediaAssignmentState.CHOSEN_BY_USER, episode("475", 8)))
        val c = controller()
        // Simulates the other transfer's explicit Identify editor; it has no automatic authority.
        c.observe(MediaTransferKey.of(target.key), target.originalName, isAuthorized = { false })
        val inventory = mutableStateOf(listOf(snapshot(source), snapshot(target)))
        var opened: UnifiedTransferKey? = null
        rule.setContent {
            ChunksTheme {
                CompositionLocalProvider(LocalTransferMediaController provides c) {
                    SimilarTransfersHost(source.key, { inventory.value },
                        { it.value }, { ChunksColors.Cyan }, { opened = it })
                }
            }
        }
        rule.onNodeWithText("Nearby episode").assertExists()
        rule.onNodeWithContentDescription("Nearby episode", substring = true).performClick()
        assertEquals(target.key, opened)

        rule.runOnIdle { c.choose(MediaTransferKey.of(target.key), episode("57926", 8)) }
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()

        rule.runOnIdle { c.choose(MediaTransferKey.of(target.key), episode("475", 12)) }
        rule.onNodeWithText("Same series").assertExists()
        rule.runOnIdle { c.choose(MediaTransferKey.of(target.key), episode("475", 8)) }
        rule.onNodeWithText("Nearby episode").assertExists()

        rule.runOnIdle {
            settings = settings.copy(similarSameEnvironmentOnly = true)
            c.onSettingsChanged()
        }
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()
        rule.runOnIdle {
            settings = settings.copy(similarSameEnvironmentOnly = false)
            c.onSettingsChanged()
        }
        rule.onNodeWithText("Nearby episode").assertExists()
        rule.runOnIdle { inventory.value = listOf(snapshot(source), snapshot(target, EnvironmentAvailability.LOCKED)) }
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()
        rule.runOnIdle { opened = null; inventory.value = listOf(snapshot(source), snapshot(target)) }
        rule.onNodeWithText("Nearby episode").assertExists()

        // A previously selected Details source can become unauthorized or absent
        // while the route remains mounted. Neither its relationships nor navigation survive.
        rule.runOnIdle { inventory.value = listOf(snapshot(source, EnvironmentAvailability.LOCKED), snapshot(target)) }
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()
        rule.onNodeWithContentDescription("Nearby episode", substring = true).assertDoesNotExist()
        rule.runOnIdle { inventory.value = listOf(snapshot(target)) }
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()
        assertEquals(null, opened)

        rule.runOnIdle { inventory.value = listOf(snapshot(source), snapshot(target)) }
        rule.onNodeWithText("Nearby episode").assertExists()
        rule.runOnIdle {
            settings = settings.copy(showSimilarTransfers = false)
            c.onSettingsChanged()
        }
        rule.onNodeWithText("Similar transfers").assertDoesNotExist()
        rule.onNodeWithContentDescription("Nearby episode", substring = true).assertDoesNotExist()
        rule.runOnIdle {
            settings = settings.copy(showSimilarTransfers = true)
            c.onSettingsChanged()
        }
        rule.onNodeWithText("Nearby episode").assertExists()
        assertEquals(null, opened)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun previewCountSurvivesReopenAndChangingItCollapsesExpandedResultsWithoutLookup() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = MediaSettingsStore(context)
        assertEquals(5, prefs.load().similarPreviewCount)
        prefs.save(settings.copy(similarPreviewCount = 3))
        settings = MediaSettingsStore(context).load()
        val c = controller()
        val others = (1..6).map { snapshot(row(EnvironmentId("rtorrent:other$it"), "a", "Copy $it")) }
        rule.setContent {
            ChunksTheme {
                CompositionLocalProvider(LocalTransferMediaController provides c) {
                    SimilarTransfersHost(source.key, { listOf(snapshot(source)) + others },
                        { it.value }, { ChunksColors.Cyan }, {})
                }
            }
        }
        rule.onNodeWithText("Copy 3").assertExists()
        rule.onNodeWithText("Copy 4").assertDoesNotExist()
        rule.onNodeWithText("Show all 6").performClick()
        rule.onNodeWithText("Copy 6").assertExists()
        rule.runOnIdle {
            settings = settings.copy(similarPreviewCount = 5)
            c.onSimilarDisplayChanged()
        }
        rule.onNodeWithText("Copy 5").assertExists()
        rule.onNodeWithText("Copy 6").assertDoesNotExist()
        assertTrue(http.requests.isEmpty())
    }
}
