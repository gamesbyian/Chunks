package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RoutingHistoryTest {
    private val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
    private val hash = "a".repeat(40)
    private val row = ClientTorrent(hash, "example", ClientRunState.STOPPED, null, null, null, null, null)

    @Test fun pendingNamesStayScopedToTheVerifiedManualRoute() {
        val history = RoutingHistory(root, "local", "two", hash)
        val names = listOf(PendingRouteName(1, "a.mkv", "Preferred [1080p].mkv"))
        assertFalse(names.toString().contains("Preferred"))
        assertThrows(IllegalArgumentException::class.java) { PendingRouteName(1, "a", "../path") }
        val attempt = requireNotNull(history.begin(RoutingHistory.Match.MANUAL))
        assertFalse(history.settle(attempt, RoutingHistory.Copy.UNCONFIRMED, null, names = names))
        assertTrue(history.settle(attempt, RoutingHistory.Copy.VERIFIED, null, names = names))
        val reopened = RoutingHistory(root, "local", "two", hash)
        val entry = requireNotNull(reopened.read().getOrThrow())
        assertEquals(names, entry.pendingNames)
        assertNull(RoutingHistory(root, "two", "local", hash).read().getOrThrow())
        assertFalse(history.forgetNames(entry) { false })
        assertTrue(history.forgetNames(entry) { true })
        assertEquals(entry.copy(pendingNames = emptyList()), reopened.read().getOrThrow())
        val second = requireNotNull(history.begin(RoutingHistory.Match.MANUAL))
        assertFalse(history.forgetNames(entry) { true })
        assertTrue(history.settle(second, RoutingHistory.Copy.VERIFIED, null, names = names) { false })
        assertTrue(reopened.read().getOrThrow()!!.pendingNames.isEmpty())
    }

    @Test fun oversizedEvidenceStaysUnreadableAndCannotBeReplacedByAnotherAttempt() {
        val work = root.resolve("route-size-test").apply { mkdirs() }
        val history = RoutingHistory(work, "source", "destination", hash)
        assertNotNull(history.begin(RoutingHistory.Match.MANUAL))
        val record = requireNotNull(work.listFiles()).single()
        val oversized = ByteArray(16 * 1024 + 1) { 'x'.code.toByte() }
        record.writeBytes(oversized)
        assertTrue(history.review().unreadable)
        assertNull(history.begin(RoutingHistory.Match.MANUAL))
        assertArrayEquals(oversized, record.readBytes())
    }

    @Test fun presentationOutcomeRemainsDirectionalAfterRecheckingAndRequiresVerifiedCopy() {
        val history = RoutingHistory(root, "one", "two", hash)
        for (art in io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt.values()) {
            val first = requireNotNull(history.begin(RoutingHistory.Match.MANUAL))
            assertFalse(history.settle(first, RoutingHistory.Copy.UNCONFIRMED, null, art))
            assertTrue(history.settle(first, RoutingHistory.Copy.VERIFIED, null, art))
            val reopened = RoutingHistory(root, "one", "two", hash)
            val saved = requireNotNull(reopened.read().getOrThrow())
            assertEquals(art, saved.art)
            assertTrue(reopened.update(saved, RoutingHistory.Check(row.runState, null, RoutingHistory.Directory.UNKNOWN)))
            assertEquals(art, history.read().getOrThrow()?.art)
            assertFalse(history.settle(first, RoutingHistory.Copy.VERIFIED, null, null))
            assertNull(RoutingHistory(root, "two", "one", hash).read().getOrThrow())
        }
    }

    @Test fun exactDirectionAndLateReadsCannotOverwriteNewAttempts() {
        val history = RoutingHistory(root, "one", "two", hash)
        val first = requireNotNull(history.begin(RoutingHistory.Match.SUGGESTED))
        val reopened = RoutingHistory(root, "one", "two", hash)
        assertEquals(first, reopened.read().getOrThrow())
        assertNull(RoutingHistory(root, "two", "one", hash).read().getOrThrow())
        assertNull(RoutingHistory(root, "one", "other", hash).read().getOrThrow())
        val next = requireNotNull(reopened.begin(RoutingHistory.Match.OVERRIDE))
        assertFalse(history.update(first, RoutingHistory.Check(row.runState, row.runState, RoutingHistory.Directory.UNKNOWN)))
        assertTrue(history.update(next, RoutingHistory.Check(null, row.runState, RoutingHistory.Directory.UNKNOWN)))
        val saved = requireNotNull(reopened.read().getOrThrow())
        assertEquals(RoutingHistory.Seen.TARGET_ONLY, saved.seen)
        assertEquals(RoutingHistory.Copy.REQUESTED, saved.copy)
    }

    @Test fun bothOwnersMustRemainCurrentBetweenReads() = runBlocking {
        var active = true
        assertNull(RoutingHistory.inspect(hash, { active }, { active = false; row }, { error("Withdrawn") }))
        assertNull(RoutingHistory.inspect(hash, { true }, { row.copy(hash = "b".repeat(40)) }, { error("Wrong owner") }))
        assertEquals(RoutingHistory.Seen.BOTH, RoutingHistory.inspect(hash, { true }, { row }, { row })?.seen)
        assertEquals(RoutingHistory.Seen.SOURCE_ONLY, RoutingHistory.inspect(hash, { true }, { row }, { null })?.seen)
        assertEquals(RoutingHistory.Seen.TARGET_ONLY, RoutingHistory.inspect(hash, { true }, { null }, { row })?.seen)
        assertEquals(RoutingHistory.Seen.NEITHER, RoutingHistory.inspect(hash, { true }, { null }, { null })?.seen)
    }

    @Test fun compareReportedPathWithoutSavingItOrGrantingReplay() = runBlocking {
        val path = "/private/downloads"
        val proof = io.github.gamesbyian.chunks.rpc.LateRoute.Evidence(5,
            io.github.gamesbyian.chunks.model.SmartRoutingPreview.Kind.MUSIC, 93, "1".repeat(64),
            io.github.gamesbyian.chunks.storage.sha256("$hash:$path".encodeToByteArray()))
        suspend fun sample(place: String?) = requireNotNull(RoutingHistory.inspect(hash, { true }, { row },
            { row.copy(runState = ClientRunState.DOWNLOADING, downloadDirectory = place) }, proof))
        assertEquals(RoutingHistory.Directory.DIFFERENT, sample("$path/").directory)
        assertEquals(RoutingHistory.Directory.UNKNOWN, sample(null).directory)
        val observed = sample(path)
        assertEquals(RoutingHistory.Directory.SAME, observed.directory)
        val history = RoutingHistory(root, "one", "two", hash)
        val requested = requireNotNull(history.begin(RoutingHistory.Match.AUTOMATIC))
        assertTrue(history.record(requested, proof))
        val v2 = history.read().getOrThrow()!!
        assertTrue(history.update(v2, observed))
        val saved = history.read().getOrThrow()!!
        assertEquals(observed, saved.check)
        assertFalse(saved.encode().contains(path))
        assertEquals(ClientRunState.DOWNLOADING, saved.check?.destination)
        assertEquals(RoutingHistory.Copy.REQUESTED, saved.copy)
        assertNull(history.begin(RoutingHistory.Match.AUTOMATIC))
        assertThrows(IllegalArgumentException::class.java) { RoutingHistory.decode(saved.encode().replace("|BOTH|", "|NEITHER|")) }
        Unit
    }

    @Test fun automaticEvidencePrecedesSettlementAndAnUnknownResultBlocksAnotherGrant() {
        val history = RoutingHistory(root, "one", "two", hash)
        val first = requireNotNull(history.begin(RoutingHistory.Match.AUTOMATIC))
        assertNull(history.begin(RoutingHistory.Match.AUTOMATIC))
        assertFalse(history.settle(first, RoutingHistory.Copy.VERIFIED, null))
        val proof = io.github.gamesbyian.chunks.rpc.LateRoute.Evidence(5,
            io.github.gamesbyian.chunks.model.SmartRoutingPreview.Kind.MUSIC, 93, "1".repeat(64), "2".repeat(64))
        assertTrue(history.record(first, proof))
        assertFalse(history.record(first, proof))
        val reopened = RoutingHistory(root, "one", "two", hash)
        val observed = reopened.read().getOrThrow()!!
        assertEquals(proof, observed.evidence)
        assertTrue(reopened.update(observed, RoutingHistory.Check(row.runState, row.runState, RoutingHistory.Directory.UNKNOWN)))
        assertTrue(history.settle(first, RoutingHistory.Copy.VERIFIED, TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET))
        assertFalse(history.settle(first, RoutingHistory.Copy.REFUSED, null))
        val done = reopened.read().getOrThrow()!!
        assertEquals(RoutingHistory.Seen.BOTH, done.seen)
        assertEquals(TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET, done.alias)
        assertNull(reopened.begin(RoutingHistory.Match.AUTOMATIC))
        val manual = requireNotNull(reopened.begin(RoutingHistory.Match.MANUAL))
        assertTrue(history.settle(manual, RoutingHistory.Copy.REFUSED, null))
        val review = reopened.review()
        assertFalse(review.unreadable)
        assertEquals(manual.id, review.latest?.id)
        assertEquals(done, review.earlierAutomatic)
        assertNull(RoutingHistory(root, "one", "two", hash).begin(RoutingHistory.Match.AUTOMATIC))
        assertNull(RoutingHistory.decode("1|${first.id}|1|MANUAL|REQUESTED|UNCHECKED|0").evidence)
    }
}
