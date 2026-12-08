package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferDetailCopyOwnerTest {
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
