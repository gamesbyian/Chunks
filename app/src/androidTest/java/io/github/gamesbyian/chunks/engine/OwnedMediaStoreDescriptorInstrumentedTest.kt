package io.github.gamesbyian.chunks.engine

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.LocalDownloadPlaces
import io.github.gamesbyian.chunks.LocalPlaceKind
import io.github.gamesbyian.chunks.LocalReattachmentBackingProof
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Isolated G0 #568 scoped-storage capability investigation. NOT a libtorrent
 * disk adapter. The test owns only its freshly inserted MediaStore URI and
 * deletes that disposable row in finally. It never probes other users' files.
 * Android API29/35 is required; a simulated host test is insufficient.
 */
@RunWith(AndroidJUnit4::class)
class OwnedMediaStoreDescriptorInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver

    private fun createUniqueOwnedDownload(
        displayName: String = "chunks-owned-fd-probe-" + System.nanoTime() + ".bin"
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Chunks Downloads/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return requireNotNull(resolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)) {
            "MediaStore refused disposable owned Downloads insert"
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun exactRead(uri: Uri, offset: Long, expected: ByteArray) {
        val parcel = requireNotNull(resolver.openFileDescriptor(uri, "r")) {
            "Owned MediaStore descriptor is unavailable on reopen"
        }
        parcel.use {
            val actual = ByteArray(expected.size)
            var done = 0
            while (done < actual.size) {
                val n = Os.pread(it.fileDescriptor, actual, done, actual.size - done,
                    offset + done)
                assertTrue("Seekable MediaStore FD must supply real bytes", n > 0)
                done += n
            }
            assertEquals("Independent reopened byte-range SHA-256 mismatch",
                digest(expected), digest(actual))
            assertArrayEquals(expected, actual)
        }
    }

    @Test fun ownedPendingDownloadIsSeekableDurableAndReopenableAfterPublication() {
        assertTrue("The native FD experiment requires Android 10 or later",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val uri = createUniqueOwnedDownload()
        try {
            val first = ByteArray(4096) { (it * 37 + 11).toByte() }
            val second = ByteArray(4096) { (it * 19 + 71).toByte() }
            val offset = 65536L
            val writer = requireNotNull(resolver.openFileDescriptor(uri, "rw")) {
                "MediaStore pending item cannot provide read/write descriptor"
            }
            writer.use {
                assertEquals(first.size, Os.pwrite(it.fileDescriptor,
                    first, 0, first.size, 0L))
                assertEquals(second.size, Os.pwrite(it.fileDescriptor,
                    second, 0, second.size, offset))
                // A successful pwrite alone is not a durable payload receipt.
                Os.fsync(it.fileDescriptor)
            }
            exactRead(uri, 0L, first)
            exactRead(uri, offset, second)

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            assertEquals("Owned URI publication must affect exactly one row", 1,
                resolver.update(uri, published, null, null))
            // Deliberately open a NEW FD and reread both distant file ranges.
            exactRead(uri, 0L, first)
            exactRead(uri, offset, second)
        } finally {
            // This URI is newly created by THIS test. Never delete by display
            // name, inferred filesystem path, or unrelated provider query.
            resolver.delete(uri, null, null)
        }
    }

    @Test fun distinctOwnedDownloadsHaveDistinctUriAuthorityAndUnmodifiedBytes() {
        val firstUri = createUniqueOwnedDownload()
        var secondUri: Uri? = null
        try {
            val other = createUniqueOwnedDownload()
            secondUri = other
            assertFalse("Two provider-owned documents cannot share URI identity",
                firstUri == other)
            val firstBytes = ByteArray(2048) { (it * 11).toByte() }
            val secondBytes = ByteArray(2048) { (it * 7 + 1).toByte() }
            resolver.openFileDescriptor(firstUri, "rw")!!.use {
                assertEquals(firstBytes.size,
                    Os.pwrite(it.fileDescriptor, firstBytes, 0, firstBytes.size, 0L))
                Os.fsync(it.fileDescriptor)
            }
            resolver.openFileDescriptor(other, "rw")!!.use {
                assertEquals(secondBytes.size,
                    Os.pwrite(it.fileDescriptor, secondBytes, 0, secondBytes.size, 0L))
                Os.fsync(it.fileDescriptor)
            }
            exactRead(firstUri, 0L, firstBytes)
            exactRead(other, 0L, secondBytes)
            exactRead(firstUri, 0L, firstBytes)
        } finally {
            secondUri?.let { resolver.delete(it, null, null) }
            resolver.delete(firstUri, null, null)
        }
    }

    @Test fun ownedPlatformDownloadsDescriptorRequiresDirectNativeIdentity() {
        val name = "chunks-owned-place-proof-" + System.nanoTime() + ".bin"
        val uri = createUniqueOwnedDownload(name)
        try {
            val payload = ByteArray(16_402) { (it * 17 + 3).toByte() }
            requireNotNull(resolver.openOutputStream(uri, "w")).use { it.write(payload) }
            assertEquals(1, resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            exactRead(uri, 0L, payload)
            val choice = LocalDownloadPlaces.choices(context).single { it.place.kind == LocalPlaceKind.PUBLIC_DOWNLOADS }
            assertTrue("Public Downloads must verify as a native Place", choice.verified)
            val place = requireNotNull(LocalReattachmentBackingProof.Place.observe(choice.place.root))
            val file = File(place.root, name)
            assertArrayEquals(payload, file.readBytes())
            fun observe() = requireNotNull(resolver.openFileDescriptor(uri, "r")).use {
                val document = Os.fstat(it.fileDescriptor)
                val native = Os.lstat(file.path)
                val sameDevice = document.st_dev == native.st_dev
                val sameInode = document.st_ino == native.st_ino
                val exclusive = document.st_nlink == 1L && native.st_nlink == 1L
                val timestampsMatch = document.st_mtime == native.st_mtime && document.st_ctime == native.st_ctime
                assertTrue(OsConstants.S_ISREG(document.st_mode) && OsConstants.S_ISREG(native.st_mode))
                assertEquals(payload.size.toLong(), document.st_size)
                assertEquals(payload.size.toLong(), native.st_size)
                val proof = LocalReattachmentBackingProof.observe(place, name, payload.size.toLong(), it.fileDescriptor)
                Log.i("ChunksMappedBacking", "device_match=$sameDevice inode_match=$sameInode " +
                    "exclusive=$exclusive timestamps_match=$timestampsMatch proof=${proof != null}")
                assertEquals("Only an observed exclusive native identity may be admitted",
                    sameDevice && sameInode && exclusive && timestampsMatch, proof != null)
                proof
            }
            val first = observe()
            assertEquals(first, observe())
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
