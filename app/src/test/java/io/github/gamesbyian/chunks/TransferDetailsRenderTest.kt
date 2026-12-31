package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The dashboard and every focused view of Transfer Details, as the person sees them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w392dp-h800dp-xhdpi")
class TransferDetailsRenderTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val scope = "https://detail-scope.example/rutorrent2/RPC2\u0000reader"

    private fun shoot(name: String) = rule.onRoot().captureRoboImage("build/chunks-visual/details-$name.png")

    private fun views(name: String) {
        shoot("$name-dashboard")
        for (section in DetailsSection.entries) {
            if (rule.onAllNodes(hasTestTag(section.tag)).fetchSemanticsNodes().isEmpty()) continue
            DetailsActions.section(rule, section)
            rule.mainClock.advanceTimeBy(1_000)
            shoot("$name-${section.name.lowercase()}")
            DetailsActions.dashboard(rule)
        }
    }

    private fun remote(fontScale: Float) {
        CombinedViewPreferences(context).save(UnifiedTransferQuery())
        val row = RemoteTransfer("c".repeat(40), "Northern Lights Collection 1080p", 4_294_967_296, 2_684_354_560,
            true, "/downloads/films", 1_250_000, 84_000)
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                ChunksTheme { Surface {
                    CombinedTransfersScreen(CombinedServerSource(scope, listOf(row), false, true,
                        System.currentTimeMillis()), emptyList(), onOpenLocal = {}, onOpenServer = {}, onBack = {})
                } }
            }
        }
        val target = "Details for ${row.name} on ${serverEnvironmentLabel(scope)}"
        rule.waitUntil(10_000) {
            runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(target)) }.isSuccess
        }
        rule.onNodeWithContentDescription(target).performClick()
        rule.waitForIdle()
    }

    @Test fun remoteViews() { remote(1f); views("remote") }

    @Test @Config(sdk = [35], qualifiers = "w320dp-h700dp-xhdpi")
    fun remoteViewsAtLargeType() { remote(2f); views("remote-320-200pct") }

    @Test fun localViews() {
        val status = LocalTransferStatus("ab".repeat(20), "Show S01", LocalTransferState.SEEDING, true,
            1_000_000, 10, 10, 0, 0, 0, "/storage/Download/Chunks Downloads", null, nativeReviewToken = "gen-7")
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, status)
        val now = System.currentTimeMillis()
        val detail = UnifiedTransferDetails.resolve(observed.key, listOf(EnvironmentTransferSnapshot(
            EnvironmentSnapshots.LOCAL, EnvironmentAvailability.LIVE, true, now, listOf(observed))), null, now)
        val port = LocalDetailsOperationsTest.FakePort(status)
        rule.setContent { ChunksTheme { Surface {
            UnifiedTransferDetailPanel(detail, "Local", onBack = {}, privateOwnerScope = "local-render",
                startStop = { _, cell -> ActionTile("Start", ChunksColors.Green, {}, cell, icon = R.drawable.chunks_glyph_play, compact = true) },
                removal = { _, cell -> ActionTile("Remove", ChunksColors.Red, {}, cell, icon = R.drawable.chunks_glyph_remove, compact = true) },
                localOperations = {
                    LocalStoppedRecheckControl(io.github.gamesbyian.chunks.engine.LocalFolderOwner(
                        io.github.gamesbyian.chunks.model.TorrentIdentity("a".repeat(40), null), "render", "/fixture")) { null }
                    LocalDetailsOperations(status.infoHash, current = true, stale = false, engine = { port },
                        removeHosted = true, copyOwner = DetailCopyOwner(Unit) { true }, reviewedRegistration = observed)
                })
        } } }
        rule.waitForIdle()
        views("local")
    }

    @Test fun protocolViews() {
        val client = DetailsFixtureClient()
        val hash = client.hash
        val id = io.github.gamesbyian.chunks.model.EnvironmentId("render-transmission")
        val key = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(id, hash)
        val now = System.currentTimeMillis()
        val row = io.github.gamesbyian.chunks.model.UnifiedTransferObservation(key = key, displayName = "Field recordings",
            originalName = "Field recordings", sizeBytes = 240_000_015, progressPpm = 375_000, started = true,
            downloadBytesPerSecond = 900_000, uploadBytesPerSecond = 0, peers = 12, hasError = false, ratioThousandths = 120,
            reportedSaveFolder = "/d")
        val detail = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(id, EnvironmentAvailability.LIVE, true, now,
            listOf(row))), null, now)
        rule.setContent { ChunksTheme { Surface {
            UnifiedTransferDetailPanel(detail, "Seedbox", onBack = {}, privateOwnerScope = "remote-render",
                removal = { _, cell -> ActionTile("Remove", ChunksColors.Red, {}, cell, icon = R.drawable.chunks_glyph_remove, compact = true) },
                exactServerOperations = {
                    ProtocolClientOperationsPanel(hash = hash, clientLabel = "Seedbox", sourceClientId = "render", observedStarted = true,
                        current = true, sourceGeneration = "render", receiptOwner = ProtocolOperationReceiptOwner(),
                        createOperations = { ClientOperations(client, 3, 1) }, onChanged = {}, removeHosted = true,
                        observedDownloadDirectory = "/d", transferName = "Field recordings", copyOwner = DetailCopyOwner(Unit, "remote-render") { true })
                })
        } } }
        rule.waitForIdle()
        views("protocol")
    }
}
