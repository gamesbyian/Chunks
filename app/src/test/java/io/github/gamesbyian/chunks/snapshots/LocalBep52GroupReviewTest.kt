package io.github.gamesbyian.chunks.snapshots

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.LocalDownloadPlace
import io.github.gamesbyian.chunks.LocalPlaceKind
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class LocalBep52GroupReviewTest {
    @get:Rule val rule = createComposeRule()

    @Test fun completeInventoryStillAllowsInspectionWithoutOfferingAnotherAdd() {
        val definitions = listOf("v2", "hybrid").map { format ->
            requireNotNull(javaClass.getResourceAsStream("/bep52/$format.torrent")).use { it.readBytes() }
        }
        val rows = definitions.map { bytes ->
            val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
            SnapshotManifestV1.Bep52Inventory(preview.identity, preview.name, hasDefinition = true)
        }
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-10-27T18:00:00Z",
            SnapshotManifestV1.Source.LOCAL, emptyList(), rows)
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(manifest,
            rows.zip(definitions).associate { (row, bytes) -> requireNotNull(row.identity.v2) to bytes }))
        val place = LocalDownloadPlace(LocalPlaceKind.APP_STORAGE, File("/chosen"), "Chosen", "")
        val existing = rows.mapIndexed { index, row ->
            SnapshotRestorePreviewV1.LocalObservation(row.identity.legacyLocator(), row.identity, "token$index", "/chosen")
        }
        val ready = mutableStateOf(false)
        val requests = mutableListOf<Boolean>()
        rule.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    LocalBep52GroupReview(archive, existing, 4L, place, ready.value) { group, checkOnly ->
                        assertFalse(group.eligible)
                        assertEquals(existing, group.before)
                        assertEquals(2, group.definitions.size)
                        requests += checkOnly
                    }
                }
            }
        }
        val check = rule.onNodeWithText("Check previous restores only")
        check.assertIsNotEnabled()
        rule.runOnIdle { ready.value = true }
        rule.onNodeWithText("Review 2 missing v2 and hybrid definitions").assertDoesNotExist()
        check.performClick()
        rule.runOnIdle { assertEquals(listOf(true), requests) }
    }
}
