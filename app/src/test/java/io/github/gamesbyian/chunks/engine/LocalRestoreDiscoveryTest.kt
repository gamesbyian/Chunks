package io.github.gamesbyian.chunks.engine

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule

class LocalRestoreDiscoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun missingStateDirectoryDoesNotStartEngine() {
        assertFalse(LocalRestoreDiscovery.shouldAttemptRestore(File(temp.root, "not-created")))
    }

    @Test fun genuinelyEmptyStateDirectoryDoesNotStartEngine() {
        assertFalse(LocalRestoreDiscovery.shouldAttemptRestore(temp.newFolder("empty")))
    }

    @Test fun existingResumeFileTriggersRestore() {
        val state = temp.newFolder("existing")
        File(state, "a".repeat(40) + ".resume").writeText("fixture")
        assertTrue(LocalRestoreDiscovery.shouldAttemptRestore(state))
    }

    @Test fun transactionalStateWithoutLegacyEventsStillReachesStrictRestore() {
        val state = temp.newFolder("transactional")
        File(state, LocalResumeDatabase.DIRECTORY).mkdir()
        assertTrue(LocalRestoreDiscovery.shouldAttemptRestore(state))
    }

    @Test fun conflictingFileMustReachEnginePreflight() {
        val file = File(temp.root, "collision").apply { writeText("preserved") }
        assertTrue(LocalRestoreDiscovery.shouldAttemptRestore(file))
        assertEquals("preserved", file.readText())
    }

    @Test fun failedStateEnumerationMustNotMeanNoSavedTorrents() {
        val state = temp.newFolder("denied")
        assertTrue(LocalRestoreDiscovery.shouldAttemptRestore(state) { throw IOException("access lost") })
    }

    @Test fun missingParentOrBrokenLinkStaysUnconfirmed() {
        val missing = File(temp.root, "missing-parent")
        assertTrue(LocalRestoreDiscovery.shouldAttemptRestore(File(missing, "state")))
        val link = File(temp.root, "broken-link")
        java.nio.file.Files.createSymbolicLink(link.toPath(), missing.toPath())
        assertTrue(LocalRestoreDiscovery.shouldAttemptRestore(link))
    }

    @Test fun existingStateOpensOnlyItsOwnDirectory() {
        val state = temp.newFolder("only-state")
        val opened = mutableListOf<java.nio.file.Path>()
        assertFalse(LocalRestoreDiscovery.shouldAttemptRestore(state) { path ->
            opened.add(path)
            java.nio.file.Files.newDirectoryStream(path)
        })
        assertEquals(listOf(state.toPath()), opened)
    }

    @Test fun stagingOnlyDoesNotCountAsRestorableTorrent() {
        val state = temp.newFolder("staging")
        File(state, "a".repeat(40) + ".resume.tmp").writeText("incomplete")
        assertFalse(LocalRestoreDiscovery.shouldAttemptRestore(state))
    }
}
