package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.*
import org.junit.Test

class AliasReviewPlannerTest {
    private val a = "A".repeat(40)
    private val b = "B".repeat(40)
    private val c = "C".repeat(40)
    private val episode = "Celebrity.Jeopardy.S04E02.720p.HEVC.x265-MeGusta.mkv"

    private fun transfer(hash: String, title: String) =
        RemoteTransfer(hash, title, 100, 50, true, "/server/library")

    @Test fun laterPagesAndSearchReachPastTheBatchLimitWithoutExpandingWriteAuthority() {
        val rows = (1..205).map { transfer("%040x".format(it), if (it == 205) "Unique.$episode" else episode) }
        fun page(query: String, index: Int) = AliasReviewPlanner.page(rows, query, index) { it.name }
        assertEquals(rows, (0..2).flatMap { page("", it).second })
        assertEquals(5, page("", 12).second.size)
        assertEquals(1 to rows.takeLast(1), page(" unique ", 1))
        assertEquals(0, page("missing", 0).first)
        val proposals = AliasReviewPlanner.discover(page("", 2).second, { false })
        assertEquals(5, proposals.size)
        assertThrows(IllegalArgumentException::class.java) {
            AliasReviewPlanner.prepare(proposals, mapOf(rows.first().hash to "Wrong page"))
        }
    }

    @Test fun detectsConservativeSuggestionsWithoutTouchingRemoteTransferFields() {
        val original = transfer(a, episode)
        val plans = AliasReviewPlanner.discover(listOf(
            original,
            transfer(b, "file.unknown"),
            transfer(c, "A.Movie.2024.1080p.mkv")
        ), { false })
        assertEquals(listOf(a, c), plans.map { it.hash })
        assertEquals("Celebrity Jeopardy S04E02", plans.first().suggestedName)
        assertFalse(plans.any { it.suggestedName.contains("Chalamet") })
        assertEquals(episode, original.name)
        assertEquals("/server/library", original.directory)
    }

    @Test fun confirmedIdentityLeadsAndCanProposeNamesFilenameCleanupCannot() {
        val identity = DisplayNameSuggestion("Babylon 5 S01E02 (1994)", "Identified media (TVmaze)")
        val plans = AliasReviewPlanner.discover(listOf(transfer(a, episode), transfer(b, "file.unknown"),
            transfer(c, "A.Movie.2024.1080p.mkv")), { false },
            identified = { t -> when (t.hash) { a -> listOf(identity); b -> listOf(DisplayNameSuggestion("Some Work", "Identified media (TMDB)"))
                else -> listOf(DisplayNameSuggestion("A.Movie.2024.1080p.mkv", "same as original")) } })
        assertEquals(listOf(a, b, c), plans.map { it.hash })
        assertEquals(identity.name, plans[0].suggestedName)
        assertEquals("Filename cleanup stays as an alternative", "Celebrity Jeopardy S04E02", plans[0].alternatives[1].name)
        assertEquals("Some Work", plans[1].suggestedName)
        assertTrue("A name equal to the original is never proposed", plans[2].alternatives.none { it.name == "A.Movie.2024.1080p.mkv" })
    }

    @Test fun skipsExistingAliasesAndDuplicateOrInvalidServerHashes() {
        val plans = AliasReviewPlanner.discover(listOf(
            transfer(a, episode),
            transfer(a.lowercase(), "Different.Movie.2020.mp4"),
            transfer("bad", "Show.S01E01.mkv"),
            transfer(b, "Series.S01E02.mkv")
        ), { it.hash == b })
        assertEquals(listOf(a), plans.map { it.hash })
    }

    @Test fun explicitBatchValidatesEveryDraftBeforeAnyWrite() {
        val proposals = AliasReviewPlanner.discover(
            listOf(transfer(a, episode), transfer(b, "A.Movie.2024.1080p.mkv")),
            { false }
        )
        val writes = AliasReviewPlanner.prepare(proposals, linkedMapOf(
            a to " Celeb Jeopardy S04E02 ",
            b to "A Movie (2024)"
        ))
        assertEquals(2, writes.size)
        assertEquals("Celeb Jeopardy S04E02", writes.first().alias)
        assertEquals(a, writes.first().hash)
        assertEquals(episode, writes.first().originalName)
        for (bad in listOf("", "  ", "x".repeat(161), "trick\u202Ename", "a\nb")) {
            assertThrows(IllegalArgumentException::class.java) {
                AliasReviewPlanner.prepare(proposals, mapOf(a to bad))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            AliasReviewPlanner.prepare(proposals, mapOf(c to "Unknown"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AliasReviewPlanner.prepare(proposals, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            AliasReviewPlanner.prepare(proposals, mapOf(a to episode))
        }
    }

    @Test fun boundedReviewAndUnsupportedUnknownNamesAbstain() {
        val many = (0 until 120).map { i ->
            transfer(i.toString(16).padStart(40, '0'), "Example.Series.S01E02.1080p.mkv")
        }
        assertEquals(100, AliasReviewPlanner.discover(many, { false }).size)
        assertEquals(3, AliasReviewPlanner.discover(many, { false }, limit = 3).size)
        assertThrows(IllegalArgumentException::class.java) {
            AliasReviewPlanner.discover(many, { false }, limit = 101)
        }
    }
}
