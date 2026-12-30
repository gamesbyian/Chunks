package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.FileSearchLimitReached
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectedFileSearchTest {
    private fun key(client: String, hash: Char = 'a') =
        UnifiedTransferKey.of(EnvironmentId(client), hash.toString().repeat(40))

    private fun file(index: Int, path: String, completed: Long? = null) =
        ClientFile(index, path, 100L, completed, ClientFilePriority.NORMAL)

    private fun target(client: String, files: List<ClientFile>, hash: Char = 'a',
                       pending: Boolean? = false) =
        SelectedFileSearch.Target(key(client, hash), client, "Transfer $client", pending,
            read = { files }, authorized = { true })

    private fun result(outcome: SelectedFileSearch.Outcome) =
        (outcome as SelectedFileSearch.Outcome.Observed).result

    @Test fun sameNamesRequireTwoDistinctJobsAfterAllFiltersAndKeepEachOriginalIndex() = runBlocking {
        val first = target("one", listOf(file(5, "A/x.mkv", 100), file(9, "B/x.mkv", 100),
            file(1, "episode"), file(2, "episode"), file(3, "extra"), file(4, "Case")))
        val second = target("two", listOf(file(7, "other\\x.mkv", 1), file(8, "extra").copy(sizeBytes = 99),
            file(6, "case")))
        val filter = SelectedFileSearch.Filters(acrossJobs = true)
        val targets = listOf(first, second, target("pending", emptyList(), pending = true))
        val report = result(SelectedFileSearch.scan("", targets, { true }, filters = filter))
        assertEquals(listOf(5, 9, 7), report.matches.map { it.index })
        assertTrue(report.hasCoverageGap)
        assertEquals(300.toBigInteger(), report.matchedBytes)
        assertTrue(result(SelectedFileSearch.scan("", targets, { true },
            filters = filter.copy(progress = SelectedFileSearch.Progress.COMPLETE))).matches.isEmpty())
        assertFalse(filter.copy(owner = first.key).valid)
        assertEquals(SelectedFileSearch.Outcome.InvalidRequest,
            SelectedFileSearch.scan("", listOf(first), { true }, filters = filter))
    }

    @Test fun byteTotalsStayExactAcrossRepeatedOverflowsAndUnknownProgress() = runBlocking {
        val limit = Long.MAX_VALUE
        val large = (1..4).map { index ->
            file(index, "large-$index", if (index == 4) null else 0).copy(sizeBytes = limit)
        }
        val report = result(SelectedFileSearch.scan("large", listOf(target("one", large)), { true }))
        assertEquals(limit.toBigInteger() * 4.toBigInteger(), report.matchedBytes)
        assertEquals(limit.toBigInteger() * 3.toBigInteger(), report.reportedRemaining)
        assertEquals(1, report.unknownProgress)
    }

    @Test fun sortingUsesObservedRowsWithoutRequeryOrIndexChanges() = runBlocking {
        var reads = 0
        val first = target("first", emptyList()).copy(read = {
            reads++
            listOf(file(70, "z/clip.mkv"), file(19, "clip.mkv", 99))
        })
        val second = target("second", listOf(file(19, "clip.mkv", 0).copy(sizeBytes = Long.MAX_VALUE)))
        val found = result(SelectedFileSearch.scan("clip.mkv", listOf(first, second), { true }))
        val original = found.matches
        assertEquals(3, original.size)
        assertEquals(listOf(70, 19, 19), original.map { it.index })
        assertEquals(listOf(original[1], original[2], original[0]), found.ordered(SelectedFileSearch.Order.PATH))
        assertEquals(listOf(original[2], original[1], original[0]), found.ordered(SelectedFileSearch.Order.REMAINING))
        assertEquals(second.key, found.ordered(SelectedFileSearch.Order.SIZE).first().key)
        assertEquals(original.map { it.cost }.sortedBy { it }, found.ordered(SelectedFileSearch.Order.RELEVANCE).map { it.cost })
        assertTrue(found.ordered(SelectedFileSearch.Order.SOURCE) === original)
        assertEquals(1, reads)
    }

    @Test fun privateDefinitionReadsRequireFreshConsentAndExactScope() = runBlocking {
        var reads = 0
        val protectedJob = target("remote", emptyList()).copy(requiresDefinition = true,
            read = { reads++; listOf(file(1, "clip.mkv")) })
        val ordinary = target("second", listOf(file(1, "clip.mkv")))
        val both = listOf(protectedJob, ordinary)
        assertTrue(result(SelectedFileSearch.scan("clip", both, { true })).hasCoverageGap)
        assertEquals(0, reads)
        result(SelectedFileSearch.scan("clip", both, { true },
            filters = SelectedFileSearch.Filters(owner = ordinary.key), includeDefinitions = true))
        assertEquals(0, reads)
        assertEquals(2, result(SelectedFileSearch.scan("clip", both, { true }, includeDefinitions = true)).matches.size)
        assertEquals(1, reads)
        assertTrue(result(SelectedFileSearch.scan("clip", both, { true })).hasCoverageGap)
        assertEquals(1, reads)
    }

    @Test fun progressOnlySearchSeparatesUnknownAndEmptyAndCountsRepeatedPathsWithoutOverflow() = runBlocking {
        val selected = listOf(target("one", listOf(file(1, "same"), file(2, "same", 0),
            file(3, "same", 20), file(4, "same", 100), file(5, "empty", 0).copy(sizeBytes = 0))),
            target("two", listOf(file(6, "same", 0).copy(sizeBytes = Long.MAX_VALUE))))
        suspend fun search(progress: SelectedFileSearch.Progress?) = result(SelectedFileSearch.scan(
            if (progress == null) "same" else "", selected, { true }, filters = SelectedFileSearch.Filters(progress = progress)))
        assertEquals(listOf(1), search(SelectedFileSearch.Progress.UNKNOWN).matches.map { it.index })
        assertEquals(listOf(2, 6), search(SelectedFileSearch.Progress.EMPTY).matches.map { it.index })
        assertEquals(listOf(3), search(SelectedFileSearch.Progress.PARTIAL).matches.map { it.index })
        assertEquals(listOf(4, 5), search(SelectedFileSearch.Progress.COMPLETE).matches.map { it.index })
        val all = search(null)
        assertEquals(1, all.unknownProgress)
        assertEquals(Long.MAX_VALUE.toBigInteger() + 400.toBigInteger(), all.matchedBytes)
        assertEquals(Long.MAX_VALUE.toBigInteger() + 180.toBigInteger(), all.reportedRemaining)
    }

    @Test fun filtersBindAnExactOwnerAndUseOnlyObservedRows() = runBlocking {
        val first = target("Local", listOf(file(0, "movie.mkv")))
        val second = target("Other", listOf(file(8, "album.mkv/readme"), file(10, "folder/MOVIE.MKV"),
            file(11, ".mkv"), file(12, "skip.mkv").copy(priority = ClientFilePriority.SKIP),
            file(13, "tiny.mkv").copy(sizeBytes = 99), file(14, "large.mkv").copy(sizeBytes = 101)))
        val selected = listOf(first.copy(read = { error("unselected owner") }), second)
        val filter = SelectedFileSearch.Filters("mkv", "100", "100", ClientFilePriority.NORMAL, second.key)
        val found = result(SelectedFileSearch.scan("", selected, { true }, filters = filter))
        assertEquals(listOf(second.key), found.sources.map { it.key })
        assertEquals(6, found.sources.single().examined)
        assertEquals(10, found.matches.single().index)
        assertEquals(ClientFilePriority.NORMAL, found.matches.single().priority)
        val skipped = result(SelectedFileSearch.scan("skip", selected, { true },
            filters = filter.copy(priority = ClientFilePriority.SKIP)))
        assertEquals(12, skipped.matches.single().index)
        assertTrue(result(SelectedFileSearch.scan("skip", selected, { true }, filters = filter)).matches.isEmpty())
    }

    @Test fun invalidRangesAndChangedOwnerCannotBroadenARead() = runBlocking {
        var reads = 0
        val only = target("Local", emptyList()).copy(read = { reads++; emptyList() })
        val filter = SelectedFileSearch.Filters()
        for (bad in listOf(filter.copy(minimum = "-1"), filter.copy(maximum = "9223372036854775808"),
            filter.copy(minimum = "10", maximum = "9"), filter.copy(extension = "../txt"),
            filter.copy(owner = key("Different")), filter)) {
            assertEquals(SelectedFileSearch.Outcome.InvalidRequest,
                SelectedFileSearch.scan("", listOf(only), { true }, filters = bad))
        }
        assertEquals(0, reads)
    }

    @Test fun duplicateNamesAndHashesRetainExactClientAndOriginalFileIndices() = runBlocking {
        val a = target("Local", listOf(file(1, "a/Match.mkv"), file(9, "a/Match.mkv"),
            file(15, "skip.txt")))
        val b = target("Remote", listOf(file(7, "a/match.mkv", 42)))
        val found = result(SelectedFileSearch.scan(" MATCH.MKV ", listOf(a, b), { true }, { 77L }))
        assertEquals(listOf(a.key to 1, a.key to 9, b.key to 7),
            found.matches.map { it.key to it.index })
        assertEquals(listOf(null, null, 42L), found.matches.map { it.completedBytes })
        assertTrue(found.matches.all { it.observedAtMillis == 77L })
        assertFalse(found.hasCoverageGap)
    }

    @Test fun typoSearchDoesNotBroadenSelectedJobsOrEpisodeAndExtension() = runBlocking {
        val chosen = target("first", listOf(
            file(2, "The.Office.S02E03.mkv"),
            file(7, "The.Office.S02E04.mp4"),
            file(13, "The.Office.S02E04.mkv")
        ))
        val unavailable = target("second", emptyList()).copy(read = null, authorized = { false })
        val found = result(SelectedFileSearch.scan("offcie S02E04 .mkv", listOf(chosen, unavailable), { true }))

        assertEquals(listOf(chosen.key to 13), found.matches.map { it.key to it.index })
        assertEquals(SelectedFileSearch.Coverage.UNAVAILABLE, found.sources.last().coverage)
    }

    @Test fun missingPendingAndInvalidListsNeverBecomeExhaustiveNoMatch() = runBlocking {
        var calls = 0
        val pending = target("pending", emptyList(), pending = true).copy(read = { calls++; emptyList() })
        val unknown = target("empty", emptyList())
        val offline = target("offline", emptyList()).copy(read = null)
        val duplicate = target("duplicate", listOf(file(0, "match"), file(0, "other")))
        val failed = target("failed", emptyList()).copy(read = { throw java.io.IOException("not available") })
        val limited = target("limited", emptyList()).copy(read = { throw FileSearchLimitReached() })
        val found = result(SelectedFileSearch.scan("match", listOf(pending, unknown, offline, duplicate, failed, limited), { true }))
        assertEquals(0, calls)
        assertTrue(found.matches.isEmpty())
        assertTrue(found.hasCoverageGap)
        assertEquals(listOf(SelectedFileSearch.Coverage.METADATA_PENDING,
            SelectedFileSearch.Coverage.EMPTY_OR_UNKNOWN, SelectedFileSearch.Coverage.UNAVAILABLE,
            SelectedFileSearch.Coverage.INVALID, SelectedFileSearch.Coverage.UNAVAILABLE, SelectedFileSearch.Coverage.LIMITED),
            found.sources.map { it.coverage })
    }

    @Test fun boundsAndPagingPreserveEveryExaminedMatchWithoutSilentTruncation() = runBlocking {
        val large = target("big", List(SelectedFileSearch.MAX_FILES_PER_TRANSFER + 1) { file(it, "match/$it") })
        val found = result(SelectedFileSearch.scan("match", listOf(large), { true }))
        assertEquals(SelectedFileSearch.MAX_FILES_PER_TRANSFER, found.matches.size)
        assertEquals(SelectedFileSearch.Coverage.LIMITED, found.sources.single().coverage)
        assertEquals(found.matches, (0 until found.pageCount).flatMap(found::page))
        assertTrue(found.page(0).size <= SelectedFileSearch.PAGE_SIZE)
        var reads = 0
        val tooMany = List(SelectedFileSearch.MAX_TRANSFERS + 1) { i ->
            target("client-$i", emptyList()).copy(read = { reads++; emptyList() })
        }
        assertEquals(SelectedFileSearch.Outcome.InvalidRequest,
            SelectedFileSearch.scan("match", tooMany, { true }))
        assertEquals(0, reads)
    }

    @Test fun globalFileAndPathBudgetsAreDisclosedAndDoNotReadPastExhaustion() = runBlocking {
        val sources = List(6) { i ->
            target("many-$i", List(SelectedFileSearch.MAX_FILES_PER_TRANSFER) { file(it, "match/$it") })
        }
        val found = result(SelectedFileSearch.scan("match", sources, { true }))
        assertEquals(SelectedFileSearch.MAX_FILES_TOTAL, found.matches.size)
        assertEquals(SelectedFileSearch.Coverage.LIMITED, found.sources[4].coverage)
        assertEquals(0, found.sources[5].examined)

        val longPath = "match" + "a".repeat(SelectedFileSearch.MAX_PATH_LENGTH - 5)
        val long = target("long", List(1_000) { file(it, longPath) })
        val more = target("more", listOf(file(0, longPath)))
        val bounded = result(SelectedFileSearch.scan("match", listOf(long, more), { true }))
        assertTrue(bounded.matches.sumOf { it.path.length } <= SelectedFileSearch.MAX_PATH_CHARS_TOTAL)
        assertEquals(listOf(SelectedFileSearch.Coverage.LIMITED, SelectedFileSearch.Coverage.LIMITED),
            bounded.sources.map { it.coverage })

        val deceptive = target("bidi", listOf(file(0, "match\u202Etxt")))
        val invalid = result(SelectedFileSearch.scan("match", listOf(deceptive), { true }))
        assertTrue(invalid.matches.isEmpty())
        assertEquals(SelectedFileSearch.Coverage.INVALID, invalid.sources.single().coverage)
    }

    @Test fun revokingOwnerDuringReadDiscardsAllEarlierResultsAndDoesNotReadLaterSources() = runBlocking {
        val first = target("first", listOf(file(0, "match")))
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var permitted = true
        val second = target("second", emptyList()).copy(
            read = { waiting.complete(Unit); release.await(); listOf(file(1, "match")) },
            authorized = { permitted })
        var laterReads = 0
        val third = target("third", emptyList()).copy(read = { laterReads++; emptyList() })
        val attempt = async { SelectedFileSearch.scan("match", listOf(first, second, third), { true }) }
        waiting.await()
        permitted = false
        release.complete(Unit)
        assertEquals(SelectedFileSearch.Outcome.Revoked, attempt.await())
        assertEquals(0, laterReads)
    }

    @Test fun viewRevocationAndDuplicateSelectionPreventAnyFurtherReads() = runBlocking {
        var current = true
        var laterReads = 0
        val first = target("first", emptyList()).copy(read = { current = false; listOf(file(0, "match")) })
        val second = target("second", emptyList()).copy(read = { laterReads++; emptyList() })
        assertEquals(SelectedFileSearch.Outcome.Revoked,
            SelectedFileSearch.scan("match", listOf(first, second), { current }))
        assertEquals(0, laterReads)
        assertEquals(SelectedFileSearch.Outcome.InvalidRequest,
            SelectedFileSearch.scan("match", listOf(second, second), { true }))
        assertEquals(0, laterReads)
    }
}
