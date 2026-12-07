package io.github.gamesbyian.chunks

import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MappingProviderBinderCancellationProbeTest {
    @Test fun readOnlyResolverDropsSignalButDirectProviderClientDeliversIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val authority = context.packageName + ".debug.mappingcancelprobe"
        val tree = DocumentsContract.buildTreeDocumentUri(authority, "held-open")
        val uri = DocumentsContract.buildDocumentUri(authority, "held-open")
        val node = MappedTree.Node("held-open", "held-open.bin", false, 1, uri.toString(), null)
        val worker = Executors.newSingleThreadExecutor()
        fun awaitProvider(): Bundle {
            val deadline = SystemClock.elapsedRealtime() + 3_000
            do {
                val state = requireNotNull(resolver.call(uri, "observe", null, null))
                assertNotEquals("The provider must be in its own process", Process.myPid(), state.getInt("pid"))
                if (state.getBoolean("entered")) return state
                SystemClock.sleep(20)
            } while (SystemClock.elapsedRealtime() < deadline)
            error("The fixture never reached its provider open")
        }
        fun requireUnsignalledOpen(signal: CancellationSignal? = null, open: () -> Unit) {
            val pending = worker.submit<Boolean> {
                try {
                    open()
                    false
                } catch (_: FileNotFoundException) { true }
            }
            assertFalse(awaitProvider().getBoolean("supports_cancel"))
            signal?.cancel()
            assertFalse(pending.isDone)
            resolver.call(uri, "release", null, null)
            assertTrue(pending.get(3, TimeUnit.SECONDS))
        }
        try {
            requireUnsignalledOpen { SafMappedTree(context, tree).open(node, 0, 1).close() }
            // On Android 15 the resolver's read-only overload routes through
            // DocumentsProvider's wildcard typed open, which drops the signal.
            val resolverSignal = CancellationSignal()
            requireUnsignalledOpen(resolverSignal) {
                resolver.openAssetFileDescriptor(uri, "r", resolverSignal)?.close()
            }

            val signal = CancellationSignal()
            val controlled = worker.submit<Boolean> {
                try {
                    requireNotNull(resolver.acquireContentProviderClient(uri)).use { client ->
                        client.openAssetFile(uri, "r", signal)?.close()
                    }
                    false
                } catch (_: OperationCanceledException) { true }
            }
            assertTrue(awaitProvider().getBoolean("supports_cancel"))
            signal.cancel()
            assertTrue(controlled.get(3, TimeUnit.SECONDS))
            assertTrue(requireNotNull(resolver.call(uri, "observe", null, null)).getBoolean("cancelled"))
        } finally {
            resolver.call(uri, "release", null, null)
            worker.shutdownNow()
        }
    }

    @Test fun cancellationAfterOpenDoesNotReleaseAnAlreadyObtainedPipe() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val authority = context.packageName + ".debug.mappingcancelprobe"
        val uri = DocumentsContract.buildDocumentUri(authority, "held-stream")
        val opened = CancellationSignal()
        val worker = Executors.newSingleThreadExecutor()
        val reading = CountDownLatch(1)
        try {
            val asset = requireNotNull(resolver.openAssetFileDescriptor(uri, "r", opened))
            val bytes = worker.submit<Int> {
                ParcelFileDescriptor.AutoCloseInputStream(asset.parcelFileDescriptor).use {
                    reading.countDown()
                    it.read()
                }
            }
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            opened.cancel()
            assertThrows(TimeoutException::class.java) { bytes.get(150, TimeUnit.MILLISECONDS) }
            resolver.call(uri, "release-stream", null, null)
            assertEquals(33, bytes.get(3, TimeUnit.SECONDS))
        } finally {
            resolver.call(uri, "release-stream", null, null)
            worker.shutdownNow()
        }
    }

    @Test fun pollingAnOpenedPipeEndsAfterCancellationWithoutReadingOrProviderRelease() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val uri = DocumentsContract.buildDocumentUri(context.packageName + ".debug.mappingcancelprobe", "held-stream")
        val worker = Executors.newSingleThreadExecutor()
        val waiting = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        fun readWhenReady(): Int? = requireNotNull(resolver.openAssetFileDescriptor(uri, "r")).use { asset ->
            val descriptor = asset.fileDescriptor
            val event = StructPollfd().apply { fd = descriptor; events = OsConstants.POLLIN.toShort() }
            val poll = arrayOf(event)
            while (!cancelled.get()) {
                val ready = Os.poll(poll, 50)
                waiting.countDown()
                if (ready == 0) continue
                if (cancelled.get()) break
                val buffer = ByteArray(1)
                check(Os.read(descriptor, buffer, 0, 1) == 1)
                return@use buffer[0].toInt()
            }
            null
        }
        try {
            val held = worker.submit<Int?> { readWhenReady() }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            assertFalse(held.isDone)
            cancelled.set(true)
            assertEquals(null, held.get(2, TimeUnit.SECONDS))
            resolver.call(uri, "discard-stream", null, null)

            cancelled.set(false)
            val next = worker.submit<Int?> { readWhenReady() }
            val deadline = SystemClock.elapsedRealtime() + 3_000
            while (SystemClock.elapsedRealtime() < deadline && !next.isDone) {
                resolver.call(uri, "release-stream", null, null)
                SystemClock.sleep(20)
            }
            assertEquals(33, next.get(1, TimeUnit.SECONDS))
        } finally {
            cancelled.set(true)
            worker.shutdownNow()
            worker.awaitTermination(2, TimeUnit.SECONDS)
            resolver.call(uri, "discard-stream", null, null)
        }
    }

    @Test fun directDocumentDirectoryQueryStillWaitsForTheProviderAfterCancellation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val uri = DocumentsContract.buildChildDocumentsUri(context.packageName + ".debug.mappingcancelprobe", "held-directory")
        val signal = CancellationSignal()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val pending = worker.submit {
                requireNotNull(resolver.acquireContentProviderClient(uri)).use { client ->
                    try {
                        client.query(uri, null, null as Bundle?, signal)?.close()
                    } catch (_: OperationCanceledException) {
                        // The transport may report cancellation after the provider returns.
                    }
                }
            }
            val deadline = SystemClock.elapsedRealtime() + 3_000
            fun entered() = resolver.call(uri, "observe-directory", null, null)?.getBoolean("entered") == true
            while (!entered() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
            assertTrue(entered())
            signal.cancel()
            assertThrows(TimeoutException::class.java) { pending.get(150, TimeUnit.MILLISECONDS) }
            assertTrue(entered())
            resolver.call(uri, "release-directory", null, null)
            pending.get(3, TimeUnit.SECONDS)
            assertFalse(entered())
        } finally {
            resolver.call(uri, "release-directory", null, null)
            worker.shutdownNow()
        }
    }

    @Test fun mapperRefusesHeldDirectoryWhileTheRealBinderCallIsStillPending() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val uri = DocumentsContract.buildChildDocumentsUri(context.packageName + ".debug.mappingcancelprobe", "held-directory")
        val bytes = byteArrayOf(33)
        val fileName = "payload.bin"
        val metainfo = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(fileName,
            listOf(TorrentMetainfoBuilder.Entry(listOf(fileName), bytes.size.toLong()) { bytes.inputStream() }),
            pieceLength = 16 * 1024))
        val transfer = ClientTorrent(metainfo.infoHashV1, fileName, ClientRunState.SEEDING,
            metainfo.totalBytes, metainfo.totalBytes, 0, 0, "/downloads")
        val folderRoot = MappedTree.Node("held-directory", "Mapped folder", true, null, uri.toString(), null)
        val file = MappedTree.Node("held-payload", fileName, false, 1, uri.toString(), null)
        val opened = AtomicInteger(0)
        val binderReturned = CountDownLatch(1)
        val tree = object : MappedTree {
            override fun root() = folderRoot
            override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
                try {
                    requireNotNull(resolver.acquireContentProviderClient(uri)).use { client ->
                        client.query(uri, null, null as Bundle?, null)?.close()
                    }
                } finally {
                    binderReturned.countDown()
                }
                return MappedTree.Listing(listOf(file), 1, truncated = false)
            }
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
                opened.incrementAndGet()
                return bytes.inputStream()
            }
        }
        fun entered() = requireNotNull(resolver.call(uri, "observe-directory", null, null)).getBoolean("entered")
        assertFalse(entered())
        val check = async(Dispatchers.Default) {
            RemotePathMapper.check("/downloads", tree, transfer, metainfo.torrent, directoryBudgetMillis = 2_000)
        }
        try {
            val deadline = SystemClock.elapsedRealtime() + 3_000
            while (!entered() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
            assertTrue(entered())
            assertEquals(MappingCheck.Refused(MappingCheck.Reason.DIRECTORY_TIMEOUT), withTimeout(4_000) { check.await() })
            assertTrue("The exact provider is still holding the original Binder call", entered())
            assertEquals(1L, binderReturned.count)
        } finally {
            resolver.call(uri, "release-directory", null, null)
        }
        assertTrue(binderReturned.await(3, TimeUnit.SECONDS))
        assertEquals("A late directory must not authorize a payload read", 0, opened.get())
    }
}
