package io.github.gamesbyian.chunks

import android.content.ContentValues
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalReattachmentBackingProofInstrumentedTest {
    @Test fun reopensExactDocumentAndRefusesEqualCopyIndirectPathAndChangedPlace() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = FixtureDocumentsProvider.baseDir(context).apply { check(isDirectory || mkdirs()) }
        val fixture = Files.createTempDirectory(base.toPath(), "reattachment-").toFile()
        try {
            val root = File(fixture, "place").apply { check(mkdir()) }
            val subfolder = File(root, "nested").apply { check(mkdir()) }
            val payload = ByteArray(16_402) { (it * 137 + 7).toByte() }
            val target = File(subfolder, "renamed.bin").apply { writeBytes(payload) }
            val copy = File(fixture, "different.bin").apply { writeBytes(payload) }
            val canary = byteArrayOf(8, 17, 19)
            val declared = File(subfolder, "declared.bin").apply { writeBytes(canary) }
            val reviewed = requireNotNull(LocalReattachmentBackingProof.Place.observe(root))
            val relative = "nested/renamed.bin"
            val size = payload.size.toLong()
            val resolver = context.contentResolver
            fun open(file: File) = requireNotNull(resolver.openFileDescriptor(
                DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
                    "root/${file.relativeTo(base).invariantSeparatorsPath}"), "r"))
            fun observe(file: File) = open(file).use {
                LocalReattachmentBackingProof.observe(reviewed, relative, size, it.fileDescriptor)
            }

            val original = observe(target)
            assertNotNull(original)
            assertEquals(original, observe(target))
            assertNull(observe(copy))

            val linkedParent = File(root, "indirect")
            Os.symlink(subfolder.path, linkedParent.path)
            open(target).use {
                assertNull(LocalReattachmentBackingProof.observe(reviewed, "indirect/renamed.bin", size,
                    it.fileDescriptor))
            }
            check(linkedParent.delete())

            open(target).use { first ->
                val retired = File(subfolder, "moved-aside.bin")
                check(target.renameTo(retired))
                target.writeBytes(payload)
                assertNull(LocalReattachmentBackingProof.observe(reviewed, relative, size, first.fileDescriptor))
                assertArrayEquals(payload, retired.readBytes())
            }
            val retiredPlace = File(fixture, "retired-place")
            check(root.renameTo(retiredPlace))
            check(File(root, "nested").mkdirs())
            target.writeBytes(payload)
            assertNull(observe(target))
            assertArrayEquals(payload, copy.readBytes())
            assertArrayEquals(payload, target.readBytes())
            assertArrayEquals(canary, File(retiredPlace, "nested/${declared.name}").readBytes())
        } finally { fixture.deleteRecursively() }
    }

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun ownedPlatformDownloadsDescriptorRequiresDirectNativeIdentity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val name = "chunks-owned-place-proof-" + System.nanoTime() + ".bin"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/${LocalDownloadPlaces.PUBLIC_FOLDER_NAME}/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values))
        try {
            val payload = ByteArray(16_402) { (it * 17 + 3).toByte() }
            requireNotNull(resolver.openOutputStream(uri, "w")).use { it.write(payload) }
            assertEquals(1, resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            assertArrayEquals(payload, requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
            val choice = LocalDownloadPlaces.choices(context).single { it.place.kind == LocalPlaceKind.PUBLIC_DOWNLOADS }
            assertTrue("Public Downloads must verify as a native Place", choice.verified)
            val place = requireNotNull(LocalReattachmentBackingProof.Place.observe(choice.place.root))
            val file = File(place.root, name)
            fun observe(stage: String) = requireNotNull(resolver.openFileDescriptor(uri, "r")).use {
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
                Log.i("ChunksMappedBacking", "CHUNKS_SAFE_DIAG local-backing stage=$stage " +
                    "device_match=$sameDevice inode_match=$sameInode " +
                    "exclusive=$exclusive timestamps_match=$timestampsMatch proof=${proof != null}")
                assertEquals("Only an observed exclusive native identity may be admitted",
                    sameDevice && sameInode && exclusive && timestampsMatch, proof != null)
                proof
            }
            // MediaProvider can choose the upper FUSE view while a native
            // path is open. Own that read-only view through both provider opens.
            file.inputStream().use { nativeView ->
                assertArrayEquals(payload, nativeView.readBytes())
                val held = Os.fstat(nativeView.fd)
                val path = Os.lstat(file.path)
                assertEquals(path.st_dev, held.st_dev)
                assertEquals(path.st_ino, held.st_ino)
                val first = observe("first")
                val second = observe("second")
                if (first != second) {
                    Log.i("ChunksMappedBacking", "CHUNKS_SAFE_DIAG local-backing comparison " +
                        "device_same=${first?.dev == second?.dev} inode_same=${first?.inode == second?.inode} " +
                        "size_same=${first?.size == second?.size} modified_same=${first?.modified == second?.modified} " +
                        "changed_same=${first?.changed == second?.changed}")
                }
                assertEquals(first, second)
            }
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
