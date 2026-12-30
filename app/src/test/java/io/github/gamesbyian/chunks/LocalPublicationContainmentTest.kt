package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPublicationContainmentTest {
    @get:Rule val temp = TemporaryFolder()

    private class ProbeContext(private val files: File) : ContextWrapper(
        ApplicationProvider.getApplicationContext<Context>()
    ) {
        var providerAccesses = 0
        override fun getFilesDir(): File = files
        override fun getContentResolver(): ContentResolver {
            providerAccesses++
            error("Publication containment must not access a document provider")
        }
    }

    @Test fun legacyIntentsRemainUnresolvedWithoutTouchingForeignFilesOrJournals() {
        val files = temp.newFolder("files")
        val zipId = "a".repeat(32)
        val copyId = "b".repeat(32)
        val zipDir = File(files, "zip-extractions").apply { mkdir() }
        val copyDir = File(files, "library-copies").apply { mkdir() }
        // These names simulate both a failed create collision and an unrelated
        // folder occupying a legacy PUBLISH_INTENT destination.
        val zipLog = File(zipDir, "$zipId.log").apply {
            writeText("BEGIN\t$zipId\tcontent%3A%2F%2Fforeign%2Ftree\t.chunks-partial-$zipId\tArchive\nFILE\tforeign.txt\nPUBLISH_INTENT\tArchive\n")
        }
        val copyLog = File(copyDir, "$copyId.log").apply {
            writeText("BEGIN\t$copyId\tcontent%3A%2F%2Fforeign%2Ftree\t.chunks-partial-$copyId\tLibrary\nDIR\tforeign\n")
        }
        val zipBefore = zipLog.readBytes()
        val copyBefore = copyLog.readBytes()
        val destination = temp.newFolder("destination")
        val foreignPartial = File(destination, ".chunks-partial-$zipId").apply { mkdir() }
        val foreign = File(foreignPartial, "foreign.txt").apply { writeText("preserve") }
        val foreignPublished = File(destination, "Archive").apply { mkdir() }
        val foreignDirectory = File(destination, ".chunks-partial-$copyId").apply { mkdir() }
        val context = ProbeContext(files)
        assertEquals(2, LegacyFileOperationJournals.unresolvedCount(context))
        assertEquals(0, context.providerAccesses)
        assertEquals("preserve", foreign.readText())
        assertTrue(foreignPublished.isDirectory)
        assertTrue(foreignDirectory.isDirectory)
        assertArrayEquals(zipBefore, zipLog.readBytes())
        assertArrayEquals(copyBefore, copyLog.readBytes())
    }
}
