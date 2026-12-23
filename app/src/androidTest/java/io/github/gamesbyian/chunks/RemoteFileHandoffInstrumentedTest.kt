package io.github.gamesbyian.chunks

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Android's real proxy descriptors and Downloads over a remote file whose folder this process controls. */
@RunWith(AndroidJUnit4::class)
class RemoteFileHandoffInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun aRemoteFileSeeksThroughOneGrantRefusesChangedBytesAndSavesAVerifiedCopy() {
        assertTrue(Build.VERSION.SDK_INT >= 29)
        val original = ByteArray(3_000_017) { (it * 17 + it / 613).toByte() }
        var served = original
        val tree = object : MappedTree {
            override fun root() = MappedTree.Node("root", "root", true, null, "x:root", null)
            override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit) = MappedTree.Listing(
                listOf(MappedTree.Node("clip.mkv", "clip.mkv", false, served.size.toLong(), "x:clip", null)), 1, false)
            override fun open(file: MappedTree.Node, offset: Long, length: Long) =
                ByteArrayInputStream(served).also { it.skip(offset) }
        }
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("clip.mkv", listOf(
            TorrentMetainfoBuilder.Entry(listOf("clip.mkv"), original.size.toLong()) { original.inputStream() }), pieceLength = 16384))
        val row = ClientTorrent(fx.infoHashV1, "clip.mkv", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes, 0, 0, "/downloads")
        val found = runBlocking { RemotePathMapper.check("/downloads", tree, row, fx.torrent) as MappingCheck.Verified }.files.single()
        var mapped = true
        val file = RemoteHandoffFile(found.path, original.size.toLong(), null, "remote-handoff-installed", { mapped }) { live ->
            requireNotNull(found.checkedBytes)(tree, live)
        }
        fun grant() = requireNotNull(LocalPayloadAccess.issue(context, requireNotNull(LocalPayloadAccess.prepareRemote(
            context, file.name, file.size, file.privacyScope, file.authorized, file.bytes))))
        fun read(fd: ParcelFileDescriptor, at: Int, count: Int) = ByteArray(count).also {
            assertEquals(count, Os.pread(fd.fileDescriptor, it, 0, count, at.toLong()))
        }
        fun refused(fd: ParcelFileDescriptor, at: Int) = assertTrue(
            (runCatching { Os.pread(fd.fileDescriptor, ByteArray(16), 0, 16, at.toLong()) }.getOrNull() ?: 0) <= 0)
        val resolver = context.contentResolver
        try {
            val uri = grant()
            assertEquals("video/x-matroska", resolver.getType(uri))
            requireNotNull(resolver.openFileDescriptor(uri, "r")).use { fd ->
                assertEquals(original.size.toLong(), fd.statSize)
                assertArrayEquals(original.copyOfRange(original.size - 19, original.size), read(fd, original.size - 19, 19))
                assertArrayEquals(original.copyOfRange(5, 105), read(fd, 5, 100))
                served = original.clone().also { it[1_600_000]++ }
                refused(fd, 1_600_000)
                served = original
                mapped = false
                refused(fd, 2_400_000)
            }
            mapped = true
            assertNotNull("losing the folder is final", runCatching { resolver.openFileDescriptor(uri, "r")?.close() }.exceptionOrNull())
            val second = grant()
            requireNotNull(resolver.openFileDescriptor(second, "r")).use { fd ->
                LocalPayloadAccess.revokeAll(context)
                refused(fd, 0)
            }

            val saved = RemoteFileSave.save(context, file, { false }) { _, _ -> }
            try {
                assertEquals(original.size.toLong(), saved.sizeBytes)
                assertArrayEquals(original, requireNotNull(resolver.openInputStream(saved.uri)).use { it.readBytes() })
            } finally { assertEquals(1, resolver.delete(saved.uri, null, null)) }
        } finally { LocalPayloadAccess.revokeAll(context) }
    }
}
