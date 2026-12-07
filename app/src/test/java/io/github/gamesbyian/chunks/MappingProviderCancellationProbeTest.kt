package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MappingProviderCancellationProbeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cancelledDirectoryCallDoesNotFinishUntilTheProviderReturns() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val root = temporary.newFolder()
        root.resolve("track.bin").writeBytes(payload)
        val provider = object : MappedTree by FileMappedTree(root) {
            override fun root(): MappedTree.Node? {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return FileMappedTree(root).root()
            }
        }
        val published = AtomicBoolean(false)
        val read = async(Dispatchers.IO) {
            RemotePathMapper.check("/downloads", provider, transfer, definition.torrent)
            published.set(true)
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            read.cancel()
            delay(120)
            assertFalse(read.isCompleted)
        } finally {
            release.countDown()
        }
        withTimeout(5_000) { read.join() }
        assertFalse(published.get())
    }

    @Test fun cancelledPayloadReadDoesNotFinishWhileARealPipeHasNoBytes() = runBlocking {
        val entered = CountDownLatch(1)
        val root = temporary.newFolder()
        root.resolve("track.bin").writeBytes(payload)
        val pipe = temporary.root.resolve("held-payload")
        check(ProcessBuilder("mkfifo", pipe.path).start().waitFor() == 0)
        RandomAccessFile(pipe, "rw").use { upstream ->
            val provider = object : MappedTree by FileMappedTree(root) {
                override fun open(file: MappedTree.Node, offset: Long, length: Long) =
                    object : FilterInputStream(FileInputStream(pipe)) {
                        override fun read(target: ByteArray, start: Int, count: Int): Int {
                            entered.countDown()
                            return super.read(target, start, count)
                        }
                    }
            }
            val published = AtomicBoolean(false)
            val read = async(Dispatchers.IO) {
                RemotePathMapper.check("/downloads", provider, transfer, definition.torrent)
                published.set(true)
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                read.cancel()
                delay(120)
                assertFalse(read.isCompleted)
            } finally {
                upstream.write(payload)
            }
            withTimeout(5_000) { read.join() }
            assertFalse(published.get())
        }
    }

    @Test fun threadInterruptionDoesNotReleaseInputStreamReadOnARealPipe() = runBlocking {
        val entered = CountDownLatch(1)
        val pipe = temporary.root.resolve("held-interruptible-payload")
        check(ProcessBuilder("mkfifo", pipe.path).start().waitFor() == 0)
        RandomAccessFile(pipe, "rw").use { upstream ->
            val read = async(Dispatchers.IO) {
                runInterruptible {
                    FileInputStream(pipe).use {
                        entered.countDown()
                        it.read()
                    }
                }
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                read.cancel()
                delay(120)
                assertFalse(read.isCompleted)
            } finally {
                upstream.write(1)
            }
            withTimeout(5_000) { read.join() }
            assertTrue(read.isCancelled)
        }
    }

    private val payload = ByteArray(4096) { (it * 17).toByte() }
    private val definition = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("track.bin",
        listOf(TorrentMetainfoBuilder.Entry(listOf("track.bin"), payload.size.toLong()) { payload.inputStream() }),
        pieceLength = 16 * 1024))
    private val transfer = ClientTorrent(definition.infoHashV1, "track.bin", ClientRunState.SEEDING,
        definition.totalBytes, definition.totalBytes, 0, 0, "/downloads")
}
