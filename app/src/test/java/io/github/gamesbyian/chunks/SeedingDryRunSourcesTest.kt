package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.seeding.RateLimit
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingObservation
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingResolution
import io.github.gamesbyian.chunks.seeding.SeedingRule
import java.math.BigDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SeedingDryRunSourcesTest {
    /** Lists transfers with unknown trackers; every mutating call fails the test. */
    private class ReadOnlyPort(val count: Int, val failing: Set<String> = emptySet(),
                               val cancelAt: String? = null) : SeedingController.EnginePort {
        val detailed = mutableListOf<String>()
        override suspend fun transfers() = List(count) { SeedingController.Facts("h$it", 0, null, null) }
        override suspend fun details(facts: SeedingController.Facts): SeedingController.Facts {
            if (facts.infoHash == cancelAt) throw CancellationException("cancelled")
            detailed += facts.infoHash
            if (facts.infoHash in failing) throw IllegalStateException("read failed")
            return facts.copy(trackerUrls = listOf("https://tracker.example.org/a?passkey=secret"), isPrivate = false)
        }
        override suspend fun observe(infoHash: String): SeedingObservation? = fail("observe") as Nothing
        override suspend fun uploadLimit(infoHash: String): Int? = fail("read cap") as Nothing
        override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean = fail("write cap") as Nothing
        override suspend fun pause(infoHash: String): Boolean = fail("pause") as Nothing
        override fun mayMutate(): Boolean = fail("mayMutate") as Nothing
    }

    @Test fun collectReadsDetailsOnlyBoundedAndCountsFailuresWithoutGuessing() = runBlocking {
        val port = ReadOnlyPort(LiveSeedingDryRunSource.MAX_TRANSFERS + 20, failing = setOf("h3", "h7"))
        val snapshot = LiveSeedingDryRunSource.collect(port, { true }) { null }!!
        assertEquals(LiveSeedingDryRunSource.MAX_TRANSFERS, port.detailed.size)
        assertEquals(LiveSeedingDryRunSource.MAX_TRANSFERS + 20, snapshot.listed)
        assertEquals(2, snapshot.unreadable)
        assertEquals(LiveSeedingDryRunSource.MAX_TRANSFERS - 2, snapshot.transfers.size)
        assertTrue(snapshot.transfers.none { it.infoHash == "h3" || it.infoHash == "h7" })
    }

    @Test fun aChangedConnectionDiscardsTheReadAndCancellationPropagates() = runBlocking {
        var current = true
        val port = object : SeedingController.EnginePort by ReadOnlyPort(5) {
            override suspend fun details(facts: SeedingController.Facts): SeedingController.Facts {
                if (facts.infoHash == "h2") current = false
                return facts.copy(trackerUrls = emptyList(), isPrivate = false)
            }
        }
        assertNull("a read across a connection change is never shown", LiveSeedingDryRunSource.collect(port, { current }) { null })
        try {
            LiveSeedingDryRunSource.collect(ReadOnlyPort(5, cancelAt = "h1"), { true }) { null }
            fail("cancellation must propagate")
        } catch (_: CancellationException) {}
    }

    @Test fun previewComparesRuleOrderWithoutRevealingTransferDetailsOrChangingAssignments() {
        val env = SeedingEnvironment("remote:box", "aria2", server = true, previewOnly = true)
        val draft = SeedingRule("r", "Draft", true, setOf("example.org"), policy = SeedingPolicy(),
            environments = setOf(env.id), knownEnvironments = setOf(env.id))
        val earlier = draft.copy(id = "a", name = "Earlier", trackerDomains = setOf("one.example.org"))
        val guarded = draft.copy(id = "b", name = "Private", privateOnly = true)
        val facts = listOf("one", "two", null).mapIndexed { index, host ->
            SeedingController.Facts("hidden$index", 0,
                host?.let { listOf("https://$it.example.org/announce?passkey=secret") }, null)
        }
        val snapshot = SeedingDryRunSnapshot(facts) { null }
        val lines = currentTransferLines(draft, listOf(earlier, guarded), SeedingPolicy(), env, snapshot)
        assertTrue(lines.contains("Matches won by earlier rule “Earlier” · 1"))
        assertTrue(lines.contains("If placed first, this rule would win 2 instead of 0. Unknown results would change from 2 to 1."))
        assertTrue(lines.last().startsWith("Nothing was changed."))
        assertTrue(lines.none { "hidden" in it || "secret" in it || "example.org" in it })
    }

    @Test fun summaryNamesTheBoundAndUnreadableTransfersBeforeNothingWasChanged() {
        val env = SeedingEnvironment("remote:box", "Seedbox", server = true)
        val draft = SeedingRule("r", "R", true, setOf("example.org"), policy = SeedingPolicy(ratioGoal = BigDecimal("1")),
            environments = setOf(env.id), knownEnvironments = setOf(env.id))
        val facts = listOf(SeedingController.Facts("a", 0, listOf("https://example.org/a"), false))
        val lines = currentTransferLines(draft, emptyList(), SeedingPolicy(), env,
            SeedingDryRunSnapshot(facts, listed = 400, unreadable = 2) {
                SeedingController.Assignment(SeedingPolicy(uploadLimit = RateLimit.parse("1 MiB/s").getOrThrow()),
                    SeedingResolution.Source.DEFAULT, null)
            })
        assertEquals(listOf(
            "Checked 1 transfer on Seedbox now.",
            "1 transfer matches this rule.",
            "This rule would apply to 1 if it were added after saving: 1 currently has different limits.",
            "Only the first 3 of 400 transfers were checked.",
            "2 transfers' tracker details couldn't be read, so they weren't checked.",
            "Nothing was changed. Existing transfers keep the limits they were given."), lines)
    }
}
