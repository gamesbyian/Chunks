package io.github.gamesbyian.chunks.snapshots

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class SelectedClientInventoryTest {
    @get:Rule val rule = createComposeRule()

    @Test fun cancelAndChangedRegistrationNeverShareAndNewReviewExportsOnlyDisplayedInventory() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val app = shadowOf(context)
        val reads = AtomicInteger()
        val hash = "a1".repeat(20)
        val source = SnapshotManifestV1.Source.ARIA2
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val before = folder.list().orEmpty().toSet()
        rule.setContent {
            androidx.compose.foundation.layout.Column {
                SelectedClientInventory(source, "aria2", "Review me", hash, true, { true }) {
                    reads.incrementAndGet() != 3
                }
            }
        }
        fun await(text: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text).fetchSemanticsNodes().size == 1
        }
        fun review() {
            rule.onNodeWithText("Review aria2 inventory snapshot").assertHeightIsAtLeast(48.dp).performClick()
            await("Share inventory file")
            rule.onNodeWithText(hash).assertExists()
            rule.onNodeWithText("Review me").assertExists()
        }
        review()
        rule.onNodeWithText("Cancel inventory share").performClick()
        assertEquals(1, reads.get())
        assertNull(app.peekNextStartedActivity())
        review()
        rule.onNodeWithText("Share inventory file").performClick()
        await("Could not verify this snapshot. Refresh Details before sharing again.")
        assertEquals(3, reads.get())
        assertNull(app.peekNextStartedActivity())
        assertEquals(before, folder.list().orEmpty().toSet())
        review()
        rule.onNodeWithText("Share inventory file").performClick()
        // Drive Compose through its I/O continuation and verify both the notice
        // and the independent platform handoff, including the exact grant below.
        await("Opened sharing for one inventory record. Saving depends on the receiving app.")
        assertNotNull(app.peekNextStartedActivity())
        assertEquals(5, reads.get())
        val chooser = requireNotNull(app.nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val share = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, share.action)
        assertEquals("application/octet-stream", share.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, share.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        val uri = requireNotNull(share.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(uri, share.clipData?.getItemAt(0)?.uri)
        assertEquals(OwnedDiagnosticExportProvider.authority(context), uri.authority)
        val output = File(folder, requireNotNull(uri.lastPathSegment))
        val verified = SnapshotManifestV1.decode(output.readBytes())
        assertEquals(source, verified.manifest.source)
        assertEquals(SnapshotManifestV1.Item(hash, "Review me", SnapshotManifestV1.Recovery.INVENTORY),
            verified.manifest.items.single())
        assertEquals(0, verified.restorableCount)
    }
}
