package io.github.gamesbyian.chunks.media

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileTransferMediaAssignmentStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = MediaTransferKey("local|" + "a".repeat(40))
    private val imageUrl = "local:" + "b".repeat(40)
    private val choice = TransferMediaAssignment(key, MediaAssignmentState.CHOSEN_BY_USER,
        userArtwork = ArtworkCandidate(LOCAL_PROVIDER, imageUrl, ArtworkRole.SQUARE, 64, 64),
        squareCrop = 1)

    @Test fun oldRecordAndInterruptedStagingSurviveACompatibleRoundTrip() {
        val file = File(temp.root, "assignments.json")
        // A schema-v1 choice from before focus and artwork provenance fields were added.
        file.writeText("""{"v":1,"items":[{"k":"${key.value}","s":"CHOSEN_BY_USER","ua":{"u":"${imageUrl}","w":64,"h":64},"sc":1}]}""")
        File(temp.root, ".media-interrupted.tmp").writeText("""{"v":1,"items":[""")
        val before = FileTransferMediaAssignmentStore(file)
        assertTrue(before.available)
        assertEquals(choice.copy(recognizerVersion = 1), before.get(key))
        before.put(choice.copy(squareCrop = -1))
        assertEquals(choice.copy(squareCrop = -1), FileTransferMediaAssignmentStore(file).get(key))
    }

    @Test fun invalidRecordsDoNotBecomeAnEmptyWritableStore() {
        val file = File(temp.root, "assignments.json")
        val valid = FileTransferMediaAssignmentStore.encode(choice).encode()
        for (text in listOf(
            """{"v":1,"items":[""",
            """{"v":1,"items":{}}""",
            """{"v":1,"items":[$valid,{}]}""",
            """{"v":1,"items":[$valid,$valid]}""",
            """{"v":1,"items":[${valid.replace(imageUrl, "invalid url")}]}""",
            """{"v":2,"items":[$valid]}"""
        )) {
            file.writeText(text)
            val bytes = file.readBytes()
            val store = FileTransferMediaAssignmentStore(file)
            assertFalse(store.available)
            assertThrows(MediaAssignmentStorageException::class.java) { store.put(choice) }
            assertThrows(MediaAssignmentStorageException::class.java) { store.remove(key) }
            assertThrows(MediaAssignmentStorageException::class.java) { store.clear() }
            assertArrayEquals(bytes, file.readBytes())
        }
        file.writeText("""{"v":1,"items":[$valid]}""")
        assertEquals(choice, FileTransferMediaAssignmentStore(file).get(key))
    }

    @Test fun oversizedAndNonregularSourcesAreNeverReplaced() {
        val file = File(temp.root, "assignments.json")
        RandomAccessFile(file, "rw").use {
            it.setLength(16_000_000)
            it.seek(15_999_999)
            it.write(42)
        }
        val store = FileTransferMediaAssignmentStore(file)
        assertFalse(store.available)
        assertThrows(MediaAssignmentStorageException::class.java) { store.put(choice) }
        assertEquals(16_000_000L, file.length())
        RandomAccessFile(file, "r").use {
            it.seek(15_999_999)
            assertEquals(42, it.read())
        }
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        val unreadable = FileTransferMediaAssignmentStore(file)
        assertFalse(unreadable.available)
        assertThrows(MediaAssignmentStorageException::class.java) { unreadable.clear() }
        assertTrue(file.isDirectory)
    }

    @Test fun failedReplacementKeepsPublishedSnapshotAndAllowsRetry() {
        val file = File(temp.root, "assignments.json")
        val store = FileTransferMediaAssignmentStore(file)
        assertTrue(store.available)
        assertNull(store.get(key))
        store.put(choice)
        val good = File(temp.root, "last-good.json")
        assertTrue(file.renameTo(good))
        assertTrue(file.mkdir())
        val occupiedTarget = File(file, "keep").apply { writeText("keep") }
        val next = choice.copy(squareCrop = -1)
        assertThrows(MediaAssignmentStorageException::class.java) { store.put(next) }
        assertEquals(choice, store.get(key))
        assertEquals(choice, FileTransferMediaAssignmentStore(good).get(key))
        assertEquals("keep", occupiedTarget.readText())
        assertTrue(temp.root.listFiles().orEmpty().none { it.name.startsWith(".media-") })
        assertTrue(file.deleteRecursively())
        assertTrue(good.renameTo(file))
        store.put(next)
        assertEquals(next, FileTransferMediaAssignmentStore(file).get(key))
    }
}
