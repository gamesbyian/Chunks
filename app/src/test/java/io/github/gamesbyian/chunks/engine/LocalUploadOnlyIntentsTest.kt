package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalUploadOnlyIntentsTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "a".repeat(40)
    private val other = "b".repeat(40)

    @Test fun oneLookFindsEveryRecordAndFollowsEachChange() {
        for (directory in listOf(File(temp.root, "choices"), null)) {
            val intents = LocalUploadOnlyIntents(directory)
            assertEquals(emptySet<String>(), intents.recorded())
            assertTrue(intents.record(key))
            assertTrue(intents.record(other))
            assertEquals(setOf(key, other), intents.recorded())
            assertTrue(intents.clear(TorrentIdentity(key, null)))
            assertEquals(setOf(other), intents.recorded())
        }
    }

    @Test fun aRecordThatIsNotThisTransfersIsListedButNeverItsChoice() {
        val directory = temp.newFolder("foreign")
        File(directory, "$key.upload-only").writeText("something else")
        val intents = LocalUploadOnlyIntents(directory)
        assertEquals(setOf(key), intents.recorded())
        assertNull(intents.chosen(TorrentIdentity(key, null)))
    }

    @Test fun aFolderThatCannotBeListedSaysSo() {
        assertNull(LocalUploadOnlyIntents(temp.newFile("not-a-folder")).recorded())
    }
}
