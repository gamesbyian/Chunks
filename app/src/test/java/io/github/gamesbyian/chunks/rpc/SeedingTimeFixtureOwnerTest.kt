package io.github.gamesbyian.chunks.rpc

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixture ownership controls. No daemon, network or native engine is started. */
class SeedingTimeFixtureOwnerTest {
    private val hash = "1".repeat(40)
    private val sibling = "2".repeat(40)

    private fun row(folder: File, identity: String = hash) = ClientTorrent(
        identity, "fixture", ClientRunState.STOPPED, 5L, 5L, 0L, 0L, folder.absolutePath
    )

    private fun withFixture(action: suspend (File, File, SeedingTimeFixtureOwner) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("seeding-owner-control").toFile()
        val folder = Files.createTempDirectory(root.toPath(), "owned-").toFile()
        val prior = File(root, "prior-sibling").apply { writeText("retain") }
        File(folder, "payload").writeText("owned")
        try {
            action(root, folder, SeedingTimeFixtureOwner(folder, hash))
            assertEquals("retain", prior.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun independentlyVerifiedAbsenceReleasesOnlyTheOwnedBacking() = withFixture { _, folder, owner ->
        var reads = 0
        var writes = 0
        val stages = mutableListOf<String>()
        owner.retire({ if (reads++ == 0) listOf(row(folder)) else emptyList() }, {
            writes++
            // Even with a lost response, a separate complete inventory can
            // verify absence. It never authorizes a second removal.
            ClientOperationOutcome.Uncertain(hash, "lost response")
        }, { stages += it })
        assertEquals(1, writes)
        assertEquals(2, reads)
        assertFalse(folder.exists())
        assertEquals(listOf("cleanup=Uncertain",
            "cleanup_job_write=1 registration_absent=true backing_retired=true"), stages)
    }

    @Test fun daemonLossOrStillRegisteredJobPreservesBackingAndNeverRetries() = withFixture { _, folder, owner ->
        for (lost in listOf(false, true)) {
            var reads = 0
            var writes = 0
            val stages = mutableListOf<String>()
            val failure = runCatching {
                owner.retire({
                    if (reads++ == 0) listOf(row(folder))
                    else if (lost) error("unavailable") else listOf(row(folder))
                }, {
                    writes++
                    ClientOperationOutcome.Pending(hash, null, "waiting")
                }, { stages += it })
            }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(1, writes)
            assertEquals("owned", File(folder, "payload").readText())
            assertEquals(listOf("cleanup=Pending",
                "cleanup_job_write=1 registration_absent=false backing_retired=false"), stages)
        }
    }

    @Test fun aSiblingClaimOrWrongDirectoryRefusesBeforeAnyRemoval() = withFixture { root, folder, owner ->
        for (rows in listOf(listOf(row(folder, sibling)), listOf(row(root)))) {
            var writes = 0
            val stages = mutableListOf<String>()
            assertTrue(runCatching {
                owner.retire({ rows }, {
                    writes++
                    ClientOperationOutcome.Verified(hash, null)
                }, { stages += it })
            }.isFailure)
            assertEquals(0, writes)
            assertEquals("owned", File(folder, "payload").readText())
            assertEquals(listOf("cleanup=Unverified",
                "cleanup_job_write=0 registration_absent=false backing_retired=false"), stages)
        }
    }
}
