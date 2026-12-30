package io.github.gamesbyian.chunks

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.exports.SaveFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Uses Android's real ContentResolver and our disposable debug-only SAF
 * DocumentsProvider. Does not touch torrent backing bytes or remote sessions.
 */
@RunWith(AndroidJUnit4::class)
class SnapshotSaveFileInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val base get() = FixtureDocumentsProvider.baseDir(context)

    @Before fun clean() {
        base.deleteRecursively()
        base.mkdirs()
    }

    @After fun tidy() {
        base.deleteRecursively()
    }

    @Test fun refusesBeforeChangingAnExistingProviderDocument() {
        val resolver = context.contentResolver
        val tree = FixtureDocumentsProvider.treeUri(context)
        val parent = DocumentsContract.buildDocumentUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree)
        )
        val file = requireNotNull(DocumentsContract.createDocument(
            resolver, parent, "application/octet-stream", "chunks-inventory.chunksnap"
        ))
        val foreign = base.resolve("chunks-inventory.chunksnap")
        val original = "foreign existing snapshot bytes".toByteArray()
        foreign.writeBytes(original)
        assertNotNull(SaveFile.write(resolver, file, "replacement contents".toByteArray()))
        assertArrayEquals(original, foreign.readBytes())
    }

    @Test fun writesAndReadsBackAnEmptySelectedDocumentThenRefusesReplacement() {
        val resolver = context.contentResolver
        val tree = FixtureDocumentsProvider.treeUri(context)
        val parent = DocumentsContract.buildDocumentUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree)
        )
        val file = requireNotNull(DocumentsContract.createDocument(
            resolver, parent, "application/octet-stream", "empty.chunksnap"
        ))
        val snapshot = "exact selected snapshot fixture".toByteArray()
        assertNull(SaveFile.write(resolver, file, snapshot))
        assertNotNull(SaveFile.write(resolver, file, "overwrite".toByteArray()))
        assertArrayEquals(snapshot, requireNotNull(resolver.openInputStream(file)).use { it.readBytes() })
    }
}
