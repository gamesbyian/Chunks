package io.github.gamesbyian.chunks.storage

import android.provider.OpenableColumns.DISPLAY_NAME
import android.provider.OpenableColumns.SIZE
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OpenableDocumentCursorTest {
    @Test fun defaultsProvideOneNameAndLongSize() {
        val size = Int.MAX_VALUE.toLong() + 17
        openableDocumentCursor(null, "file.txt", size).use { cursor ->
            assertArrayEquals(arrayOf(DISPLAY_NAME, SIZE), cursor.columnNames)
            assertEquals(1, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals("file.txt", cursor.getString(0))
            assertEquals(size, cursor.getLong(1))
        }
    }

    @Test fun projectionPreservesOrderUnknownColumnsAndDuplicates() {
        val projection = arrayOf(SIZE, "other", DISPLAY_NAME, SIZE)
        openableDocumentCursor(projection, "file.txt", 31).use { cursor ->
            assertArrayEquals(projection, cursor.columnNames)
            assertTrue(cursor.moveToFirst())
            assertEquals(31L, cursor.getLong(0))
            assertTrue(cursor.isNull(1))
            assertEquals("file.txt", cursor.getString(2))
            assertEquals(31L, cursor.getLong(3))
        }
    }
}
