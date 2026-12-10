package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O037/O043: switching between normal and alternative limits is one exact write, verified by readback with every
 * limit unchanged, refused on a stale review or a client without alternative limits, and never re-sent.
 * Real daemons: `RealClientInteropTest` `speed_mode` and `schedule_effect`.
 */
class ClientSpeedModeEditorTest {
    private val normal = NativeBandwidth(
        NativeBandwidth.Limit(true, 72_704), NativeBandwidth.Limit(false, 44_032),
        NativeBandwidth.Alternate(false, 19_456, 11_264), 1024)
    private val alternative = normal.copy(alternate = normal.alternate!!.copy(enabled = true))

    private class Scripted(
        vararg reads: NativeBandwidth?,
        val failure: Exception? = null,
        val apply: (Boolean) -> NativeBandwidth? = { null }
    ) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        private val pending = ArrayDeque(reads.toList())
        private var current: NativeBandwidth? = reads.last()
        val writes = mutableListOf<Boolean>()
        override suspend fun nativeBandwidth(): NativeBandwidth? =
            if (pending.isNotEmpty()) pending.removeFirst().also { current = it } else current
        override suspend fun setAlternativeLimitsActive(reviewed: NativeBandwidth, active: Boolean) {
            writes += active
            failure?.let { throw it }
            apply(active)?.let { pending.clear(); current = it }
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private fun editor(client: TorrentClient) = ClientSpeedModeEditor(client, readbackAttempts = 3, readbackDelayMillis = 0)

    @Test fun oneExactWriteIsVerifiedOnlyWithEveryLimitAsReviewed() = runBlocking {
        val client = Scripted(normal, apply = { alternative })
        assertEquals(SettingEditOutcome.Verified(alternative), editor(client).apply(normal, true))
        assertEquals(listOf(true), client.writes)

        // The mode changed, but so did a limit: not verified.
        val drifted = alternative.copy(download = NativeBandwidth.Limit(true, 1_024))
        val moved = Scripted(normal, apply = { drifted })
        assertTrue(editor(moved).apply(normal, true) is SettingEditOutcome.Pending)
        assertEquals("never re-sent", listOf(true), moved.writes)
    }

    @Test fun anAlreadyActiveModeOrAStaleReviewSendsNothing() = runBlocking {
        val same = Scripted(alternative)
        assertEquals(SettingEditOutcome.Unchanged(alternative), editor(same).apply(alternative, true))
        assertTrue(same.writes.isEmpty())

        // The schedule switched the client after the person reviewed it.
        val switched = Scripted(alternative)
        assertEquals(SettingEditOutcome.ChangedSinceReview(alternative), editor(switched).apply(normal, false))
        assertTrue(switched.writes.isEmpty())
    }

    @Test fun aClientWithoutAlternativeLimitsOrWithoutAnExactSetIsRefused() = runBlocking {
        val none = normal.copy(alternate = null)
        val plain = Scripted(none)
        assertTrue(editor(plain).apply(none, true) is SettingEditOutcome.Refused)
        assertTrue(plain.writes.isEmpty())

        // A qBittorrent without setSpeedLimitsMode answers 404: refused, and its toggle is never tried.
        val old = Scripted(normal, failure = ClientRefusedException("qBittorrent does not know this transfer or method"))
        assertTrue(editor(old).apply(normal, true) is SettingEditOutcome.Refused)
        assertEquals(listOf(true), old.writes)
    }

    @Test fun aLostReplyIsUncertainAndNotRepeated() = runBlocking {
        val lost = Scripted(normal, failure = IOException("reset"))
        assertTrue(editor(lost).apply(normal, true) is SettingEditOutcome.Uncertain)
        assertEquals(listOf(true), lost.writes)
    }

    @Test fun onlyTheModeMayDifferAfterTheWrite() {
        assertTrue(ClientSpeedModeEditor.unchangedExceptMode(normal, alternative))
        assertTrue(!ClientSpeedModeEditor.unchangedExceptMode(normal,
            alternative.copy(alternate = alternative.alternate!!.copy(uploadBytesPerSecond = 1_024))))
        assertTrue(!ClientSpeedModeEditor.unchangedExceptMode(normal, normal.copy(alternate = null)))
    }
}
