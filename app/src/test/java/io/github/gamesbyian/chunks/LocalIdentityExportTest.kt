package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.BatchMagnetHandoff
import io.github.gamesbyian.chunks.model.TorrentIdentity
import org.junit.Assert.*
import org.junit.Test

class LocalIdentityExportTest {
    private val v1 = "a".repeat(40)
    private val v2 = "b".repeat(64)
    private val prefix = v2.take(40)
    private val pure = LocalTransferStatus(prefix, "track&tr=secret", LocalTransferState.FINISHED, true,
        1_000_000, 10, 10, 0, 0, 0, "/place", null, nativeReviewToken = "first",
        verifiedV2Identity = TorrentIdentity(null, v2))

    @Test fun completeTopicsAreIndependentOfTheLegacyKeyAndNamesAreOptIn() {
        val hybrid = pure.copy(infoHash = v1, verifiedV2Identity = TorrentIdentity(v1, v2))
        val rows = listOf(pure.magnetRow(), hybrid.magnetRow())
        val report = requireNotNull(BatchMagnetHandoff.prepare(rows, rows.map { it.infoHash }, false))
        assertEquals("magnet:?xt=urn:btmh:1220$v2\nmagnet:?xt=urn:btih:$v1&xt=urn:btmh:1220$v2\n",
            report.bytes.decodeToString())
        val title = requireNotNull(BatchMagnetHandoff.prepare(rows, listOf(rows.first().infoHash), true))
        assertTrue(title.bytes.decodeToString().contains("&dn=track%26tr%3Dsecret"))
        assertNotEquals(rows.first(), pure.copy(nativeReviewToken = "second").magnetRow())
        assertEquals(TorrentIdentity(prefix, null), pure.copy(verifiedV2Identity = null).exportIdentity())
    }

    @Test fun unresolvedOrDifferentFullIdentityNeverFallsBackToBtih() {
        for (row in listOf(pure.copy(metadataKnown = false), pure.copy(identityUnresolved = true),
            pure.copy(nativeReviewToken = ""), pure.copy(infoHash = v1))) {
            assertNull(row.exportIdentity())
            val candidate = row.magnetRow()
            assertNull(BatchMagnetHandoff.prepare(listOf(candidate), listOf(candidate.infoHash), false))
        }
        val collision = pure.copy(verifiedV2Identity = TorrentIdentity(null, prefix + "e".repeat(24)))
        val key = pure.magnetRow().infoHash
        assertNull(BatchMagnetHandoff.prepare(listOf(collision.magnetRow()), listOf(key), false))
        assertNull(BatchMagnetHandoff.prepare(listOf(pure.magnetRow().copy(infoHash = prefix)), listOf(prefix), false))
    }
}
