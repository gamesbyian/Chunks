package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.*
import org.junit.Test

class TransferCatalogTest {
    private val examples = listOf(
        RemoteTransfer("A", "Star.Trek.S01E01.mkv", 100, 60, true, "/tv", 250, 10),
        RemoteTransfer("B", "Spider-Man.028.cbz", 80, 80, false, "/comics", 0, 5),
        RemoteTransfer("C", "obscure.xyz", 900, 10, true, "/unsorted", 100, 0)
    )

    @Test fun filtersSearchAndSortingAreStable() {
        assertEquals(2, TransferCatalog.visible(examples, "", TransferFilter.ACTIVE, TransferOrder.NAME).size)
        assertEquals("B", TransferCatalog.visible(examples, "", TransferFilter.COMPLETE, TransferOrder.NAME).single().hash)
        assertEquals("C", TransferCatalog.visible(examples, "", TransferFilter.NEEDS_SORTING, TransferOrder.NAME).single().hash)
        assertEquals("A", TransferCatalog.visible(examples, "/tv", TransferFilter.ALL, TransferOrder.NAME).single().hash)
        assertEquals("C", TransferCatalog.visible(examples, "", TransferFilter.ALL, TransferOrder.SIZE).first().hash)
        assertEquals("A", TransferCatalog.visible(examples, "", TransferFilter.ALL, TransferOrder.SPEED).first().hash)
    }

    @Test fun startedFlagDoesNotImplyActualTrafficAndUnknownIsNotZero() {
        val unknown = RemoteTransfer("N", "Not Observed", 100, 0, true, "/x", null, null)
        val zero = RemoteTransfer("Z", "Started but no traffic", 100, 40, true,
            "/x", 0, 0)
        val uploading = RemoteTransfer("U", "Upload only", 100, 100, true,
            "/x", 0, 20)
        val moving = RemoteTransfer("M", "Downloading", 100, 20, true,
            "/x", 120, 0)
        val stopped = RemoteTransfer("S", "Stopped", 100, 20, false, "/x", 0, 0)
        val rows = listOf(unknown, zero, uploading, moving, stopped)
        fun hashes(filter: TransferFilter) =
            TransferCatalog.visible(rows, "", filter, TransferOrder.NAME)
                .map { it.hash }.toSet()
        assertEquals(setOf("N", "Z", "U", "M"), hashes(TransferFilter.ACTIVE))
        assertEquals(setOf("U", "M"), hashes(TransferFilter.TRANSFERRING))
        assertEquals(setOf("Z"), hashes(TransferFilter.ZERO_DOWNLOAD))
        assertFalse(hashes(TransferFilter.ZERO_DOWNLOAD).contains("N"))
        assertFalse(hashes(TransferFilter.ZERO_DOWNLOAD).contains("U"))
    }

    @Test fun groupingsAreSemanticAndPhysicalSeparately() {
        assertEquals(3, TransferCatalog.places(examples).size)
        val ideas = TransferCatalog.organizationIdeas(examples)
        assertEquals(listOf("Spider-Man" to 1, "Star Trek" to 1), ideas.collections)
        assertEquals(listOf("A", "B"), ideas.examples.map { it.first.hash })
    }

    @Test fun organizationCountsEveryCollectionAfterTheExampleLimitInOnePass() {
        val fixture = List(100) { n ->
            examples.first().copy(hash = "$n", name = if (n < 80) "Star.Trek.$n.mkv" else "Spider-Man.$n.cbz")
        }
        var rowsRead = 0
        val counted = object : AbstractList<RemoteTransfer>() {
            override val size get() = fixture.size
            override fun get(index: Int): RemoteTransfer {
                rowsRead++
                return fixture[index]
            }
        }
        val ideas = TransferCatalog.organizationIdeas(counted)
        assertEquals(listOf("Star Trek" to 80, "Spider-Man" to 20), ideas.collections)
        assertEquals(fixture.take(60), ideas.examples.map { it.first })
        assertEquals(100, rowsRead)
    }

    @Test fun byteUnitsKeepTheExistingBinaryScale() {
        assertEquals("1.0 KiB", Units.bytes(1024))
    }

    @Test fun everyServerOrderReversesWithUnknownsLastAndFixedTies() {
        val big = RemoteTransfer("1", "Big", 900, 810, true, "/x", 300, 0)
        val small = RemoteTransfer("2", "small", 10, 1, true, "/x", 5, 0)
        val tieA = RemoteTransfer("3", "Tie", 50, 25, true, "/x", 20, 0)
        val tieB = RemoteTransfer("4", "tie", 50, 25, true, "/x", 20, 0)
        // Metadata-less magnet with no reported rate: size, progress and speed are unknown.
        val magnet = RemoteTransfer("5", "Magnet", 0, 0, true, "/x", null, null)
        val rows = listOf(magnet, tieB, small, big, tieA)
        fun hashes(order: TransferOrder, direction: UnifiedSortDirection) =
            TransferCatalog.visible(rows, "", TransferFilter.ALL, order, direction).map { it.hash }
        for (order in listOf(TransferOrder.SIZE, TransferOrder.PROGRESS, TransferOrder.SPEED)) {
            assertEquals(order.name, listOf("1", "3", "4", "2", "5"),
                hashes(order, UnifiedSortDirection.DESCENDING))
            assertEquals(order.name, listOf("2", "3", "4", "1", "5"),
                hashes(order, UnifiedSortDirection.ASCENDING))
        }
        assertEquals(listOf("1", "5", "2", "3", "4"), hashes(TransferOrder.NAME, UnifiedSortDirection.ASCENDING))
        assertEquals(listOf("3", "4", "2", "5", "1"), hashes(TransferOrder.NAME, UnifiedSortDirection.DESCENDING))
        // Default arguments keep the established natural directions.
        assertEquals(hashes(TransferOrder.SIZE, UnifiedSortDirection.DESCENDING),
            TransferCatalog.visible(rows, "", TransferFilter.ALL, TransferOrder.SIZE).map { it.hash })
        assertEquals("Largest first", TransferOrder.SIZE.directionLabel(UnifiedSortDirection.DESCENDING))
        assertEquals("Slowest first", TransferOrder.SPEED.directionLabel(UnifiedSortDirection.ASCENDING))
        val invalidSize = magnet.copy(hash = "6", name = "Unreported", sizeBytes = -1)
        for (direction in UnifiedSortDirection.entries) {
            assertEquals(listOf(small, invalidSize), TransferCatalog.visible(listOf(invalidSize, small), "",
                TransferFilter.ALL, TransferOrder.PROGRESS, direction))
        }
    }

    @Test fun searchFindsAnExactInfohashCaseInsensitively() {
        val target = RemoteTransfer("ab".repeat(20), "Target", 10, 0, false, "/x")
        val other = RemoteTransfer("cd".repeat(20), "Other", 10, 0, false, "/x")
        assertEquals(listOf(target.hash), TransferCatalog.visible(listOf(other, target), "AB".repeat(20),
            TransferFilter.ALL, TransferOrder.NAME).map { it.hash })
    }

    @Test fun readableFieldsMatchTyposWithoutChangingSortOrIdentityLookup() {
        val target = RemoteTransfer("ab".repeat(20), "The.Office.S02E04", 10, 0, false, "/Archive")
        val other = RemoteTransfer("cd".repeat(20), "The.Office.S02E04", 20, 0, false, "/Archive")
        val rows = listOf(target, other)
        fun search(query: String) = TransferCatalog.visible(rows, query, TransferFilter.ALL, TransferOrder.SIZE)
        assertEquals(listOf(other, target), search("arhcive offcie"))
        assertEquals(emptyList<RemoteTransfer>(), search("offcie S02E05"))
        assertEquals(listOf(target), search("AB".repeat(20)))
        assertEquals(emptyList<RemoteTransfer>(), search("ab".repeat(19) + "ac"))
        assertEquals(listOf(target), search("ababab"))
    }

    @Test fun progressSortDoesNotOverflowOnHugeTorrents() {
        val huge = 20_000_000_000_000L
        val almost = RemoteTransfer("1".repeat(40), "Almost", huge, huge - 1_000_000_000_000L, true, "/x")
        val little = RemoteTransfer("2".repeat(40), "Little", huge, 1_000_000_000_000L, true, "/x")
        assertEquals(listOf("1".repeat(40), "2".repeat(40)), TransferCatalog.visible(listOf(little, almost), "",
            TransferFilter.ALL, TransferOrder.PROGRESS, UnifiedSortDirection.DESCENDING).map { it.hash })
    }
}
