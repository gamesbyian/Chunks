package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferDetailCopyOwnerTest {
    @Test fun pureV2LocalIdAndFullHashAreDistinctAndRemoteCopyRemainsFull() {
        val digest = "a".repeat(40) + "b".repeat(24)
        val key = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, digest)
        val row = UnifiedTransferObservation(key, "Episode", "Episode", sizeBytes = null, progressPpm = null,
            started = false, downloadBytesPerSecond = null, uploadBytesPerSecond = null, peers = null)
        assertEquals(digest, key.infoHash)
        assertEquals(digest, key.storedIdentity())
        assertEquals(digest.take(40), transferDetailCopyValues(row, null).toMap()["Copy Local transfer ID"])
        val remote = UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("server"), digest)
        assertEquals(digest, transferDetailCopyValues(row.copy(key = remote), null).toMap()["Copy infohash"])
    }

    @Test fun exactCopyValuesPreserveUnicodeAndSubsecondDatesAndOmitUnknownValues() {
        val key = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, "a".repeat(40))
        val observation = UnifiedTransferObservation(key, "Café 雪", "Original café", sizeBytes = 1025,
            progressPpm = null, started = false, downloadBytesPerSecond = 2049, uploadBytesPerSecond = null,
            peers = null, addedAtEpochMillis = 4567L)
        val values = transferDetailCopyValues(observation, 8901L).toMap()
        assertEquals("Café 雪", values["Copy display name"])
        assertEquals("Original café", values["Copy original torrent name"])
        assertEquals("1025", values["Copy exact size in bytes"])
        assertEquals("2049", values["Copy download rate in bytes per second"])
        assertEquals("1970-01-01T00:00:04.567Z", values["Copy added time in UTC"])
        assertEquals("1970-01-01T00:00:08.901Z", values["Copy last observation time in UTC"])
        assertEquals(transferAtAGlance(observation), values["Copy reported transfer status"])
        assertFalse(values.containsKey("Copy upload rate in bytes per second"))
        assertFalse(transferDetailCopyValues(observation, null).any { it.first == "Copy last observation time in UTC" })
    }

    @Test fun lockFocusOrStaleObservationCannotAuthorizeCopy() {
        val key = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, "a".repeat(40))
        val detail = UnifiedTransferDetail(
            key, TransferDetailReadState.CURRENT,
            UnifiedTransferObservation(key, "Archive", "Archive", sizeBytes = null, progressPpm = null,
                started = null, downloadBytesPerSecond = null, uploadBytesPerSecond = null, peers = null),
            System.currentTimeMillis(), emptyList()
        )
        val engine = Any()
        var focused = true
        var allowed = true
        fun owner(value: UnifiedTransferDetail) = detailCopyOwner(
            value, engine, remote = null, protocol = null,
            isCurrent = { focused }, localCurrent = { allowed },
            remoteCurrent = { error("Unexpected remote check") },
            protocolCurrent = { error("Unexpected typed check") }
        )
        val active = requireNotNull(owner(detail))
        assertTrue(active.current())
        allowed = false
        assertFalse(active.current())
        allowed = true
        focused = false
        assertFalse(active.current())
        focused = true
        assertFalse(requireNotNull(owner(detail.copy(observedAtEpochMillis = 0))).current())
        assertNull(owner(detail.copy(readState = TransferDetailReadState.LOCKED)))
        assertNull(owner(detail.copy(readState = TransferDetailReadState.OFFLINE)))
    }
}
