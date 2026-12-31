package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.PickedDocumentFixture

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import androidx.compose.material3.Surface
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Review → build → result on the real Create screen (JVM; renders are review aids only). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CreateTorrentScreenTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val temp = TemporaryFolder()

    private fun source(name: String) = CreateTorrentSource(name, (1..7).map { n ->
        val bytes = ByteArray(20_000 + n) { (it * n).toByte() }
        TorrentMetainfoBuilder.Entry(listOf("Episode $n.mkv"), bytes.size.toLong()) { ByteArrayInputStream(bytes) }
    })

    private fun screen(source: CreateTorrentSource, isCurrent: () -> Boolean = { true }) = rule.setContent {
        ChunksTheme {
            Surface(color = ChunksColors.Background) {
                // Robolectric's ShadowLinux fstat(fd) does not model descriptor
                // identity. This UI fixture supplies a read-only Place preview;
                // production fd capability is exercised by Android instrumentation.
                CreateTorrentScreen(onBack = {}, initialSource = source, isSourceCurrent = isCurrent,
                    seedCopyReview = { _, result, request ->
                        makeSeedCopyReview(result, request, "Synthetic local folder", 1L shl 30, dhtOff = true)
                    })
            }
        }
    }

    private fun createAndWait() {
        rule.onNodeWithText("Create torrent").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Torrent created").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun filteredFileChoiceKeepsTheOriginalCatalogIndex() {
        screen(source("Series"))
        rule.onNodeWithText("Review files to include · 7 of 7").performScrollTo().performClick()
        rule.onNodeWithText("Filter paths without changing selection").performScrollTo().performTextInput(" episode 6 ")
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Include only file 6").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Include only file 1").assertDoesNotExist()
        rule.onNodeWithText("Include only file 6").performScrollTo().performClick()
        rule.onNodeWithText("Hide file choices · 1 of 7").assertExists()
        rule.onNodeWithText("Include only file 6").assertDoesNotExist()
    }

    @Test fun cancellingAHeldBuildRetiresItsProgressAndCannotPublishAnExport() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bytes = ByteArray(64 * 1024)
        val slow = TorrentMetainfoBuilder.Entry(listOf("Reviewed.bin"), bytes.size.toLong()) {
            object : ByteArrayInputStream(bytes) {
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (entered.count > 0) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    return super.read(buffer, offset, count)
                }
            }
        }
        screen(CreateTorrentSource("Reviewed.bin", listOf(slow)))
        try {
            rule.onNodeWithText("Create torrent").performScrollTo().performClick()
            rule.waitUntil(5_000) { entered.count == 0L }
            rule.onNodeWithText("Cancel").performScrollTo().performClick()
        } finally {
            release.countDown()
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Cancelled. Nothing was created.").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
        rule.onNodeWithText("Create torrent").assertExists()
    }

    @Test fun publicBootstrapNodesStayVisibleInReviewAndEditingInvalidatesTheExport() {
        screen(source("Series"))
        val show = "DHT bootstrap nodes (BEP 5)…"
        rule.onNodeWithText(show).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        val field = rule.onNodeWithText("IPv4:port, one per line")
        field.performScrollTo().performTextInput("93.184.216.34:6881")
        rule.onNodeWithText("Hide DHT bootstrap nodes").performScrollTo().performClick()
        rule.onNodeWithText("DHT nodes to include · 1").performScrollTo().assertIsDisplayed()
        createAndWait()
        rule.onNodeWithText("93.184.216.34:6881").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(show).performScrollTo().performClick()
        field.performScrollTo().performTextInput("0")
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
    }

    @Test fun folderWebSeedAppearsInReviewAndChangingItInvalidatesTheShare() {
        screen(source("Series"))
        val field = rule.onNodeWithText("HTTPS web seeds (optional, one per line)")
        field.performScrollTo().performTextInput("https://mirror.example/public/")
        rule.onNodeWithText("Public torrent links (BEP 38)…").performScrollTo().performClick()
        rule.onNodeWithText("Public collection names, one per line").performScrollTo().performTextInput("Example series")
        createAndWait()
        rule.onNodeWithText("Public collection · Example series").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Web seeds included in the .torrent only · 1").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Server availability and file contents have not been checked.")
            .performScrollTo().assertIsDisplayed()
        field.performScrollTo().performTextInput("changed/")
        rule.onNodeWithText("Share or save .torrent file").assertDoesNotExist()
        rule.onNodeWithText("Create torrent").performScrollTo().assertIsDisplayed()
    }

    @Test fun includedPathCopyUsesOriginalTextAndRejectsRevocation() {
        val selected = source("Café  Season").withFile(1, false)
        val current = AtomicBoolean(true)
        screen(selected, current::get)
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        fun copy(label: String, expected: String) {
            rule.onNodeWithText(label).performScrollTo().performClick()
            rule.runOnIdle {
                assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text)
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            }
        }
        rule.onNodeWithText("Select included file text").performScrollTo().performClick()
        copy("Copy torrent name", "Café  Season")
        copy("Copy path 2", "Episode 3.mkv")
        copy("Copy exact bytes 2", "20003")
        current.set(false)
        copy("Copy path 1", "20003")
        rule.onNodeWithText("Done selecting").performClick()
    }

    @Test fun aConnectedClientWithAnSftpFolderIsOfferedOnlyWhileItIsVisible() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val place = requireNotNull(io.github.gamesbyian.chunks.storage.SftpReadPlace.of("box.example", "me",
            "SHA256:" + "A".repeat(43), "/home/me/files"))
        val route = io.github.gamesbyian.chunks.SftpReadRoutes.encode(place)
        val store = io.github.gamesbyian.chunks.RemotePathRuleStore(context)
        val proof = io.github.gamesbyian.chunks.RemotePathRule.Proof("a".repeat(40), 1, 1, 1)
        assertTrue(store.add("open", io.github.gamesbyian.chunks.RemotePathRule("/downloads", route, proof)))
        assertTrue(store.add("locked", io.github.gamesbyian.chunks.RemotePathRule("/private", route, proof)))
        fun target(id: String, visible: Boolean) = RemoteSeedTarget(id, "Client $id", { true }, { visible }, { error("Nothing is sent") })
        val picked = source("Show")
        val request = TorrentMetainfoBuilder.Request(picked.name, picked.entries)
        val made = TorrentMetainfoBuilder.build(request)
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column {
            RemoteCreateSeedPanel(made, request, listOf(target("open", true), target("locked", false))) { true }
        } } }
        rule.onNodeWithText("Seed from a connected client…").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Client open · /downloads").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Client locked · /private").assertDoesNotExist()
        rule.onNodeWithText("Sign in to me@box.example").assertExists()
        rule.onNodeWithText("Upload, verify and seed on Client open").assertDoesNotExist()
        rule.runOnIdle { assertTrue(io.github.gamesbyian.chunks.SftpReadRoutes.signIn(route, "secret")) }
        rule.onNodeWithText("Upload, verify and seed on Client open").assertExists()
        io.github.gamesbyian.chunks.SftpReadRoutes.signOut(route)
        rule.runOnIdle { assertEquals(null, RemoteCreateSeedRuns.latest) }
    }

    @Test fun publicTorrentOffersSaveShareAndCopyWithAnHonestSeedingNote() {
        val picked = source("Café  Season")
        val current = AtomicBoolean(true)
        screen(picked, current::get)
        rule.onNodeWithText("7 files", substring = true).assertIsDisplayed()
        rule.onNodeWithText("and 2 more").assertExists()
        rule.onNodeWithText("What recipients will see").assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/create-review.png")
        rule.onNodeWithText("Trackers (optional, one per line)").performScrollTo()
            .performTextInput("udp://tracker.example:6969/announce")
        createAndWait()
        rule.onNodeWithText("Not seeding yet").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Share or save .torrent file").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Share magnet link").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(picked.name, picked.entries,
            listOf(listOf("udp://tracker.example:6969/announce"))))
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { assertTrue(clipboard.primaryClip?.getItemAt(0)?.text != built.magnet) }
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        rule.onNodeWithText("Copy without trackers").performClick()
        rule.runOnIdle { assertEquals(built.magnet?.substringBefore("&tr="), clipboard.primaryClip?.getItemAt(0)?.text) }
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        rule.onNodeWithText("Copy with trackers").performClick()
        rule.runOnIdle {
            assertEquals(built.magnet, clipboard.primaryClip?.getItemAt(0)?.text)
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        rule.onNodeWithText("Copy created info hash").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(built.infoHashV1, clipboard.primaryClip?.getItemAt(0)?.text)
            current.set(false)
        }
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(built.infoHashV1, clipboard.primaryClip?.getItemAt(0)?.text) }
        rule.onRoot().captureRoboImage("build/chunks-visual/create-result.png")
    }

    @Test fun alignedSelectionCopiesOnlyTheReviewedIndicesAndDiscardClearsIt() {
        val picked = source("Aligned selection")
        screen(picked)
        rule.onNodeWithText("Align each file to a piece boundary").performScrollTo().performClick()
        createAndWait()
        val expected = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            picked.name, picked.entries, alignFiles = true
        ))
        val choose = "Choose files for a magnet link…"
        rule.onNodeWithText(choose).performScrollTo().performClick()
        rule.onNodeWithText("#2 · Episode 2.mkv", substring = true).performScrollTo().performClick()
        rule.onNodeWithText("Selected file numbers · 2").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Copy selective magnet link").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        rule.runOnIdle {
            assertEquals("magnet:?xt=urn:btih:${expected.infoHashV1}&so=2", clipboard.primaryClip?.getItemAt(0)?.text)
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        rule.onNodeWithText("Discard file selection").performScrollTo().performClick()
        rule.onNodeWithText(choose).performScrollTo().performClick()
        rule.onNodeWithText("Selected file numbers · 2").assertDoesNotExist()
    }

    @Test fun compactPiecesAreOptInAndChangingThemInvalidatesSeedReview() {
        val name = "shared.bin"
        val bytes = ByteArray(1_048_577) { 37 }
        val entry = TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }
        screen(CreateTorrentSource(name, listOf(entry)))
        val toggle = rule.onNodeWithText("Fit the browser peer code in a QR image")
        createAndWait()
        val original = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, listOf(entry)))
        rule.onNodeWithText("Info hash ${original.infoHashV1}").assertExists()
        rule.onNodeWithText("Seed a copy on this device").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Not now").fetchSemanticsNodes().isNotEmpty() }
        toggle.performScrollTo().performClick()
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
        createAndWait()
        rule.onNodeWithText("Info hash 2cf63544fc8343fb2e175ef1b45a9d9787984883").assertExists()
        rule.onNodeWithText("Copy and seed").assertDoesNotExist()
        rule.onNodeWithText("Seed a copy on this device").assertExists()
    }

    @Test fun multiFileAlignmentIsAnExplicitCreationChoice() {
        val picked = source("Aligned review")
        screen(picked)
        rule.onNodeWithText("Align each file to a piece boundary").performScrollTo().performClick()
        createAndWait()
        val expected = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            picked.name, picked.entries, alignFiles = true
        ))
        rule.onNodeWithText("${expected.paddingBytes} virtual padding bytes").assertExists()
        rule.onNodeWithText("Info hash ${expected.infoHashV1}").assertExists()
    }

    @Test fun pureV2SharesOnlyTheFullTopicAndOffersExplicitSeedReview() {
        val picked = source("V2 review")
        screen(picked)
        rule.onNodeWithTag(io.github.gamesbyian.chunks.ChunksSemantics.CREATE_V2_ONLY).performScrollTo()
            .assertHeightIsAtLeast(48.dp).performClick()
        createAndWait()
        val expected = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(picked.name, picked.entries), true)
        rule.onNodeWithText("v2 info hash ${expected.infoHashV2}").assertExists()
        rule.onNodeWithText("Copy v1 info hash").assertDoesNotExist()
        rule.onNodeWithText("Copy created info hash").assertDoesNotExist()
        rule.onNodeWithText("Seed a copy on this device").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Not now").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Copy and seed").assertExists()
        rule.onNodeWithText("Not now").performScrollTo().performClick()
        rule.onNodeWithText("Share or save .torrent file").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        rule.runOnIdle { assertEquals(expected.magnet, clipboard.primaryClip?.getItemAt(0)?.text) }
        rule.onNodeWithTag(io.github.gamesbyian.chunks.ChunksSemantics.CREATE_V1).performScrollTo().performClick()
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
        createAndWait()
        rule.onNodeWithText("Copy v2 info hash").assertDoesNotExist()
        rule.onNodeWithText("Seed a copy on this device").assertExists()
    }

    @Test fun hybridIsAnExplicitChoiceShowingAndCopyingBothInfoHashes() {
        val picked = source("Hybrid review")
        screen(picked)
        rule.onNodeWithText("BitTorrent v1 only: the widest compatibility.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag(io.github.gamesbyian.chunks.ChunksSemantics.CREATE_HYBRID).performScrollTo()
            .assertHeightIsAtLeast(48.dp).performClick()
        assertTrue("alignment is implied by hybrid, not a separate choice",
            rule.onAllNodesWithText("Align each file to a piece boundary").fetchSemanticsNodes().isEmpty())
        createAndWait()
        val expected = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(picked.name, picked.entries, hybrid = true))
        val v2 = requireNotNull(expected.infoHashV2)
        rule.onNodeWithText("v1 info hash ${expected.infoHashV1}").assertExists()
        rule.onNodeWithText("v2 info hash $v2").assertExists()
        rule.onNodeWithText("${expected.paddingBytes} virtual padding bytes").assertExists()
        rule.onNodeWithText("Copy v2 info hash").performScrollTo().performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        rule.runOnIdle { assertEquals(v2, clipboard.primaryClip?.getItemAt(0)?.text) }
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(expected.magnet, clipboard.primaryClip?.getItemAt(0)?.text) }
    }

    @Test fun createReviewKeepsItsSourceWhenCompositionIsRecreated() {
        val owner = androidx.compose.runtime.mutableStateOf<CreateTorrentSource?>(source("Retained season"))
        val generation = androidx.compose.runtime.mutableIntStateOf(0)
        rule.setContent {
            // Destroy/recreate the real Create subtree as Activity rotation
            // would, while retaining only its owner-held source in RAM.
            androidx.compose.runtime.key(generation.intValue) {
                ChunksTheme {
                    Surface(color = ChunksColors.Background) {
                        CreateTorrentScreen(onBack = {}, retainedSourceState = owner)
                    }
                }
            }
        }
        rule.onNodeWithText("7 files", substring = true).assertExists()
        rule.onNodeWithText("Torrent created", substring = true).assertDoesNotExist()
        rule.runOnIdle { generation.intValue += 1 }
        rule.onNodeWithText("7 files", substring = true).assertExists()
        rule.onNodeWithText("Torrent created", substring = true).assertDoesNotExist()
    }

    @Test fun privateTorrentHasNoMagnetActions() {
        screen(source("Private"))
        rule.onNodeWithText("Private torrent", substring = true).performScrollTo().performClick()
        createAndWait()
        rule.onNodeWithText("Share or save .torrent file").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Share magnet link").assertDoesNotExist()
        rule.onNodeWithText("Copy magnet link").assertDoesNotExist()
        rule.onNodeWithText("More sharing options").assertDoesNotExist()
    }

    @Test fun aPeerCertificateRequirementIsChosenReviewedAndRemovedDeliberately() {
        val provider = PickedDocumentFixture(ApplicationProvider.getApplicationContext<Context>(), temp.newFolder(), "application/x-x509-ca-cert")
        var request = -1
        val registry = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
                    input: I, options: androidx.core.app.ActivityOptionsCompat?) { request = requestCode }
            }
        }
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.activity.compose.LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme { CreateTorrentScreen(onBack = {}, initialSource = source("Closed")) }
            }
        }
        fun pick(label: String, name: String, pem: String) {
            val uri = provider.document(name, pem.encodeToByteArray())
            rule.onNodeWithText(label).performScrollTo().performClick()
            rule.runOnIdle {
                registry.activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK,
                    android.content.Intent().setData(uri))
            }
        }
        fun await(text: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Only peers with a certificate (SSL torrent)…").performScrollTo().performClick()
        pick("Choose the root certificate", "peer.pem", io.github.gamesbyian.chunks.engine.SslTorrentFixture.SOURCE_CERT)
        await("cannot issue others")
        pick("Choose the root certificate", "root.pem", io.github.gamesbyian.chunks.engine.SslTorrentFixture.ROOT)
        await("CN=ChunksSslFixtureRoot")
        rule.onNodeWithText("cannot issue others", substring = true).assertDoesNotExist()
        createAndWait()
        rule.onNodeWithText("Share magnet link").assertDoesNotExist()
        rule.onNodeWithText("More sharing options").assertDoesNotExist()
        rule.onNodeWithText("Remove the certificate requirement").performScrollTo().performClick()
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
        createAndWait()
        rule.onNodeWithText("Share magnet link").performScrollTo().assertIsDisplayed()
    }

    @Test fun anInvalidTrackerIsReportedAndNothingIsCreated() {
        screen(source("Bad"))
        rule.onNodeWithText("Trackers (optional, one per line)").performScrollTo()
            .performTextInput("https://user:secret@tracker.example/announce")
        rule.onNodeWithText("Create torrent").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Invalid tracker URL").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
    }

    @Test fun seedingACopyIsReviewedFirstAndWarnsWhenPeersCannotFindTheLocal() {
        screen(source("Trackerless"))
        createAndWait()
        rule.onNodeWithText("Seed a copy on this device").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Not now").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Your original files are not moved or changed", substring = true).assertExists()
        rule.onNodeWithText("Peers may not find this device").performScrollTo().assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/chunks-visual/create-seed-review.png")
        rule.onNodeWithText("Not now").performScrollTo().performClick()
        rule.onNodeWithText("Seed a copy on this device").assertExists()
    }

    @Test fun publicFeedIsExplicitAndChangingTheCreationDiscardsTheReview() {
        screen(source("Feed fixture"))
        createAndWait()
        rule.onNodeWithText("Export reviewed feed file").assertDoesNotExist()
        rule.onNodeWithText("More sharing options").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("Export reviewed feed file").assertDoesNotExist()
        rule.onNodeWithText("Review public feed entry").performScrollTo().performClick()
        rule.onNodeWithText("Reviewed public entry").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Export reviewed feed file").performScrollTo().assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Discard feed review").performScrollTo().performClick()
        rule.onNodeWithText("Export reviewed feed file").assertDoesNotExist()
        rule.onNodeWithText("Review public feed entry").performScrollTo().performClick()
        rule.onNodeWithTag(io.github.gamesbyian.chunks.ChunksSemantics.CREATE_V2_ONLY).performScrollTo().performClick()
        rule.onNodeWithText("Export reviewed feed file").assertDoesNotExist()
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
        createAndWait()
        rule.onNodeWithText("More sharing options").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Export reviewed feed file").assertDoesNotExist()
    }

    @Test fun feedReviewExpiresOnEditedTextOrRetiredCreateAuthority() {
        val current = AtomicBoolean(true)
        screen(source("Feed authority"), current::get)
        createAndWait()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider.folder(context)
        val before = folder.list()?.toSet().orEmpty()
        rule.onNodeWithText("More sharing options").performScrollTo().performClick()
        rule.onNodeWithText("Review public feed entry").performScrollTo().performClick()
        rule.onNodeWithText("Export reviewed feed file").assertExists()
        rule.onNodeWithText("Public description (optional)").performScrollTo().performTextInput("New description")
        rule.onNodeWithText("Export reviewed feed file").assertDoesNotExist()
        rule.onNodeWithText("Review public feed entry").performScrollTo().performClick()
        rule.onNodeWithText("Description: New description").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { current.set(false) }
        rule.onNodeWithText("Export reviewed feed file").performScrollTo().performClick()
        rule.onNodeWithText("This creation review has changed. Nothing was shared.")
            .performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Export reviewed feed file").assertDoesNotExist()
        rule.runOnIdle { assertEquals(before, folder.list()?.toSet().orEmpty()) }
    }
}
