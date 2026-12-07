package io.github.gamesbyian.chunks

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.DataInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemotePathMappingInstalledInstrumentedTest {
    @Test fun androidProviderCountsExactRowsAndSeeksBeyondStreamDiscardBudget() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val fixture = Files.createTempDirectory(base.toPath(), "mapping-adapter-").toFile()
        try {
            fixture.resolve("one.txt").writeText("one")
            fixture.resolve("two.txt").writeText("two")
            val distant = fixture.resolve("distant.bin")
            val offset = RemotePathMapper.MAX_STREAM_SKIP_BYTES + 1_237
            val expected = ByteArray(79) { (it * 13).toByte() }
            RandomAccessFile(distant, "rw").use {
                it.seek(offset)
                it.write(expected)
            }
            val folderId = "root/${fixture.name}"
            val treeUri = DocumentsContract.buildTreeDocumentUri(
                FixtureDocumentsProvider.authority(context), folderId)
            val folder = MappedTree.Node(folderId, fixture.name, folder = true, size = null,
                uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, folderId).toString(), mime = null)
            val tree = SafMappedTree(context, treeUri)

            val bounded = tree.children(folder, rowLimit = 2)
            assertTrue(bounded.truncated)
            assertEquals(2, bounded.rows)
            assertEquals(2, bounded.nodes.size)
            val complete = tree.children(folder, rowLimit = 3)
            assertFalse(complete.truncated)
            assertEquals(3, complete.rows)
            val file = complete.nodes.single { it.name == distant.name }
            assertEquals(offset + expected.size, file.size)

            DataInputStream(tree.open(file, offset, expected.size.toLong())).use { input ->
                val actual = ByteArray(expected.size)
                input.readFully(actual)
                assertArrayEquals(expected, actual)
            }
            assertEquals(offset + expected.size, distant.length())
        } finally {
            fixture.deleteRecursively()
        }
    }
}
