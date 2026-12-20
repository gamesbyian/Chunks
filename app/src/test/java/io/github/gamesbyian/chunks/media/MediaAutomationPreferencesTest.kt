package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class MediaAutomationPreferencesTest {
    private val local = MediaTransferKey("local|" + "a".repeat(40))
    private val remote = MediaTransferKey("server|" + "a".repeat(40))

    private fun bound(v1: String?, v2: String) = MediaTransferKey.of(
        UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, TorrentIdentity(v1, v2)))

    @Test fun aLocalHybridCannotInheritPermissionAcrossAnIndependentV2OptOut() {
        val file = Files.createTempDirectory("local-media-block").resolve("preferences.json").toFile()
        val digest = "b".repeat(64)
        val hybrid = bound("a".repeat(40), digest)
        fun open() = FileMediaAutomationPreferences(file)
        for (topic in listOf(digest, digest.take(40))) {
            val old = MediaTransferKey("local|$topic")
            file.writeText("""{"v":1,"excluded":["${local.value}","${old.value}"],"exceptions":["${hybrid.value}"]}""")
            assertTrue(open().isExcluded(hybrid))
            assertFalse(open().isExcluded(remote))
            open().setExcluded(hybrid, false)
            assertFalse(open().isExcluded(hybrid))
            assertTrue(open().isExcluded(old))
            assertTrue(open().isExcluded(local))
            open().setExcluded(old, true)
            assertTrue(open().isExcluded(hybrid))
            open().setExcluded(local, false)
            assertTrue(open().isExcluded(hybrid))
            assertFalse(open().isExcluded(bound("a".repeat(40), "d".repeat(64))))
        }
    }

    @Test fun remoteTopicOptOutSurvivesHybridBindingWithoutGrantingAnotherAccountAccess() {
        val file = Files.createTempDirectory("remote-media-block").resolve("preferences.json").toFile()
        val profile = "e".repeat(64)
        val first = "a".repeat(40)
        val second = "b".repeat(64)
        val combined = TorrentIdentity(first, second).encode()
        val key = MediaTransferKey("$profile|$combined")
        val other = MediaTransferKey("${"d".repeat(64)}|$combined")
        fun open() = FileMediaAutomationPreferences(file)
        for (topic in listOf(first, second, second.take(40))) {
            val earlier = MediaTransferKey("$profile|$topic")
            open().setExcluded(earlier, true)
            assertTrue(open().isExcluded(key))
            assertFalse(open().isExcluded(other))
            open().setExcluded(key, false)
            assertFalse(open().isExcluded(key))
            assertTrue(open().isExcluded(earlier))
            open().setExcluded(earlier, true)
            assertTrue(open().isExcluded(key))
            open().setExcluded(earlier, false)
            assertFalse(open().isExcluded(key))
        }
    }

    @Test fun exactAssignmentsSurviveRestartWithoutCopyingAnUnprovenLegacyMatch() {
        val file = Files.createTempDirectory("media-owner").resolve("assignments.json").toFile()
        val first = bound("a".repeat(40), "b".repeat(64))
        val second = bound("a".repeat(40), "c".repeat(64))
        val store = FileTransferMediaAssignmentStore(file)
        val selected = TransferMediaAssignment(first, MediaAssignmentState.CATEGORY_ART_BY_USER,
            categoryOverride = MediaKind.MOVIE)
        store.put(selected.copy(key = local, lastMessage = "Legacy"))
        assertNull(store.get(first))
        store.put(selected)
        val reopened = FileTransferMediaAssignmentStore(file)
        assertEquals(selected, reopened.get(first))
        assertNull(reopened.get(second))
        assertNull(reopened.get(remote))
        assertEquals("Legacy", reopened.get(local)?.lastMessage)
    }

    @Test fun aLegacyOptOutBlocksNewBindingsUntilExactConsentAndAnotherOptOutRevokesIt() {
        val file = Files.createTempDirectory("media-block").resolve("preferences.json").toFile()
        file.writeText("""{"v":1,"excluded":["${local.value}"]}""")
        val first = bound("a".repeat(40), "b".repeat(64))
        val second = bound("a".repeat(40), "c".repeat(64))
        val colliding = bound(null, "a".repeat(40) + "d".repeat(24))
        fun open() = FileMediaAutomationPreferences(file)
        assertTrue(open().isExcluded(first))
        assertTrue(open().isExcluded(colliding))
        open().setExcluded(first, false)
        assertFalse(open().isExcluded(first))
        assertTrue(open().isExcluded(second))
        assertTrue(open().isExcluded(local))
        assertTrue(open().isExcluded(colliding))
        assertFalse(open().isExcluded(remote))
        open().setExcluded(local, true)
        assertTrue(open().isExcluded(first))
        open().setExcluded(second, true)
        open().setExcluded(local, false)
        assertTrue(open().isExcluded(second))
        assertFalse(open().isExcluded(first))
    }

    @Test fun inconsistentConsentExceptionCannotLiftPrivacyBlocks() {
        val file = Files.createTempDirectory("media-invalid").resolve("preferences.json").toFile()
        file.writeText("""{"v":1,"excluded":[],"exceptions":["${local.value}"]}""")
        val store = FileMediaAutomationPreferences(file)
        assertTrue(store.isExcluded(local))
        assertTrue(store.isExcluded(remote))
        assertTrue(runCatching { store.setExcluded(local, false) }.isFailure)
    }

    @Test fun exclusionsSurviveRestartAndRemainExactEnvironmentScoped() {
        val file = Files.createTempDirectory("media-automation").resolve("preferences.json").toFile()
        val store = FileMediaAutomationPreferences(file)
        assertFalse(store.isExcluded(local))
        store.setExcluded(local, true)
        val restarted = FileMediaAutomationPreferences(file)
        assertTrue(restarted.isExcluded(local))
        assertFalse(restarted.isExcluded(remote))
        restarted.setExcluded(local, false)
        assertFalse(FileMediaAutomationPreferences(file).isExcluded(local))
    }

    @Test fun unreadablePreferencesNeverEnableBackgroundLookups() {
        val file = Files.createTempDirectory("media-automation").resolve("preferences.json").toFile()
        file.writeText("broken preferences")
        assertTrue(FileMediaAutomationPreferences(file).isExcluded(local))
    }
    @Test fun aFailureBeforeTemporaryFileCreationStillBlocksAutomaticLookup() {
        val parent = Files.createTempDirectory("media-automation").toFile()
        val store = FileMediaAutomationPreferences(parent.resolve("preferences.json"))
        assertFalse(store.isExcluded(local))
        assertTrue(parent.delete())
        parent.writeText("a file now blocks the preference directory")
        assertTrue(runCatching { store.setExcluded(local, true) }.isFailure)
        assertTrue(store.isExcluded(local))
    }

}
