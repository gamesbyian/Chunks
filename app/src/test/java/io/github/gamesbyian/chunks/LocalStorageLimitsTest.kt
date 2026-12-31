package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalStorageLimits.Demand
import io.github.gamesbyian.chunks.LocalStorageLimits.Limit
import io.github.gamesbyian.chunks.LocalStorageLimits.Verdict.FITS
import io.github.gamesbyian.chunks.LocalStorageLimits.Verdict.OVER
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalStorageLimitsTest {
    private val root = File("/volume/downloads")
    private fun limit(cap: Long, used: Long?) = Limit(listOf(root), cap, used)
    private fun demand(key: String, growth: Long, path: String = root.path, overridden: Boolean = false) =
        Demand(key, path, growth, overridden)

    @Test fun reservesForEveryRunningDownloadInOrder() {
        val limits = listOf(limit(cap = 100, used = 40))
        assertEquals(mapOf("small" to FITS, "large" to OVER),
            LocalStorageLimits.project(limits, listOf(demand("large", 50), demand("small", 20)), emptySet()))
        assertEquals("one already admitted keeps its room", mapOf("large" to FITS, "small" to OVER),
            LocalStorageLimits.project(limits, listOf(demand("large", 50), demand("small", 20)), setOf("large")))
        assertEquals("a resumed download is counted before others", mapOf("resumed" to OVER, "small" to OVER),
            LocalStorageLimits.project(limits, listOf(demand("small", 20), demand("resumed", 70, overridden = true)), emptySet()))
        assertEquals("exactly full still fits, and a finished write needs nothing", mapOf("done" to FITS, "exact" to FITS),
            LocalStorageLimits.project(limits, listOf(demand("exact", 60), demand("done", 0)), emptySet()))
    }

    @Test fun unknownUsageAndOtherFoldersNeverHold() {
        assertEquals(emptyMap<String, Any>(),
            LocalStorageLimits.project(listOf(limit(cap = 1, used = null)), listOf(demand("a", 50)), emptySet()))
        assertEquals("a known limit still decides beside an unknown one", mapOf("a" to OVER),
            LocalStorageLimits.project(listOf(limit(1, null), limit(10, 0)), listOf(demand("a", 50)), emptySet()))
        val limits = listOf(limit(cap = 10, used = 10))
        assertEquals(mapOf("sibling" to FITS, "inside" to OVER), LocalStorageLimits.project(limits,
            listOf(demand("inside", 6, "${root.path}/show"), demand("sibling", 5, "${root.path}-2")), emptySet()))
    }

    @Test fun allocationReadsAreLimitedToDownloadsUnderAMeasuredCap() {
        fun row(id: Char, place: String) = LocalTransferStatus(id.toString().repeat(40), "test",
            LocalTransferState.DOWNLOADING, false, 0, 42, 0, 0, 0, 0, place, null)
        val covered = row('a', "/volume/downloads/show")
        val unavailable = row('b', "/volume/other")
        val outside = row('c', "/volume/downloads-other")
        val limits = listOf(limit(10, 0), Limit(listOf(File(unavailable.savePath)), 10, null))
        val measured = mutableListOf<String>()
        val demands = LocalStorageLimits.demands(limits, listOf(covered, unavailable, outside), emptyMap()) {
            measured += it.infoHash
            42L
        }
        assertEquals(listOf(covered.infoHash), measured)
        assertEquals(mapOf(covered.infoHash to OVER, outside.infoHash to FITS),
            LocalStorageLimits.project(limits, demands, emptySet()))
    }

    @Test fun overcommittedOverridesCannotWrapAndMakeAnotherDownloadFit() {
        val capped = listOf(limit(cap = 1, used = 0))
        val demands = listOf(demand("first", Long.MAX_VALUE, overridden = true),
            demand("second", Long.MAX_VALUE, overridden = true), demand("later", 1))

        assertEquals(mapOf("first" to OVER, "second" to OVER, "later" to OVER),
            LocalStorageLimits.project(capped, demands, emptySet()))
    }
}
