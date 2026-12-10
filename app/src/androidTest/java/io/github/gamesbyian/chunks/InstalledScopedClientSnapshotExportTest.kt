package io.github.gamesbyian.chunks

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledScopedClientSnapshotExportTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun exactQbittorrentDetailsExportsInventoryUntilOriginalsReceiveTheirOwnConsent() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val owned = OwnedDiagnosticExportProvider.folder(context)
        val before = owned.listFiles().orEmpty().map { it.name }.toSet()
        val original = ("d8:announce14:http://ignored4:infod6:lengthi5e4:name8:test.txt12:piece lengthi16384e" +
            "6:pieces20:01234567890123456789ee").encodeToByteArray()
        val hash = TorrentMetainfoReader.preview(original).infoHashV1
        val profileId = "9".repeat(64)
        val calls = AtomicInteger()
        val reads = QBittorrentReadOnlyRpc.Wire { request ->
            when (request.url.path) {
                "/api/v2/auth/login" -> {
                    assertEquals("POST", request.method)
                    assertNull(request.cookie)
                    calls.incrementAndGet()
                    QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("SID=interop_fixture")))
                }
                "/api/v2/torrents/export" -> {
                    assertEquals("GET", request.method)
                    assertEquals("hash=$hash", request.url.rawQuery)
                    assertEquals("SID=interop_fixture", request.cookie)
                    calls.incrementAndGet()
                    QBittorrentReadOnlyRpc.Response(200, "", raw = original)
                }
                else -> error("Snapshot attempted an unrelated client request")
            }
        }
        val export = AtomicReference<Intent>()
        val chooserMonitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                export.set(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        val profile = CombinedReadOnlyProtocolProfile(profileId, RemoteBackendKind.QBITTORRENT,
            "Fixture qBittorrent", 1000L,
            operations = { ClientOperations(QBittorrentClient(RemoteCredentials("https://fixtures.invalid/",
                "fixture", "test-only"), reads)) },
            inspect = { error("The fixture represents an already verified Details observation") })
        val transfer = UnifiedTransferObservation(
            UnifiedTransferKey.of(EnvironmentId(profileId), hash), "Private display alias", "test.txt",
            sizeBytes = 5, progressPpm = 0, started = false, downloadBytesPerSecond = 0,
            uploadBytesPerSecond = 0, peers = null, reportedSaveFolder = "/private/source-folder")
        instrumentation.addMonitor(chooserMonitor)
        try {
            compose.setContent {
                ChunksTheme {
                    ScopedClientSnapshotExport(profile, transfer, 1000L, DetailCopyOwner(profile to hash) { true })
                }
            }
            fun press(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
            fun readArchive(): SnapshotManifestV1.Verified {
                val refused = hasText("Could not verify and share this snapshot.", substring = true)
                fun shareFailed() = compose.onAllNodes(refused).fetchSemanticsNodes().isNotEmpty()
                compose.waitUntil(20_000) { export.get() != null || shareFailed() }
                assertFalse("Snapshot export reported a failure before the chooser", shareFailed())
                val chooser = requireNotNull(export.getAndSet(null))
                assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                val send = requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
                assertEquals(Intent.ACTION_SEND, send.action)
                val mask = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags and mask)
                val uri = requireNotNull(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
                val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
                return SnapshotManifestV1.decode(bytes).also {
                    assertEquals(SnapshotManifestV1.Source.QBITTORRENT, it.manifest.source)
                    assertEquals(hash, it.manifest.items.single().infoHashV1)
                    assertEquals("test.txt", it.manifest.items.single().originalName)
                    assertNull(it.manifest.items.single().sourceDirectoryHint)
                    assertNull(it.manifest.items.single().settings)
                }
            }
            press("Save transfer snapshot…")
            assertEquals(0, calls.get())
            press("Share inventory snapshot")
            assertEquals(1, readArchive().inventoryOnlyCount)
            assertEquals(0, calls.get())
            press("Include verified original .torrent definitions when available")
            assertEquals(0, calls.get())
            press("Share snapshot with verified originals")
            val enriched = readArchive()
            assertEquals(1, enriched.restorableCount)
            assertArrayEquals(original, enriched.verifiedMetainfo(hash))
            assertEquals(2, calls.get())
        } finally {
            instrumentation.removeMonitor(chooserMonitor)
            owned.listFiles().orEmpty().filter { it.name !in before && it.name.endsWith(".chunksnap") }.forEach { it.delete() }
        }
    }
}
