package io.github.gamesbyian.chunks.engine

import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * E1 (hybrid identity, see #2667): a hybrid whose v1 piece hashes and v2 file roots describe different
 * payloads must never read as complete on data that matches only one of them. The pinned native check
 * flags the disagreement as a torrent error with no verified piece; the app must surface that error and
 * must not report the check's 100% "current task" progress as completion.
 */
class LocalHybridContradictionEngineTest {
    @Test fun verifiedProgressDoesNotOverflowOrRoundUpToComplete() {
        org.junit.Assert.assertEquals(999999, LocalCompletionEvidence.verifiedProgress(Long.MAX_VALUE - 1, Long.MAX_VALUE))
        org.junit.Assert.assertEquals(500000, LocalCompletionEvidence.verifiedProgress(20_000_000_000_000, 40_000_000_000_000))
        org.junit.Assert.assertEquals(1000000, LocalCompletionEvidence.verifiedProgress(3, 3))
        org.junit.Assert.assertEquals(0, LocalCompletionEvidence.verifiedProgress(0, 0))
    }

    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        .also { it.start(); engines += it }

    private val layout = listOf("big.bin" to 100_000, "small.bin" to 5_000)

    private fun write(root: File, seed: Long, override: Pair<String, Long>? = null) {
        root.mkdirs()
        val random = Random(seed)
        for ((name, size) in layout) File(root, name).writeBytes(ByteArray(size).also { random.nextBytes(it) })
        if (override != null) {
            val size = layout.first { it.first == override.first }.second
            File(root, override.first).writeBytes(ByteArray(size).also { Random(override.second).nextBytes(it) })
        }
    }

    private fun build(root: File) = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()

    /** [target] with its v1 `pieces` string replaced by [source]'s (same length, same layout). */
    private fun spliceV1Pieces(target: ByteArray, source: ByteArray): ByteArray {
        fun span(bytes: ByteArray): Pair<Int, Int> {
            val key = "6:pieces".toByteArray()
            val at = (0..bytes.size - key.size).first { k -> key.indices.all { bytes[k + it] == key[it] } }
            var index = at + key.size
            var length = 0
            while (bytes[index] != ':'.code.toByte()) { length = length * 10 + (bytes[index] - '0'.code.toByte()); index++ }
            return index + 1 to length
        }
        val (targetStart, targetLength) = span(target)
        val (sourceStart, sourceLength) = span(source)
        check(targetLength == sourceLength)
        return target.copyOf().also { source.copyInto(it, targetStart, sourceStart, sourceStart + sourceLength) }
    }

    /** Adds [torrent] over the existing payload under [savePath], starts it and waits for the check to settle. */
    private fun checked(torrent: ByteArray, savePath: File): LocalTransferStatus {
        val engine = engine()
        val hash = (engine.addStopped(torrent, savePath) as LocalAddResult.AddedStopped).status.infoHash
        engine.resume(hash)
        val deadline = System.currentTimeMillis() + 30_000
        while (true) {
            val status = engine.status(hash)
            if (status != null && (status.error != null || status.state == LocalTransferState.SEEDING)) {
                Thread.sleep(500)
                return requireNotNull(engine.status(hash))
            }
            if (System.currentTimeMillis() > deadline) fail("check never settled: $status")
            Thread.sleep(50)
        }
    }

    @Test fun anHonestHybridChecksCompleteOnItsOwnPayload() {
        val data = File(temp.newFolder("honest"), "set").also { write(it, 1) }
        val status = checked(build(data), data.parentFile)
        assertEquals(null, status.error)
        assertEquals(LocalTransferState.SEEDING, status.state)
        assertEquals(1_000_000, status.progressPpm)
        assertEquals(status.wantedBytes, status.doneBytes)
    }

    @Test fun aHybridWhoseV2RootsDescribeOtherDataIsAnErrorNotComplete() {
        val data = File(temp.newFolder("data"), "set").also { write(it, 1) }
        val other = File(temp.newFolder("other"), "set").also { write(it, 2) }
        assertContradictionRefused(spliceV1Pieces(build(other), build(data)), data.parentFile)
    }

    /** Only the sub-piece file's v2 root disagrees: v1 pieces still match every byte on disk. */
    @Test fun aHybridWhoseOnlyDisagreementIsASubPieceFileRootIsStillAnError() {
        val data = File(temp.newFolder("data"), "set").also { write(it, 1) }
        val other = File(temp.newFolder("small"), "set").also { write(it, 1, "small.bin" to 9) }
        assertContradictionRefused(spliceV1Pieces(build(other), build(data)), data.parentFile)
    }

    private fun assertContradictionRefused(torrent: ByteArray, savePath: File) {
        val status = checked(torrent, savePath)
        assertNotNull("the disagreement is surfaced", status.error)
        assertNotEquals(LocalTransferState.SEEDING, status.state)
        assertNotEquals(LocalTransferState.FINISHED, status.state)
        assertNotEquals("an errored check is not completion", 1_000_000, status.progressPpm)
        assertTrue("no verified payload: ${status.doneBytes}", status.doneBytes < status.wantedBytes)
    }
}
