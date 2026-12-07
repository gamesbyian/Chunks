package io.github.gamesbyian.chunks

import android.provider.DocumentsContract
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalReattachmentBackingProofInstrumentedTest {
    @Test fun reopensExactDocumentAndRefusesEqualCopySharedBackingAndChangedPlace() {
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
            val hardlink = File(fixture, "shared.bin")
            Os.link(target.path, hardlink.path)
            assertNull(observe(target))
            assertArrayEquals(payload, hardlink.readBytes())
            check(hardlink.delete())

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
}
