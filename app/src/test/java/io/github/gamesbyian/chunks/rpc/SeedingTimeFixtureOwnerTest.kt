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
            "cleanup_remove_calls=1 registration_absent=true backing_retired=true"), stages)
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
                "cleanup_remove_calls=1 registration_absent=false backing_retired=false"), stages)
        }
    }

    @Test fun initiallyUnavailableRosterPreservesBackingWithoutCallingRemove() = withFixture { _, folder, owner ->
        val stages = mutableListOf<String>()
        var calls = 0
        assertTrue(runCatching {
            owner.retire({ error("unavailable") }, {
                calls++
                ClientOperationOutcome.Verified(hash, null)
            }, { stages += it })
        }.isFailure)
        assertEquals(0, calls)
        assertEquals("owned", File(folder, "payload").readText())
        assertEquals(listOf("cleanup=Unverified",
            "cleanup_remove_calls=0 registration_absent=false backing_retired=false"), stages)
    }

    @Test fun alreadyAbsentFixtureNeedsNoRemove() = withFixture { _, folder, owner ->
        val stages = mutableListOf<String>()
        owner.retire({ emptyList() }, { error("unexpected remove") }, { stages += it })
        assertFalse(folder.exists())
        assertEquals(listOf("cleanup=Verified",
            "cleanup_remove_calls=0 registration_absent=true backing_retired=true"), stages)
    }

    @Test fun aReplacedDirectoryIsNeverRetired() = withFixture { root, folder, owner ->
        val original = File(root, "original")
        Files.move(folder.toPath(), original.toPath())
        assertTrue(folder.mkdir())
        File(folder, "replacement").writeText("retain")
        val stages = mutableListOf<String>()
        assertTrue(runCatching {
            owner.retire({ error("must not read roster") }, { error("must not remove") }, { stages += it })
        }.isFailure)
        assertEquals("owned", File(original, "payload").readText())
        assertEquals("retain", File(folder, "replacement").readText())
        assertEquals(listOf("cleanup=Unverified",
            "cleanup_remove_calls=0 registration_absent=false backing_retired=false"), stages)
    }

    @Test fun ratioRetirementPreservesScratchIfEitherOwnerCannotBeRetired() = runBlocking {
        val root = Files.createTempDirectory("ratio-owner-control").toFile()
        try {
            for (localFailure in listOf(true, false)) {
                val scratch = OwnedSeedingDirectory(Files.createTempDirectory(root.toPath(), "scratch-").toFile())
                val payload = File(scratch.directory, "payload").apply { writeText("retain") }
                val stages = mutableListOf<String>()
                var remoteCalls = 0
                val failure = runCatching {
                    retireRatioFixture({ if (localFailure) error("live native engine") }, {
                        remoteCalls++
                        error("remote retirement unavailable")
                    }, scratch, { stages += it })
                }.exceptionOrNull()
                assertNotNull(failure)
                assertEquals(if (localFailure) 0 else 1, remoteCalls)
                assertEquals("retain", payload.readText())
                assertEquals(listOf("ratio_cleanup local_engines_retired=${!localFailure} " +
                    "remote_fixture_retired=false local_scratch_retired=false"), stages)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun ratioRetiresBothOwnersBeforeOnlyItsOwnLocalScratch() = runBlocking {
        val root = Files.createTempDirectory("ratio-owner-control").toFile()
        try {
            val prior = File(root, "prior").apply { writeText("retain sibling") }
            val scratch = OwnedSeedingDirectory(Files.createTempDirectory(root.toPath(), "scratch-").toFile())
            val seed = File(scratch.directory, "seed").apply { writeText("seed") }
            val leech = File(scratch.directory, "leech").apply { writeText("leech") }
            val stages = mutableListOf<String>()
            var localRetired = false
            retireRatioFixture({ localRetired = true }, {
                assertTrue("Local engines retire first", localRetired)
                assertTrue(seed.exists() && leech.exists())
            }, scratch, { stages += it })
            assertFalse(scratch.directory.exists())
            assertEquals("retain sibling", prior.readText())
            assertEquals(listOf("ratio_cleanup local_engines_retired=true " +
                "remote_fixture_retired=true local_scratch_retired=true"), stages)
        } finally {
            root.deleteRecursively()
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
                "cleanup_remove_calls=0 registration_absent=false backing_retired=false"), stages)
        }
    }
}
