package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.rpc.RemoteFile
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onAllNodesWithText
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.*
import io.github.gamesbyian.chunks.model.DeviceSpaceSnapshot
import io.github.gamesbyian.chunks.model.LocalFolderInventory
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Representative renders of the real screens for owner visual review (build/chunks-visual/refine-*.png).
 * The transfers are controlled synthetic observations at known percentages, never real downloads.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class VisualRefinementRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val scope = "https://box.example/rutorrent2/RPC2\u0000demo"
    private fun row(id: Char, name: String, percent: Int, started: Boolean, down: Long?, up: Long?,
                    ratio: Long?, failed: Boolean = false) =
        RemoteTransfer(id.toString().repeat(40), name, 38_600_000_000, 386_000_000L * percent, started,
            "/data/media", down, up, ratio, checkFailed = failed, connectedPeers = 42)
    private val rows = listOf(
        row('1', "Our Planet S01 2160p", 32, true, 52_800_000, 1_400_000, 40),
        row('2', "Creative Assets Collection", 100, true, 0, 32_600_000, 1840),
        row('3', "Sci Fi Pack (2024)", 58, false, 0, 0, 120),
        row('4', "Public Domain Films", 0, true, 0, 0, 0),
        row('5', "Field Recordings Archive", 71, true, null, null, null, failed = true))

    private fun screen(theme: AppTheme = AppTheme.DARK, content: @Composable () -> Unit) {
        rule.setContent { ChunksTheme(theme) { Surface(color = ChunksColors.Background) { content() } } }
        rule.waitForIdle()
    }

    /** The production root: wordmark above, list, and the app's own footer. */
    private fun transfers(theme: AppTheme = AppTheme.DARK, stale: Boolean = false) = screen(theme) {
        Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp)) { CompactChunksHeader() }
        androidx.compose.foundation.layout.Box(Modifier.weight(1f)) { CombinedTransfersScreen(
            showNavigationFooter = false, onDiscover = {},
            server = CombinedServerSource(scope, rows, stale = stale, fullView = true,
                observedAtEpochMillis = System.currentTimeMillis(), lifecycle = CombinedServerLifecycle(
                    begin = { false }, settled = {}, setStarted = { _, _ -> error("no") })),
            savedProfiles = emptyList(), onOpenLocal = {}, onOpenServer = {}, onBack = {}, onConnections = {}) }
        AuthenticatedTransfersFooter(null, {}, {}, {}, onConnections = {})
        }
    }

    private fun save(name: String) {
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/refine-$name.png")
    }

    private val label = serverEnvironmentLabel(scope)

    @Test fun transfersDark() {
        transfers()
        save("transfers-dark")
        val name = "${rows[0].name} on $label"
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(name))
        rule.onNodeWithContentDescription(name).performClick()
        rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(startY = centerY, endY = centerY - 900f) }
        save("transfers-expanded")
        rule.onNodeWithContentDescription("Details for $name").performClick()
        save("details")
    }

    /** The whole Details page, not only its first screen. */
    @Test @Config(qualifiers = "w412dp-h2800dp-xhdpi")
    fun detailsWhole() {
        transfers()
        val name = "${rows[0].name} on $label"
        // Rows arrive from a background sort, which a busy worker can finish late.
        rule.waitUntil(10_000) { rule.onAllNodes(hasContentDescription(name)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription(name).performClick()
        rule.onNodeWithContentDescription("Details for $name").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Show technical details for this transfer").performClick()
        save("details-whole")
    }

    /** Folder rename choices, one verified 7z member and a verified ZIP listing, as their panels draw them. */
    @Test @Config(qualifiers = "w412dp-h1100dp-xxhdpi")
    fun renameAndArchives() {
        val file = { index: Int, path: String -> io.github.gamesbyian.chunks.engine.LocalTransferFile(index, path, 1_400_000_000, 1_400_000_000, true) }
        val season = LocalFolderRenamePlan.Choice("Our Planet/Season 01", listOf(file(0, "Our Planet/Season 01/E01.mkv"),
            file(1, "Our Planet/Season 01/E02.mkv")), listOf("Use Plex suggestion" to "Season 1"))
        val extras = LocalFolderRenamePlan.Choice("Our Planet/Extras", listOf(file(2, "Our Planet/Extras/Poster.jpg")), emptyList())
        val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(
            io.github.gamesbyian.chunks.model.TorrentIdentity("a".repeat(40), null), "session", "/place")
        screen {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsCard {
                    FolderChoices(LocalFolderRenamePlan.Review(listOf(season, extras), 2, owner), season, true) {}
                    FolderName(season, "Season 1", true, {}, {}) {}
                }
                val clipboard = rememberInformationClipboard("review", sensitive = true) { true }
                SettingsCard {
                    ArchiveMemberCard("Extras/Soundtrack.flac", 667_600_000, "4f".repeat(32), clipboard) {
                        OutlinedButton({}) { GlyphLabel(R.drawable.chunks_glyph_copy, "Copy verified SHA-256") }
                        OutlinedButton({}) { GlyphLabel(R.drawable.chunks_glyph_save, "Review save to Downloads") }
                    }
                }
                LocalZipReviewResults(LocalZipReview("Posters.zip", 1_200_000,
                    io.github.gamesbyian.chunks.model.ZipPreflightResult(
                        io.github.gamesbyian.chunks.model.ZipPreflightStatus.entries.first {
                            it != io.github.gamesbyian.chunks.model.ZipPreflightStatus.BLOCKED }, emptyList(), 2_400_000, 2,
                        listOf("Art/Front.jpg", "Art/Back.jpg"), listOf("Art/Front.jpg", "Art/Back.jpg")),
                    io.github.gamesbyian.chunks.model.ZipPayloadVerification(
                        io.github.gamesbyian.chunks.model.ZipPayloadStatus.VERIFIED_READ_ONLY, 2, 2_400_000, null)))
            }
        }
        save("rename-archives")
    }

    @Test fun transfersStaleExpanded() {
        transfers(stale = true)
        val name = "${rows[0].name} on $label"
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(name))
        rule.onNodeWithContentDescription(name).performClick()
        rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(startY = centerY, endY = centerY - 700f) }
        save("transfers-stale")
    }

    private fun local(id: Char, name: String, ppm: Int, stopped: Boolean, down: Int, up: Int) =
        io.github.gamesbyian.chunks.engine.LocalTransferStatus(infoHash = id.toString().repeat(40), name = name,
            state = io.github.gamesbyian.chunks.engine.LocalTransferState.DOWNLOADING, stopped = stopped,
            progressPpm = ppm, wantedBytes = 1_400_000_000, doneBytes = 1_400L * ppm, payloadDownloadedBytes = 0,
            payloadUploadedBytes = 0, peers = 12, savePath = "/data", error = null,
            downloadPayloadRateBytesPerSecond = down, uploadPayloadRateBytesPerSecond = up)

    @Test fun localCards() {
        screen(AppTheme.DARK) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LocalTransferCard(local('6', "Public Domain Film Collection 1080p", 430_000, false, 5_200_000, 310_000),
                    busy = false, onToggle = {}, onRemove = {})
                LocalTransferCard(local('7', "Field Recordings (FLAC)", 1_000_000, true, 0, 0),
                    busy = false, onToggle = {}, onRemove = {})
            }
        }
        save("local-cards")
    }

    @Test @Config(qualifiers = "w320dp-h700dp-xxhdpi", fontScale = 2f)
    fun welcomeNarrowLargeText() {
        screen { Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) { NoTransfersWelcome({}, {}) }
            AuthenticatedTransfersFooter(null, {}, {}, {}, onConnections = {})
        } }
        save("welcome-320-200pct")
    }

    @Test fun transfersLight() { transfers(AppTheme.LIGHT); save("transfers-light") }

    @Test @Config(qualifiers = "w320dp-h700dp-xxhdpi", fontScale = 2f)
    fun transfersNarrowLargeText() {
        transfers()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasContentDescription("Details for ${rows[0].name} on $label"))
        save("transfers-320-200pct")
    }

    private fun optionsIndex(theme: AppTheme) = screen(theme) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OptionsCategory.entries.forEach { OptionsCategoryCard(it) {} }
            }
            AuthenticatedTransfersFooter(null, {}, {}, {}, onConnections = {},
                activeDestination = FooterDestination.OPTIONS)
        }
    }

    @Test fun optionsDark() { optionsIndex(AppTheme.DARK); save("options-dark") }
    @Test fun optionsLight() { optionsIndex(AppTheme.LIGHT); save("options-light") }

    private fun storage(theme: AppTheme) = screen(theme) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            LocalStoragePanel(readSpace = { DeviceSpaceSnapshot(512_000_000_000, 212_000_000_000, false) },
                readFolder = { LocalFolderInventory(38_600_000_000, 156, true) })
        }
    }

    private fun awaitStorage() = rule.waitUntil(20_000) {
        rule.onAllNodesWithText("Local device storage").fetchSemanticsNodes().isNotEmpty() &&
            rule.onAllNodesWithText("156 files", substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun storageDark() { storage(AppTheme.DARK); awaitStorage(); save("storage-dark") }
    @Test fun storageLight() { storage(AppTheme.LIGHT); awaitStorage(); save("storage-light") }

    private fun addAndFiles(theme: AppTheme) = screen(theme) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            UniversalAddSourceSection(text = "", onTextChange = {}, enabled = true, readingTorrent = false,
                onOpenTorrent = {}, onFetchLink = {}, onPaste = {}, onNothingToPaste = {}, onDiscover = {},
                captureQrSource = { { true } })
            OriginalTorrentHandlingChoice("After a .torrent is added", OriginalTorrentHandling.KEEP, enabled = true) {}
            listOf("Our Planet/Episode 01.mkv", "Extras/Soundtrack.flac", "Extras/Posters.zip").forEachIndexed { index, path ->
                RemoteFilePageRow(index, RemoteFile(path, 1_400_000_000L / (index + 1), 1), "Normal",
                    expanded = false, actionEnabled = true) {}
            }
        }
    }

    @Test fun addAndFilesDark() { addAndFiles(AppTheme.DARK); save("add-files-dark") }
    @Test fun addAndFilesLight() { addAndFiles(AppTheme.LIGHT); save("add-files-light") }

    @Test fun welcomeAndConnectionsDark() {
        screen(AppTheme.DARK) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CompactChunksHeader()
                NoTransfersWelcome(onAdd = {}, onConnections = {})
                ConnectionRosterCard(ConnectionRosterEntry("one", "Seedbox", true, null, false, null), false, {}, {})
                ConnectionRosterCard(ConnectionRosterEntry("two", "Home server", false, null, true, null), false, {}, {})
                ConnectionRosterCard(ConnectionRosterEntry("three", "Archive box", false, null, false, null), false, {}, {})
            }
        }
        save("welcome-connections")
    }
}
