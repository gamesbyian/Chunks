package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalIdentityConflictTest {
    @Test fun hybridWireAndResumeCollisionsOnlyRefuseAdmission() {
        val hybrid = TorrentIdentity("a".repeat(40), "b".repeat(64))
        for (other in listOf(
            TorrentIdentity(hybrid.v1, null),
            TorrentIdentity(null, hybrid.v2),
            TorrentIdentity("b".repeat(40), null),
            TorrentIdentity(null, "a".repeat(64)),
            TorrentIdentity("c".repeat(40), "b".repeat(40) + "d".repeat(24))
        )) {
            assertNotEquals(hybrid, other)
            assertTrue(other.conflictsWithLocal(hybrid))
            assertTrue(hybrid.conflictsWithLocal(other))
            assertEquals(other, TorrentIdentity.decode(other.encode()))
        }
        assertFalse(hybrid.conflictsWithLocal(TorrentIdentity("c".repeat(40), "d".repeat(64))))
        assertFalse(TorrentIdentity(hybrid.v1, null).conflictsWithLocal(TorrentIdentity("c".repeat(40), null)))
    }
}
