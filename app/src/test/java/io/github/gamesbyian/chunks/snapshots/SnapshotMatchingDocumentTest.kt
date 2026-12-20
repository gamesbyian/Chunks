package io.github.gamesbyian.chunks.snapshots

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.LocalAddAttemptOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotMatchingDocumentTest {
    @get:Rule val rule = createComposeRule()

    @Test fun suppliedFileReachesAddWithoutArchiveLinkAndCannotOverwriteTheDraft() {
        val owner = LocalAddAttemptOwner()
        val torrent = ("d4:infod6:lengthi5e4:name8:test.txt12:piece lengthi16384e" +
            "6:pieces20:01234567890123456789ee").toByteArray()
        val hash = requireNotNull(TorrentMetainfoReader.reviewLocalFile(torrent).infoHashV1)
        val item = SnapshotManifestV1.Item(hash, "test.txt", SnapshotManifestV1.Recovery.MAGNET,
            "magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Ftracker.invalid%2Fannounce")
        val snapshot = SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-10-27T19:00:00Z", SnapshotManifestV1.Source.TRANSMISSION, listOf(item)), emptyMap())
        var request = -1
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) { request = requestCode }
            }
        }
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme { SnapshotDocumentInspectScreen({ owner.stageSnapshotSource(it) }, {}) }
            }
        }
        fun pick(label: String, filename: String, bytes: ByteArray) {
            val uri = Uri.parse("content://fixture/$filename")
            shadowOf(resolver).registerInputStream(uri, bytes.inputStream())
            request = -1
            rule.onNodeWithText(label).performScrollTo().performClick()
            rule.runOnIdle { TransferPrivacyRuntime.onBackground() }
            rule.runOnIdle { TransferPrivacyRuntime.onForeground() }
            rule.runOnIdle {
                check(request >= 0)
                registry.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        fun await(label: String) = rule.waitUntil(15_000) {
            rule.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val choose = "Choose matching .torrent for Add"
        pick("Choose .chunksnap file", "source.chunksnap", snapshot)
        await(choose)
        pick(choose, "mismatch.torrent", torrent.decodeToString().replace("test.txt", "next.txt").toByteArray())
        await("Choose a readable .torrent")
        assertNull(owner.reviewedTorrent.value)
        pick(choose, "matching.torrent", torrent)
        rule.waitUntil(15_000) { owner.reviewedTorrent.value != null }
        val reviewed = requireNotNull(owner.reviewedTorrent.value)
        assertArrayEquals(torrent, reviewed.bytes)
        assertNull(reviewed.originalDocument)
        assertEquals(0, reviewed.preview.trackerCount)
        assertTrue(owner.sourceDraft.value.isBlank())
        pick(choose, "another.torrent", torrent)
        await("Check the current Add draft")
        assertSame(reviewed, owner.reviewedTorrent.value)
    }
}
