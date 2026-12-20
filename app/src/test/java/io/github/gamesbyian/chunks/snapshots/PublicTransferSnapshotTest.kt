package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PublicTransferSnapshotTest {
    private val hash = "ab".repeat(20)
    private val job = ClientTorrent(hash, "sample", ClientRunState.STOPPED, 123L, 0, 0, 0, "/private")
    private val topic = "magnet:?xt=urn:btih:$hash"
    private val link = "$topic&dn=sample&tr=https%3A%2F%2Ftracker.invalid%2Fannounce"

    @Test fun publicFallbackRechecksBeforeSharingAndOpensOneAddDraft() = runBlocking {
        for (source in listOf(SnapshotManifestV1.Source.TRANSMISSION, SnapshotManifestV1.Source.DELUGE,
            SnapshotManifestV1.Source.BIGLYBT_MAGNET)) {
            suspend fun capture(uri: String) = publicTransferSnapshot(source, hash to job.name, Instant.EPOCH,
                { assertEquals(hash, it); job }, { ClientAddSource.Magnet(uri) }, { true })
            val bytes = capture(link)
            assertArrayEquals(bytes, capture(link))
            assertFalse(bytes.contentEquals(capture(link.replace("tracker", "changed"))))
            val checked = SnapshotManifestV1.decode(bytes)
            assertEquals(source, checked.manifest.source)
            val item = checked.manifest.items.single()
            assertNull(item.sourceDirectoryHint)
            assertEquals(link, SnapshotAddDraft.Magnet.prepare(checked, item).link)
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotManifestV1.encode(checked.manifest.copy(items = listOf(item.copy(sourceDirectoryHint = "/private"))), emptyMap())
            }
            for (bad in listOf(topic, "$link&so=1", "$topic&tr=http://user:secret@tracker.invalid/",
                "$link&xt=urn:btmh:1220${"b".repeat(64)}", "$topic&tr=file:///private",
                link.replace(hash, "cd".repeat(20)))) {
                assertTrue(runCatching { capture(bad) }.isFailure)
            }
        }
    }

    @Test fun staleSelectionAndReplacedOrPrivateSourceLeaveNoFile() = runBlocking {
        var reads = 0
        var fetches = 0
        suspend fun attempt(name: String, available: Boolean = true) = publicTransferSnapshot(
            SnapshotManifestV1.Source.DELUGE, hash to name, Instant.EPOCH,
            { if (++reads == 2) job.copy(name = "replacement") else job },
            { fetches++; if (available) ClientAddSource.Magnet(link) else null }, { true })
        assertTrue(runCatching { attempt("unknown") }.isFailure)
        assertEquals(0, fetches)
        reads = 0
        assertTrue(runCatching { attempt("sample") }.isFailure)
        assertEquals(2, reads)
        assertTrue(runCatching { attempt("sample", false) }.isFailure)
        assertEquals(2, fetches)
    }
}
