package io.github.gamesbyian.chunks.create

import androidx.test.ext.junit.runners.AndroidJUnit4
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import java.io.FileNotFoundException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android provider/FD confirmation, limited to app-private cache. */
@RunWith(AndroidJUnit4::class)
class CreatedTorrentProviderInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun legacyNumberedShareRetainsItsUriAndReadOnlyBytes() {
        val folder = CreatedTorrentProvider.folder(context).apply { mkdirs() }
        val name = "Legacy share ${UUID.randomUUID()} (2).torrent"
        val bytes = byteArrayOf(11, 12, 13, 14)
        File(folder, name).writeBytes(bytes)
        val uri = Uri.Builder().scheme("content")
            .authority(CreatedTorrentProvider.authority(context)).appendPath(name).build()
        context.contentResolver.openInputStream(uri).use {
            assertArrayEquals(bytes, requireNotNull(it).readBytes())
        }
        assertEquals("application/x-bittorrent", context.contentResolver.getType(uri))
        requireNotNull(context.contentResolver.query(uri, null, null, null, null)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(name, cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(bytes.size.toLong(), cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
        try {
            context.contentResolver.openFileDescriptor(uri, "w")?.use { }
            fail("Old Create shares must stay read-only")
        } catch (_: SecurityException) { }
        assertArrayEquals(bytes, File(folder, name).readBytes())
    }

    @Test fun fifoSymlinkAndHardlinkShareNamesRefuseWithoutTouchingOtherBytes() {
        val folder = CreatedTorrentProvider.folder(context).apply { mkdirs() }
        fun uri(name: String) = Uri.Builder().scheme("content")
            .authority(CreatedTorrentProvider.authority(context)).appendPath(name).build()
        fun refusesRead(name: String) {
            val requested = uri(name)
            try {
                context.contentResolver.openFileDescriptor(requested, "r")?.use { }
                fail("A non-owned or nonregular share must not be opened")
            } catch (_: FileNotFoundException) { }
            try {
                context.contentResolver.query(requested, null, null, null, null)?.use { }
                fail("Nonregular share metadata must also be refused")
            } catch (_: FileNotFoundException) { }
        }

        val fifo = File(folder, "fifo-" + UUID.randomUUID() + ".torrent")
        Os.mkfifo(fifo.absolutePath, 384) // app-private 0600
        // A descriptor-first O_NONBLOCK read must never await a FIFO writer.
        refusesRead(fifo.name)
        assertTrue(Files.exists(fifo.toPath(), LinkOption.NOFOLLOW_LINKS))

        val foreign = File(context.cacheDir, "foreign-share-" + UUID.randomUUID())
        val bytes = "never disclose or mutate unrelated data".toByteArray()
        foreign.writeBytes(bytes)
        val link = File(folder, "symlink-" + UUID.randomUUID() + ".torrent")
        Files.createSymbolicLink(link.toPath(), foreign.toPath())
        refusesRead(link.name)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertArrayEquals(bytes, foreign.readBytes())

        val hardlink = File(folder, "hardlink-" + UUID.randomUUID() + ".torrent")
        try {
            Files.createLink(hardlink.toPath(), foreign.toPath())
            refusesRead(hardlink.name)
            assertTrue(Files.isSameFile(hardlink.toPath(), foreign.toPath()))
        } catch (_: FileSystemException) {
            // Some Android app-private filesystems prohibit hardlinks.
            // Denial is safe; FIFO and symlink are mandatory witnesses.
        }
        assertArrayEquals(bytes, foreign.readBytes())
    }

}
