package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.*
import org.junit.Test

class UnifiedTransferCatalogTest {
    private val local = EnvironmentId("local")
    private val server1 = EnvironmentId("seedhost-1")
    private val server2 = EnvironmentId("seedhost-2")
    private fun hash(letter: Char) = letter.toString().repeat(40)
    private fun item(env: EnvironmentId, h: Char, name: String, value: Long? = null) =
        UnifiedTransferObservation(
            UnifiedTransferKey.of(env, hash(h)), name, name, value,
            value?.toInt(), true, value, value, value?.toInt(),
            addedAtEpochMillis = value, finishedAtEpochMillis = value, ratioThousandths = value,
            remainingWantedBytes = value,
            swarm = SwarmHealthFacts("Test", 100, value?.toInt(), null, null, null, value?.toInt())
        )
    private fun snapshot(env: EnvironmentId, vararg items: UnifiedTransferObservation,
                         availability: EnvironmentAvailability = EnvironmentAvailability.LIVE,
                         complete: Boolean = true) =
        EnvironmentTransferSnapshot(env, availability, complete, 100L, items.toList())

    @Test fun sameHashAcrossEnvironmentsIsDistinctAndNeverDeduplicated() {
        val localStatus = LocalTransferStatus(
            hash('a'), "Episode", LocalTransferState.DOWNLOADING, false,
            250_000, 1024, 256, 256, 2, 1, "/private", null
        )
        val remote = RemoteTransfer(hash('a').uppercase(), "Episode", 1024, 256, true, "/server",
            downBytesPerSecond = null)
        val a = UnifiedTransferObservations.fromLocal(local, localStatus)
        val b = UnifiedTransferObservations.fromRTorrent(server1, remote)
        val result = UnifiedTransferCatalog.query(listOf(snapshot(local, a),
            snapshot(server1, b)), UnifiedTransferQuery())
        assertEquals(2, result.transfers.size)
        assertEquals(a.key.infoHash, b.key.infoHash)
        assertNotEquals(a.key, b.key)
        assertNull(b.downloadBytesPerSecond)
        assertEquals(0L, a.downloadBytesPerSecond)
        assertEquals("/private", a.reportedSaveFolder)
        assertEquals("/server", b.reportedSaveFolder)
        assertFalse(result.hasIncompleteOrStaleSource)
    }

    @Test fun typoSearchKeepsSameHashJobsDistinctAndRespectsTheSelectedClients() {
        val device = item(local, 'a', "The.Office.S02E04", 10L)
        val remote = item(server1, 'a', "The.Office.S02E04", 20L)
        val sources = listOf(snapshot(local, device), snapshot(server1, remote))
        val query = UnifiedTransferQuery(search = "S02E04 offcie", sortKey = UnifiedSortKey.SIZE,
            direction = UnifiedSortDirection.DESCENDING)
        assertEquals(listOf(remote.key, device.key), UnifiedTransferCatalog.query(sources, query).transfers.map { it.key })
        assertEquals(listOf(device.key), UnifiedTransferCatalog.query(sources,
            query.copy(scope = EnvironmentViewScope.Only(setOf(local)))).transfers.map { it.key })
        assertTrue(UnifiedTransferCatalog.query(sources, query.copy(search = "S02E05 offcie")).transfers.isEmpty())
    }

    @Test fun fullV1LookupDoesNotReturnAV2HashWithTheSamePrefix() {
        val v1 = item(local, 'a', "Exact v1")
        val v2 = item(server1, 'a', "Different v2")
            .copy(key = UnifiedTransferKey.of(server1, "a".repeat(40) + "b".repeat(24)))
        val rows = listOf(snapshot(local, v1), snapshot(server1, v2))
        assertEquals(listOf(v1.key), UnifiedTransferCatalog.query(rows,
            UnifiedTransferQuery(search = v1.key.infoHash)).transfers.map { it.key })
        assertEquals(setOf(v1.key, v2.key), UnifiedTransferCatalog.query(rows,
            UnifiedTransferQuery(search = "aaaa")).transfers.map { it.key }.toSet())
    }

    @Test fun unreportedSaveFolderNeverBecomesAClaimAboutServerOrLocalFiles() {
        val remote = RemoteTransfer(hash('a'), "Server", 1000, 500, true, "")
        assertNull(UnifiedTransferObservations.fromRTorrent(server1, remote).reportedSaveFolder)
        val localUnknown = LocalTransferStatus(hash('b'), "Local", LocalTransferState.UNKNOWN,
            true, 0, 0, 0, 0, 0, 0, "", null)
        assertNull(UnifiedTransferObservations.fromLocal(local, localUnknown).reportedSaveFolder)
    }

    @Test fun ratioIsOptionalServerEvidenceNeverFabricatedForLocalOrUnknownRemote() {
        val serverReported = RemoteTransfer(hash('b'), "A", 1000, 750, true, "/remote",
            ratioThousandths = 1250)
        val remoteUnknown = serverReported.copy(hash = hash('c'), ratioThousandths = null)
        val invalid = serverReported.copy(hash = hash('d'), ratioThousandths = -1)
        assertEquals(1250L,
            UnifiedTransferObservations.fromRTorrent(server1, serverReported).ratioThousandths)
        assertNull(UnifiedTransferObservations.fromRTorrent(server1, remoteUnknown).ratioThousandths)
        assertNull(UnifiedTransferObservations.fromRTorrent(server1, invalid).ratioThousandths)
        val localObserved = LocalTransferStatus(hash('e'), "Local", LocalTransferState.SEEDING,
            false, 1_000_000, 1000, 1000, 1000, 2000, 0, "/local", null)
        assertNull(UnifiedTransferObservations.fromLocal(local, localObserved).ratioThousandths)
    }

    @Test fun allNumericKeysReverseAndKeepUnknownLastInBothDirections() {
        // Remaining bytes grow faster than the speed, so the time left has the same order as every other value.
        fun known(row: UnifiedTransferObservation, value: Long) = row.copy(remainingWantedBytes = value * value, uploadedBytes = value,
            lastActiveAtEpochMillis = value, clientQueuePlace = value.toInt())
        val first = known(item(local, 'a', "Alpha", 10L), 10L)
        val second = known(item(local, 'b', "Beta", 20L), 20L)
        val unknown = item(local, 'c', "Unknown")
        val source = snapshot(local, second, unknown, first)
        for (key in UnifiedSortKey.entries.filter { it != UnifiedSortKey.NAME }) {
            val asc = UnifiedTransferCatalog.query(listOf(source),
                UnifiedTransferQuery(sortKey = key, direction = UnifiedSortDirection.ASCENDING))
            val desc = UnifiedTransferCatalog.query(listOf(source),
                UnifiedTransferQuery(sortKey = key, direction = UnifiedSortDirection.DESCENDING))
            assertEquals("Ascending $key", listOf(first, second, unknown), asc.transfers)
            assertEquals("Descending $key", listOf(second, first, unknown), desc.transfers)
        }
        assertEquals(listOf(first, second, unknown), UnifiedTransferCatalog.query(listOf(source),
            UnifiedTransferQuery(sortKey = UnifiedSortKey.NAME)).transfers)
        assertEquals(listOf(unknown, second, first), UnifiedTransferCatalog.query(listOf(source),
            UnifiedTransferQuery(sortKey = UnifiedSortKey.NAME,
                direction = UnifiedSortDirection.DESCENDING)).transfers)
    }

    @Test fun newFiltersIgnoreUnreportedFactsAndCheckProgressButKeepMagnetsWithoutFiles() {
        val whole = item(local, 'a', "Whole", 10L).copy(progressPpm = 1_000_000)
        val partial = item(local, 'b', "Partial", 10L).copy(trackers = TrackerFacts.of(2, 1, 0, 1))
        val checking = item(local, 'd', "Checking", 10L).copy(checkingExistingData = true)
        val magnet = item(local, 'e', "Magnet").copy(metadataPending = true)
        val quiet = item(server1, 'c', "Quiet")
        val sources = listOf(snapshot(local, whole, partial, checking, magnet), snapshot(server1, quiet))
        fun shown(filter: UnifiedTransferFilter) =
            UnifiedTransferCatalog.query(sources, UnifiedTransferQuery(filter = filter)).transfers
        assertEquals(listOf(magnet, partial), shown(UnifiedTransferFilter.BELOW_FULL))
        assertEquals(listOf(partial), shown(UnifiedTransferFilter.TRACKER_ERROR))
    }

    @Test fun remainingBytesForThisDeviceNeedKnownFilesAndNoRunningCheck() {
        fun left(state: LocalTransferState, wanted: Long, done: Long) = UnifiedTransferObservations.fromLocal(local,
            LocalTransferStatus(hash('a'), "Local", state, false, 0, wanted, done, 0, 0, 0, "/local", null)).remainingWantedBytes
        assertEquals(60L, left(LocalTransferState.DOWNLOADING, 100, 40))
        assertEquals(0L, left(LocalTransferState.SEEDING, 100, 100))
        assertNull(left(LocalTransferState.CHECKING, 100, 40))
        assertNull(UnifiedTransferObservations.fromRTorrent(server1,
            RemoteTransfer(hash('b'), "Skipped files", 1000, 200, true, "/srv")).remainingWantedBytes)
    }

    @Test fun nameKeysPreserveRootLowercaseOrderingAndExactTiesAcrossQueries() {
        // Include strings for which ignoreCase comparison is not equivalent to
        // whole-string Locale.ROOT normalization (notably dotted capital I).
        val names = listOf("Alpha", "ALPHA", "alpha", "İ", "I", "i", "ı",
            "Σ", "σ", "ς", "ΟΣ", "ος", "οσ", "Straße", "STRASSE", "", "É", "é")
        val sources = listOf(server1, local).map { env ->
            EnvironmentTransferSnapshot(env, EnvironmentAvailability.LIVE, true, 100L,
                names.mapIndexed { index, name ->
                    UnifiedTransferObservation(
                        UnifiedTransferKey.of(env, index.toString(16).padStart(40, '0')),
                        name, name, null, null, null, null, null, null)
                }.reversed())
        }
        fun reference(rows: List<UnifiedTransferObservation>, direction: UnifiedSortDirection) =
            rows.sortedWith(Comparator { a, b ->
                val primary = a.displayName.lowercase(java.util.Locale.ROOT)
                    .compareTo(b.displayName.lowercase(java.util.Locale.ROOT))
                if (primary != 0) {
                    if (direction == UnifiedSortDirection.ASCENDING) primary else -primary
                } else {
                    val env = a.key.environment.value.compareTo(b.key.environment.value)
                    if (env != 0) env else a.key.infoHash.compareTo(b.key.infoHash)
                }
            })
        for (direction in UnifiedSortDirection.entries) {
            val query = UnifiedTransferQuery(direction = direction)
            val result = UnifiedTransferCatalog.query(sources, query)
            assertEquals(reference(sources.flatMap { it.transfers }, direction), result.transfers)
            val grouped = UnifiedTransferCatalog.query(sources, query.copy(
                groupByEnvironment = true, environmentOrder = listOf(server1, local)))
            assertEquals(sources.flatMap { reference(it.transfers, direction) }, grouped.transfers)
            val renamed = sources.map { source ->
                source.copy(transfers = source.transfers.mapIndexed { index, row ->
                    if (index == 0) row.copy(displayName = "ZZZ renamed") else row
                })
            }
            assertEquals(reference(renamed.flatMap { it.transfers }, direction),
                UnifiedTransferCatalog.query(renamed, query).transfers)
            // A later query must use only its newly selected names.
            val subset = query.copy(scope = EnvironmentViewScope.Only(setOf(local)), search = "alpha")
            assertEquals(reference(renamed.last().transfers.filter {
                it.displayName.contains("alpha", ignoreCase = true)
            }, direction), UnifiedTransferCatalog.query(renamed, subset).transfers)
        }
    }

    @Test fun groupedAndUngroupedApplySameComparatorAndPreserveSelection() {
        val a = item(local, 'a', "Zebra", 30L)
        val b = item(local, 'b', "Apple", 10L)
        val c = item(server1, 'c', "Beta", 40L)
        val d = item(server1, 'd', "Cherry", 20L)
        val sources = listOf(snapshot(local, a, b), snapshot(server1, c, d))
        val sort = UnifiedTransferQuery(sortKey = UnifiedSortKey.SIZE,
            direction = UnifiedSortDirection.DESCENDING)
        assertEquals(listOf(c, a, d, b), UnifiedTransferCatalog.query(sources, sort).transfers)
        val grouped = UnifiedTransferCatalog.query(sources, sort.copy(groupByEnvironment = true,
            environmentOrder = listOf(server1, local)))
        assertEquals(listOf(c, d, a, b), grouped.transfers)
        assertEquals(listOf(server1, local), grouped.groups.map { it.source.environment })
        val reverse = UnifiedTransferCatalog.query(sources, sort.copy(groupByEnvironment = true,
            direction = UnifiedSortDirection.ASCENDING))
        assertEquals(listOf(b, a, d, c), reverse.transfers)
    }

    @Test fun groupingManySourcesRetainsEmptyGroupsAndCommonReversibleOrdering() {
        val sources = (0 until 40).map { i ->
            val id = EnvironmentId("profile-$i")
            snapshot(id,
                item(id, 'a', "Episode z", 30L).copy(started = false),
                item(id, 'b', "Episode a", 10L),
                item(id, 'c', "Unrelated", 50L))
        }
        val onlyStopped = UnifiedTransferCatalog.query(sources, UnifiedTransferQuery(
            filter = UnifiedTransferFilter.STOPPED, groupByEnvironment = true,
            sortKey = UnifiedSortKey.SIZE, direction = UnifiedSortDirection.DESCENDING))
        assertEquals(40, onlyStopped.groups.size)
        assertTrue(onlyStopped.groups.all { it.transfers.size == 1 })
        val matching = UnifiedTransferCatalog.query(sources, UnifiedTransferQuery(
            search = "Episode", groupByEnvironment = true,
            sortKey = UnifiedSortKey.SIZE, direction = UnifiedSortDirection.ASCENDING))
        assertEquals(40, matching.groups.size)
        assertEquals(80, matching.transfers.size)
        assertTrue(matching.groups.all { it.transfers.map { row -> row.sizeBytes } == listOf(10L, 30L) })
        val reversed = UnifiedTransferCatalog.query(sources, UnifiedTransferQuery(
            search = "Episode", groupByEnvironment = true,
            sortKey = UnifiedSortKey.SIZE, direction = UnifiedSortDirection.DESCENDING))
        assertTrue(reversed.groups.all { it.transfers.map { row -> row.sizeBytes } == listOf(30L, 10L) })
        val noMatches = UnifiedTransferCatalog.query(sources, UnifiedTransferQuery(
            search = "no torrent by this name", groupByEnvironment = true))
        assertEquals(40, noMatches.groups.size)
        assertTrue(noMatches.groups.all { it.transfers.isEmpty() })
    }

    @Test fun selectedSubsetDoesNotSilentlyRetargetMissingOrLockedSource() {
        val stale = snapshot(server1, item(server1, 'a', "Stale"),
            availability = EnvironmentAvailability.OFFLINE)
        val scope = EnvironmentViewScope.Only(setOf(server1, server2))
        val result = UnifiedTransferCatalog.query(listOf(snapshot(local), stale),
            UnifiedTransferQuery(scope = scope))
        assertEquals(listOf(server1), result.sources.map { it.environment })
        assertEquals(setOf(server2), result.missingSelectedEnvironments)
        assertTrue(result.hasIncompleteOrStaleSource)
        val all = UnifiedTransferCatalog.query(listOf(snapshot(local), stale),
            UnifiedTransferQuery(scope = EnvironmentViewScope.All))
        assertEquals(2, all.sources.size)
    }

    @Test fun absentMetadataDoesNotBecomeCompleteOrZeroSizeEvidence() {
        val magnet = LocalTransferStatus(
            hash('b'), "Pending", LocalTransferState.DOWNLOADING_METADATA, true,
            0, 0, 0, 0, 0, 0, "/private", null, metadataKnown = false
        )
        val a = UnifiedTransferObservations.fromLocal(local, magnet)
        assertNull(a.sizeBytes)
        assertNull(a.progressPpm)
        val result = UnifiedTransferCatalog.query(listOf(snapshot(local, a)),
            UnifiedTransferQuery(filter = UnifiedTransferFilter.COMPLETE))
        assertTrue(result.transfers.isEmpty())
    }

    @Test fun sameEnvironmentDuplicatesOrCrossScopeRowsAreRefused() {
        val a = item(local, 'a', "One")
        try {
            snapshot(local, a, a.copy(key = UnifiedTransferKey.of(local, hash('a').uppercase())))
            fail("Expected duplicate identity refusal")
        } catch (_: IllegalArgumentException) {}
        try {
            snapshot(server1, a)
            fail("Expected cross-scope refusal")
        } catch (_: IllegalArgumentException) {}
        try {
            UnifiedTransferCatalog.query(listOf(snapshot(local), snapshot(local)),
                UnifiedTransferQuery())
            fail("Expected duplicate client refusal")
        } catch (_: IllegalArgumentException) {}
    }

    @Test fun filteringIsOverSelectedUnionAndDoesNotModifySnapshots() {
        val running = item(local, 'a', "Run", 4L)
        val stopped = item(server1, 'b', "Stop", 5L).copy(started = false)
        val source1 = snapshot(local, running)
        val source2 = snapshot(server1, stopped)
        val result = UnifiedTransferCatalog.query(listOf(source1, source2),
            UnifiedTransferQuery(filter = UnifiedTransferFilter.STOPPED,
                search = "stop", groupByEnvironment = true))
        assertEquals(listOf(stopped), result.transfers)
        assertEquals(2, result.groups.size)
        assertEquals(1, source1.transfers.size)
        assertEquals(1, source2.transfers.size)
    }
}
