package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

/** The shared client-wide bandwidth edit contract; adapter wire shapes and real daemons are separate tiers. */
class ClientBandwidthEditorTest {
    private val reviewed = NativeBandwidth(
        NativeBandwidth.Limit(true, 72_704), NativeBandwidth.Limit(false, 44_032),
        NativeBandwidth.Alternate(false, 19_456, 11_264), 1024)

    /** Reads come from [reads] in order (the last one repeats); each write is recorded and applied by [apply]. */
    private class Scripted(
        vararg reads: NativeBandwidth?,
        val failure: Exception? = null,
        val apply: (NativeBandwidth, BandwidthField, BandwidthTarget) -> NativeBandwidth? = { _, _, _ -> null }
    ) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        private val pending = ArrayDeque(reads.toList())
        private var current: NativeBandwidth? = reads.last()
        var readCount = 0
        val writes = mutableListOf<Pair<BandwidthField, BandwidthTarget>>()
        override suspend fun nativeBandwidth(): NativeBandwidth? {
            readCount++
            return if (pending.isNotEmpty()) pending.removeFirst().also { current = it } else current
        }
        override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
            writes += field to target
            failure?.let { throw it }
            apply(reviewed, field, target)?.let { pending.clear(); current = it }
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

    private fun editor(client: TorrentClient) = ClientBandwidthEditor(client, readbackAttempts = 3, readbackDelayMillis = 0)

    @Test fun oneWriteOfOneFieldIsVerifiedOnlyWithEveryOtherFieldAsReviewed() = runBlocking {
        val after = reviewed.copy(upload = NativeBandwidth.Limit(true, 8_192))
        val client = Scripted(reviewed, apply = { _, _, _ -> after })
        assertEquals(BandwidthEditOutcome.Verified(after),
            editor(client).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192)))
        assertEquals(listOf(BandwidthField.UPLOAD to BandwidthTarget.Limit(8_192)), client.writes)
    }

    @Test fun aFreshReadThatDiffersFromTheReviewRefusesWithoutWriting() = runBlocking {
        val elsewhere = reviewed.copy(download = NativeBandwidth.Limit(true, 1_024))
        for (fresh in listOf(elsewhere, null)) {
            val client = Scripted(fresh)
            val outcome = editor(client).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192))
            assertEquals(BandwidthEditOutcome.ChangedSinceReview(fresh), outcome)
            assertTrue(client.writes.isEmpty())
        }
    }

    @Test fun anAlreadySatisfiedRequestSendsNothing() = runBlocking {
        val client = Scripted(reviewed)
        assertEquals(BandwidthEditOutcome.Unchanged(reviewed),
            editor(client).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Unlimited))
        assertEquals(BandwidthEditOutcome.Unchanged(reviewed),
            editor(client).apply(reviewed, BandwidthField.DOWNLOAD, BandwidthTarget.Limit(72_704)))
        assertTrue(client.writes.isEmpty())
    }

    @Test fun unrepresentableRequestsAreRefusedBeforeAnyRead() = runBlocking {
        val noAlternate = reviewed.copy(alternate = null)
        val cases = listOf(
            Triple(reviewed, BandwidthField.DOWNLOAD, BandwidthTarget.Limit(1_000)),
            Triple(reviewed, BandwidthField.DOWNLOAD, BandwidthTarget.Limit(0)),
            Triple(reviewed, BandwidthField.DOWNLOAD, BandwidthTarget.Limit(-1_024)),
            Triple(reviewed, BandwidthField.DOWNLOAD, BandwidthTarget.Limit(1024L * (Int.MAX_VALUE.toLong() + 1))),
            Triple(reviewed, BandwidthField.ALTERNATE_UPLOAD, BandwidthTarget.Unlimited),
            Triple(noAlternate, BandwidthField.ALTERNATE_DOWNLOAD, BandwidthTarget.Limit(1_024)),
        )
        for ((review, field, target) in cases) {
            val client = Scripted(review)
            assertTrue(editor(client).apply(review, field, target) is BandwidthEditOutcome.Refused)
            assertEquals(0, client.readCount)
            assertTrue(client.writes.isEmpty())
        }
    }

    @Test fun anAcknowledgedWriteThatAlsoChangedAnotherFieldIsPendingNotVerified() = runBlocking {
        val sideEffect = reviewed.copy(upload = NativeBandwidth.Limit(true, 8_192),
            alternate = reviewed.alternate!!.copy(enabled = true))
        val client = Scripted(reviewed, apply = { _, _, _ -> sideEffect })
        val outcome = editor(client).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192))
        assertEquals(BandwidthEditOutcome.Pending(sideEffect, "The client does not yet show exactly the requested limit"), outcome)
        assertEquals(1, client.writes.size)
    }

    @Test fun lostRepliesAreUncertainAndRefusalsAreDefiniteAndNeitherIsRetried() = runBlocking {
        val lost = Scripted(reviewed, failure = ClientWriteUncertainException("lost"))
        assertTrue(editor(lost).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192))
            is BandwidthEditOutcome.Uncertain)
        assertEquals(1, lost.writes.size)
        val declined = Scripted(reviewed, failure = ClientRefusedException("declined"))
        assertEquals(BandwidthEditOutcome.Refused("declined"),
            editor(declined).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192)))
        assertEquals(1, declined.writes.size)
        val unreadable = Scripted(reviewed, null, apply = { _, _, _ -> null })
        assertEquals(BandwidthEditOutcome.Uncertain("Could not read the client after the change"),
            editor(unreadable).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192)))
        assertEquals(1, unreadable.writes.size)
    }

    @Test fun aRevokedWriteOwnerSendsNothingAndCancellationPropagates() = runBlocking {
        val client = Scripted(reviewed)
        val revoked = try {
            withContext(RemoteWriteOwnerFence { false }) {
                editor(client).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192))
            }
            false
        } catch (_: CancellationException) { true }
        assertTrue(revoked)
        assertTrue(client.writes.isEmpty())
        val boundary = Scripted(reviewed)
        val stopped = try {
            withContext(ClientOperationWriteBoundary { throw CancellationException("lease ended") }) {
                editor(boundary).apply(reviewed, BandwidthField.UPLOAD, BandwidthTarget.Limit(8_192))
            }
            false
        } catch (_: CancellationException) { true }
        assertTrue(stopped)
        assertTrue(boundary.writes.isEmpty())
    }
}
