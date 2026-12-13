package io.github.gamesbyian.chunks.engine

import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetSocketAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * Installed Android two-process witness for the engine-owned resume
 * checkpoint (Android libtorrent4j + the SQLite resume database + real Os
 * fsync, unlike the JVM event-store tier). Owned by
 * `tools/installed_partial_resume_death.sh`; ordinary shards skip it.
 *
 * Phase `download-then-die`: a real throttled loopback seeder and a stopped
 * checked Add started explicitly, then `Process.killProcess` part-way through
 * with NO Stop, save or close — Android's low-memory kill. Phase `restore`:
 * a fresh app process restores the same disposable state directory; the job
 * must come back stopped with the pieces verified before the last checkpoint,
 * then finish to the exact source bytes. Only files under this test's own
 * app-private directory are created or removed.
 */
@RunWith(AndroidJUnit4::class)
class LocalPartialResumeProcessDeathInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val phase get() = InstrumentationRegistry.getArguments().getString("chunks_resume_death_phase")
    private val root get() = File(context.filesDir, "partial-resume-death-witness")
    private val receipt get() = File(root, "receipt.txt")

    private fun await(seconds: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Native fixture did not reach the required state" }
            Thread.sleep(20)
        }
    }

    private fun payload() = ByteArray(2 * 1024 * 1024) { (it * 37 % 251).toByte() }

    private fun exactBackingBytes(expected: ByteArray, actual: ByteArray): Long {
        var verified = 0L
        for (start in expected.indices step PIECE) {
            val end = minOf(start + PIECE, expected.size)
            if (end <= actual.size && (start until end).all { expected[it] == actual[it] }) {
                verified += end - start
            }
        }
        return verified
    }

    private fun liveHeapBytes(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    @Test fun downloadThenDie() {
        assumeTrue("Owned by installed_partial_resume_death.sh", phase == "download-then-die")
        root.deleteRecursively()
        val source = File(root, "source").apply { check(mkdirs()) }
        val file = File(source, "fixture.bin").apply { writeBytes(payload()) }
        val torrent = TorrentBuilder().path(file).pieceSize(PIECE).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true))
        seeder.start()
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 160 * 1024))
        val seed = (seeder.addStopped(torrent, source) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
        await(20) { seeder.status(seed)?.state == LocalTransferState.SEEDING }

        val destination = File(root, "destination").apply { check(mkdirs()) }
        val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, stateDirectory = File(root, "state"),
            resumeCheckpointIntervalMs = CHECKPOINT_MS))
        local.start()
        val hash = (local.addStoppedChecked(torrent, destination) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, local.resume(hash).outcome)
        assertTrue(local.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        val size = file.length()
        await(60) { (local.status(hash)?.doneBytes ?: 0L) >= size / 4 }
        val checkpointed = requireNotNull(local.status(hash)).doneBytes
        Thread.sleep(CHECKPOINT_MS * 5)
        val halted = requireNotNull(local.status(hash)).doneBytes
        check(halted < size) { "The fixture finished before the kill; nothing was interrupted" }
        receipt.writeText("$hash $checkpointed $halted $size\n")
        android.util.Log.i("ChunksResumeDeath", "CHUNKS_RESUME_DEATH: killing checkpointed=$checkpointed halted=$halted size=$size")
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    @Test fun restoreKeepsCheckpointedPieces() {
        assumeTrue("Owned by installed_partial_resume_death.sh", phase == "restore")
        val parts = receipt.readText().trim().split(" ")
        check(parts.size == 4 && parts[0].matches(Regex("[0-9a-f]{40}")))
        val hash = parts[0]
        val (checkpointed, halted, size) = parts.drop(1).map {
            check(it.matches(Regex("[0-9]{1,10}")))
            it.toLong()
        }
        assertTrue("The last live sample must be a later, still partial observation",
            checkpointed > 0L && checkpointed <= halted && halted < size)
        val expected = payload()
        val backingFile = File(root, "destination/fixture.bin")
        assertEquals(expected.size.toLong(), size)
        assertTrue("The killed fixture must leave bounded backing data",
            backingFile.isFile && backingFile.length() <= expected.size)
        // Both old peers are gone before this process starts. Filesystem
        // bytes now include any pieces written between the sample and kill.
        val onDisk = exactBackingBytes(expected, backingFile.readBytes())
        val corrupted = expected.copyOf().apply { this[PIECE] = (this[PIECE].toInt() xor 1).toByte() }
        assertEquals("A single corrupt backing piece must not count", size - PIECE,
            exactBackingBytes(expected, corrupted))
        assertTrue("The independent backing read must still witness an interrupted transfer",
            onDisk > 0L && onDisk < size)
        val state = File(root, "state")
        val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, stateDirectory = state))
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true))
        val pssBeforeKiB = Debug.getPss()
        val heapBefore = liveHeapBytes()
        val startedAt = SystemClock.elapsedRealtimeNanos()
        local.start()
        val engineStartNanos = SystemClock.elapsedRealtimeNanos() - startedAt
        val heapAfter = liveHeapBytes()
        val pssAfterKiB = Debug.getPss()
        seeder.start()
        try {
            assertTrue(local.restoreProblems.toString(), local.restoreProblems.isEmpty())
            await(20) { local.status(hash)?.state?.let { it != LocalTransferState.CHECKING } == true }
            val restored = requireNotNull(local.status(hash))
            android.util.Log.i("ChunksResumeDeath", "CHUNKS_RESUME_DEATH: backing restored=${restored.doneBytes} " +
                "verified=$onDisk checkpointed=$checkpointed prekill_sample=$halted size=$size")
            assertTrue("Restored jobs never start on their own", restored.stopped)
            assertTrue("Restored ${restored.doneBytes} of $size lost pieces verified before the last checkpoint " +
                "($checkpointed)", restored.doneBytes >= checkpointed - 4L * PIECE)
            assertTrue("Restored bytes must be backed by exact pieces present before starting the new process's native engine",
                restored.doneBytes <= onDisk)
            // Read only the aggregate from actual persisted native state, after
            // the timed engine open. Never print identities or filesystem paths.
            val database = File(File(state, LocalResumeDatabase.DIRECTORY), LocalResumeDatabase.DATABASE)
            SQLiteDatabase.openDatabase(database.path, null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { readback ->
                readback.rawQuery("SELECT COUNT(*), SUM(length(payload)) FROM resumes WHERE phase = 'SAVED'", null)
                    .use { row ->
                        check(row.moveToFirst())
                        val savedRows = row.getInt(0)
                        val bytes = row.getLong(1)
                        assertEquals("The real checkpoint stores one native job", 1, savedRows)
                        assertTrue("The checkpoint must contain a native resume payload", bytes > 0)
                        android.util.Log.i("ChunksResumeDeath", "CHUNKS_RESUME_DEATH: storage saved_rows=$savedRows " +
                            "payload_bytes=$bytes engine_start_ns=$engineStartNanos java_heap_before=$heapBefore " +
                            "java_heap_after=$heapAfter pss_before_kib=$pssBeforeKiB pss_after_kib=$pssAfterKiB")
                    }
            }
            android.util.Log.i("ChunksResumeDeath", "CHUNKS_RESUME_DEATH: restored=${restored.doneBytes} " +
                "checkpointed=$checkpointed halted=$halted size=$size")

            val torrent = requireNotNull(local.exportTorrentFile(hash))
            val seed = (seeder.addStopped(torrent, File(root, "source")) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
            await(20) { seeder.status(seed)?.state == LocalTransferState.SEEDING }
            assertEquals(LocalCommandOutcome.VERIFIED, local.resume(hash).outcome)
            assertTrue(local.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
            await(90) { local.status(hash)?.progressPpm == 1_000_000 }
            assertTrue(local.flushCompletedForLibraryRead(hash, timeoutMs = 30_000L))
            assertArrayEquals("Resumed payload equals the independent source bytes",
                expected, backingFile.readBytes())
            android.util.Log.i("ChunksResumeDeath", "CHUNKS_RESUME_DEATH: verified=true")
        } finally {
            seeder.close()
            local.close()
            root.deleteRecursively()
        }
    }

    private companion object {
        const val PIECE = 16 * 1024
        const val CHECKPOINT_MS = 400L
    }
}
