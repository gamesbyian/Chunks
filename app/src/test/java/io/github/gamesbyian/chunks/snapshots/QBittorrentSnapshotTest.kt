package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.DeclaredAddFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.security.SecureRandom
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class QBittorrentSnapshotTest {
    @Test fun bep52ChoicesRequirePayloadOrderExactLevelsAndAtLeastOneWanted() = runBlocking {
        for (hybrid in listOf(false, true)) {
            val names = listOf("x", "y", "z")
            val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("Pack", names.map {
                TorrentMetainfoBuilder.Entry(listOf(it), 16384) { ByteArray(16384) { 1 }.inputStream() }
            }, pieceLength = 16384, hybrid = hybrid), v2Only = !hybrid).torrent
            val identity = TorrentMetainfoReader.reviewLocalFile(bytes).identity
            val key = requireNotNull(identity.v2)
            val native = key.take(40)
            val jobs = listOf(row(native, "Pack", QBittorrentReportedIdentity(native, identity, 1, "/private")))
            val files = names.mapIndexed { i, name ->
                QBittorrentClient.SnapshotFile(i, "Pack/$name", 16384, listOf(1, 0, 6)[i])
            }
            suspend fun capture(observed: List<QBittorrentClient.SnapshotFile>): SnapshotAddChoices? {
                val (archive, _) = captureQBittorrentBep52(jobs, { jobs }, { bytes }, { true },
                    files = { assertEquals(native, it); observed }) { _, _ -> }
                val checked = SnapshotManifestV1.decode(archive)
                val draft = SnapshotAddDraft.Definition.prepare(checked, key, checked.manifest.bep52.single(), false)
                assertArrayEquals(bytes, draft.reviewed.bytes)
                return draft.reviewed.snapshotChoices
            }
            val layout = files.map { DeclaredAddFile(it.index, it.path, it.size) }
            val match = requireNotNull(requireNotNull(capture(files)).match(layout, setOf(ClientFilePriority.HIGH)))
            assertEquals(setOf(1), match.skipped)
            assertEquals(mapOf(2 to ClientFilePriority.HIGH), match.priorities)
            assertNull(capture(files.reversed()))
            assertNull(capture(files.map { it.copy(priority = 0) }))
            assertNull(capture(files.take(2) + files.last().copy(priority = 7)))
            assertNull(capture(files.take(2) + files.last().copy(path = "Pack/moved")))
        }
    }

    @Test fun fullBep52OriginalsReachAddOnlyAfterFreshRegistrationChecks() = runBlocking {
        val originals = listOf(false, true).associate { hybrid ->
            val bytes = ByteArray(40000) { 7 }
            val torrent = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("sample",
                listOf(TorrentMetainfoBuilder.Entry(listOf("x.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                pieceLength = 16384, hybrid = hybrid), v2Only = !hybrid).torrent
            val preview = TorrentMetainfoReader.reviewLocalFile(torrent)
            val locator = requireNotNull(preview.identity.v2).take(40)
            row(locator, preview.name, QBittorrentReportedIdentity(locator, preview.identity, 1, "/private")) to torrent
        }
        val jobs = originals.keys.toList()
        val definitions = originals.entries.associate { it.key.hash to it.value }
        suspend fun capture(before: List<ClientTorrent>, after: List<ClientTorrent> = before) =
            captureQBittorrentBep52(before, { after }, { definitions[it] }, { true }) { _, _ -> }
        val selected = jobs.last()
        val label = requireNotNull(selected.reportedBep52).identity.snapshotLabel()
        val reads = mutableListOf<String>()
        suspend fun subset(name: String) = captureQBittorrentBep52(jobs, { jobs },
            { reads.add(it); definitions[it] }, { true }, selected = mapOf(label to name)) { _, _ -> }
        assertTrue(runCatching { subset("stale") }.isFailure)
        assertTrue(reads.isEmpty())
        assertEquals(label, subset(selected.name).second.single().identity.snapshotLabel())
        assertEquals(listOf(selected.hash), reads)
        val named = SnapshotManifestV1.decode(captureQBittorrentBep52(jobs, { jobs }, { definitions[it] },
            { true }, alias = { if (it.v1 == null) "Pure" else "Hybrid" }) { _, _ -> }.first)
        assertEquals(2, named.manifest.bep52.size)
        for (entry in named.manifest.bep52) {
            val digest = requireNotNull(entry.identity.v2)
            assertNull(SnapshotAddDraft.Definition.prepare(named, digest, entry, false).alias)
            assertEquals(if (entry.identity.v1 == null) "Pure" else "Hybrid",
                SnapshotAddDraft.Definition.prepare(named, digest, entry, true).alias)
        }
        val verified = SnapshotManifestV1.decode(capture(jobs).first)
        assertTrue(verified.manifest.bep52.all { it.displayAlias == null })
        assertEquals(2, verified.manifest.bep52.size)
        for (entry in verified.manifest.bep52) {
            val digest = requireNotNull(entry.identity.v2)
            val draft = SnapshotAddDraft.Definition.prepare(verified, digest, entry, false)
            assertEquals(entry.identity, draft.reviewed.preview.identity)
            assertArrayEquals(definitions.getValue(digest.take(40)), draft.reviewed.bytes)
            assertNull(entry.sourceDirectoryHint)
            val manifest = verified.manifest.copy(bep52 = listOf(entry.copy(sourceDirectoryHint = "/not-portable")))
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotManifestV1.encode(manifest, mapOf(digest to draft.reviewed.bytes))
            }
        }
        assertTrue(runCatching { capture(jobs, jobs.drop(1)) }.isFailure)
        for (job in jobs) {
            val report = requireNotNull(job.reportedBep52)
            val wrong = if (report.identity.v1 == null) TorrentIdentity(null, report.locator + "a".repeat(24))
                else TorrentIdentity("b".repeat(40), report.identity.v2)
            assertTrue(capture(listOf(job.copy(reportedBep52 = report.copy(identity = wrong)))).second.isEmpty())
            assertTrue(capture(listOf(job.copy(name = "renamed"))).second.isEmpty())
        }
    }

    private fun row(hash: String, name: String, reported: QBittorrentReportedIdentity? = null) =
        ClientTorrent(hash, name, ClientRunState.STOPPED, 1, 0, 0, 0, "/srv/private", reported)

    @Test fun recordsV1AndLeavesOutHybridPureV2AndFolders() {
        val v1 = "a".repeat(40)
        val hybridV1 = "b".repeat(40)
        val hybridV2 = "c".repeat(64)
        val pureV2 = "d".repeat(64)
        val hybrid = QBittorrentReportedIdentity(hybridV2.take(40), requireNotNull(TorrentIdentity.decode("1:$hybridV1:$hybridV2")), 1, "/srv")
        val pure = QBittorrentReportedIdentity(pureV2.take(40), requireNotNull(TorrentIdentity.decode("1::$pureV2")), 1, "/srv")
        val capture = SnapshotInventoryCaptureV1.qBittorrent(listOf(row(v1, "one"), row(hybridV2.take(40), "two", hybrid),
            row(pureV2.take(40), "three", pure)), Instant.EPOCH)
        assertEquals(listOf(v1), capture.manifest.items.map { it.infoHashV1 })
        assertTrue(capture.manifest.items.all { it.sourceDirectoryHint == null })
        assertEquals(2, capture.omitted.size)
        val decoded = SnapshotManifestV1.decode(capture.toArchive())
        assertEquals(SnapshotManifestV1.Source.QBITTORRENT, decoded.manifest.source)
        // Inventory without a verified original must never include an alias.
        val hinted = capture.manifest.copy(items = capture.manifest.items.map { it.copy(sourceDirectoryHint = "/srv") })
        assertThrows(IllegalArgumentException::class.java) { SnapshotManifestV1.encode(hinted, emptyMap()) }
        val aliased = capture.manifest.copy(items = capture.manifest.items.map {
            it.copy(settings = SnapshotManifestV1.Settings("Alias", null)) })
        assertThrows(IllegalArgumentException::class.java) { SnapshotManifestV1.encode(aliased, emptyMap()) }
    }

    @Test fun v1SelectionSharesArchiveValidationAcrossPartBoundaries() {
        val partSize = SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS
        val rows = List(partSize + 3) { index -> row(index.toString(16).padStart(40, '0'), "item $index") }.toMutableList()
        rows[10] = rows[10].copy(hash = rows[10].hash.uppercase(), name = "Valid \uD83D\uDE42")
        rows[11] = rows[11].copy(name = "Unsafe\u0000")
        rows[12] = rows[12].copy(name = "Unpaired\uD800")
        rows[13] = rows[13].copy(hash = "wrong")
        val topic = TorrentIdentity(null, "b".repeat(64))
        rows[14] = row(topic.legacyLocator(), "v2", QBittorrentReportedIdentity(topic.legacyLocator(), topic, 1, "/srv"))
        val expected = rows.chunked(partSize).flatMap { group ->
            SnapshotInventoryCaptureV1.qBittorrent(group, Instant.EPOCH).manifest.items.map { it.infoHashV1 to it.originalName }
        }
        assertEquals(expected, SnapshotInventoryCaptureV1.qBittorrentChoices(rows))
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotInventoryCaptureV1.qBittorrentChoices(rows + rows.first())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotInventoryCaptureV1.qBittorrentChoices(listOf(rows[11], rows[11].copy(name = "Valid")))
        }
        // An omitted unsafe name from a different part did not enter the selection.
        assertEquals(rows[11].hash to "Reviewed", SnapshotInventoryCaptureV1.qBittorrentChoices(
            rows + rows[11].copy(name = "Reviewed")).last())
    }

    @Test fun selectedDefinitionsReachUniversalAddWithoutReadingTheirSameNameNeighbors() = runBlocking {
        val bytes = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("one", listOf(
            TorrentMetainfoBuilder.Entry(listOf("x.bin"), 4) { "data".byteInputStream() }))).torrent
        val hash = TorrentMetainfoReader.preview(bytes).infoHashV1
        val selected = mapOf(hash to "one")
        val other = "e".repeat(40)
        val fresh = SnapshotInventoryCaptureV1.qBittorrent(listOf(row(other, "one"), row(hash, "one")), Instant.EPOCH)
        val restricted = requireNotNull(SnapshotInventoryCaptureV1.selectedQBittorrent(fresh, selected))
        val reads = mutableListOf<String>()
        val result = SnapshotRemoteMetainfoCaptureV1.collect(restricted, readOriginal = { reads.add(it); bytes })
        assertEquals(listOf(hash), reads)
        val verified = SnapshotManifestV1.decode(result.archive)
        assertEquals(setOf(hash), verified.metainfoByHash.keys)
        assertEquals(listOf(hash), verified.manifest.items.map { it.infoHashV1 })
        val draft = SnapshotAddDraft.Definition.prepare(verified, hash, null, false)
        assertArrayEquals(bytes, draft.reviewed.bytes)
        assertNull(draft.reviewed.originalDocument)
        assertNull(SnapshotInventoryCaptureV1.selectedQBittorrent(fresh, emptyMap()))
        assertNull(SnapshotInventoryCaptureV1.selectedQBittorrent(fresh, mapOf(hash to "renamed")))
        assertNull(SnapshotInventoryCaptureV1.selectedQBittorrent(fresh, selected + ("f".repeat(40) to "gone")))
        val collision = fresh.copy(omitted = listOf(SnapshotInventoryCaptureV1.Omitted(hash,
            SnapshotInventoryCaptureV1.OmissionReason.UNSUPPORTED_IDENTITY)))
        assertNull(SnapshotInventoryCaptureV1.selectedQBittorrent(collision, selected))
    }

    @Test fun exactChoicesReachAddAndLossyChoicesLeaveOnlyTheDefinition() = runBlocking {
        val bytes = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Pack", listOf("x", "y", "z").map {
            TorrentMetainfoBuilder.Entry(listOf(it), 4) { "data".byteInputStream() }
        })).torrent
        val hash = TorrentMetainfoReader.preview(bytes).infoHashV1
        val capture = SnapshotInventoryCaptureV1.qBittorrent(listOf(row(hash, "Pack")), Instant.EPOCH)
        val files = listOf("x", "y", "z").mapIndexed { i, name ->
            SnapshotFilePriorities.Observation(SnapshotFilePriorities.File(i, "Pack/$name", 4), listOf(1, 0, 6)[i])
        }
        suspend fun export(rows: List<SnapshotFilePriorities.Observation>) =
            SnapshotManifestV1.decode(SnapshotRemoteMetainfoCaptureV1.collect(capture, { bytes },
                settingsCapture = SnapshotSettingsCapture({ null }) { key ->
                    assertEquals(hash, key)
                    rows
                }).archive)
        val verified = export(files)
        val choices = requireNotNull(SnapshotAddChoices.from(verified, hash, null, bytes))
        val layout = files.map { DeclaredAddFile(it.file.index, it.file.path, it.file.sizeBytes) }
        val match = requireNotNull(choices.match(layout, setOf(ClientFilePriority.HIGH)))
        assertEquals(setOf(1), match.skipped)
        assertEquals(mapOf(2 to ClientFilePriority.HIGH), match.priorities)
        assertNull(choices.match(layout, emptySet()))
        for (invalid in listOf(files.dropLast(1), files.reversed(),
            files.take(2) + files.last().copy(priority = 7),
            files.take(2) + files.last().copy(file = files.last().file.copy(path = "Pack/other")))) {
            val omitted = export(invalid)
            assertArrayEquals(bytes, omitted.metainfoByHash[hash])
            assertNull(omitted.manifest.items.single().settings)
        }
        val item = verified.manifest.items.single()
        val named = SnapshotManifestV1.decode(SnapshotRemoteMetainfoCaptureV1.collect(capture, { bytes },
            settingsCapture = SnapshotSettingsCapture({ key ->
                assertEquals(hash, key)
                "Personal title"
            }) { files }).archive)
        assertEquals(item.settings?.filePriorities, named.manifest.items.single().settings?.filePriorities)
        assertNull(SnapshotAddDraft.Definition.prepare(named, hash, null, false).alias)
        assertEquals("Personal title", SnapshotAddDraft.Definition.prepare(named, hash, null, true).alias)
        val noOriginal = SnapshotRemoteMetainfoCaptureV1.collect(capture, { null },
            settingsCapture = SnapshotSettingsCapture({ fail("Must not request an inventory alias"); null }) { null })
        assertEquals(0, noOriginal.aliasesCaptured)
        for (settings in listOf(SnapshotManifestV1.Settings("   ", item.settings?.filePriorities),
            SnapshotManifestV1.Settings(null, List(3) { SnapshotFilePriorities.Level.LOW }))) {
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotManifestV1.encode(verified.manifest.copy(items = listOf(item.copy(settings = settings))),
                    verified.metainfoByHash)
            }
        }
    }

    @Test fun originalsAreKeptOnlyWhenTheirV1HashAndNameMatch() = runBlocking {
        val good = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("one", listOf(
            TorrentMetainfoBuilder.Entry(listOf("x.bin"), 4) { "data".byteInputStream() }))).torrent
        val v1 = TorrentMetainfoReader.preview(good).infoHashV1
        val other = "e".repeat(40)
        val capture = SnapshotInventoryCaptureV1.qBittorrent(listOf(row(v1, "one"), row(other, "two")), Instant.EPOCH)
        val result = SnapshotRemoteMetainfoCaptureV1.collect(capture, readOriginal = { good })
        assertEquals(1, result.recovered)
        assertEquals(1, result.unavailable)
        val decoded = SnapshotManifestV1.decode(result.archive)
        assertArrayEquals(good, decoded.metainfoByHash[v1])
        assertEquals(SnapshotManifestV1.Recovery.INVENTORY, decoded.manifest.items.single { it.infoHashV1 == other }.recovery)
    }

    /** qBittorrent on 127.0.0.1 with CHUNKS_INTEROP_QBITTORRENT_URL/USER/PASS. Adds and removes only its own fixtures. */
    @Test fun liveQBittorrentSnapshotCarriesVerifiedV1AndHybridOriginals() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        assumeTrue("Requires a disposable qBittorrent", url.isNotEmpty())
        val client = QBittorrentClient(RemoteCredentials(url, System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty(),
            System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()))
        val ops = ClientOperations(client, 40, 500)
        val fixtures = listOf(false).map { hybrid ->
            val bytes = ByteArray(40_000).also(SecureRandom()::nextBytes)
            TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("chunks-snap-" + System.nanoTime().toString(36),
                listOf(TorrentMetainfoBuilder.Entry(listOf("x.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                pieceLength = 16 * 1024, hybrid = hybrid))
        }.map { it.torrent to it.infoHashV1 }
        val v1s = fixtures.map { it.second }
        for ((torrent, _) in fixtures) assertTrue(ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), null, startNow = false))
            is ClientOperationOutcome.Verified)
        try {
            val rows = client.torrents()
            val capture = SnapshotInventoryCaptureV1.qBittorrent(rows, Instant.now())
            val result = SnapshotRemoteMetainfoCaptureV1.collect(capture, readOriginal = { v1 -> client.metainfo(v1) })
            val decoded = SnapshotManifestV1.decode(result.archive)
            // The v1 snapshot format carries only v1 definitions. A hybrid is recorded by its v1 hash, inventory only.
            val plain = decoded.manifest.items.single { it.infoHashV1 == v1s[0] }
            assertEquals(SnapshotManifestV1.Recovery.METAINFO, plain.recovery)
            // qBittorrent re-encodes outer keys on export. The info dictionary, and so the v1 hash, must be unchanged.
            assertEquals(v1s[0], TorrentMetainfoReader.preview(requireNotNull(decoded.metainfoByHash[v1s[0]])).infoHashV1)
            // Hybrid and v2 jobs added outside Chunks (its Add path does not accept them yet).
            val hybrids = rows.mapNotNull { it.reportedBep52?.identity?.v1 }
            // Hybrid and v2 jobs are left out rather than flattened to v1-only records.
            for (v1 in hybrids) assertNull(decoded.manifest.items.singleOrNull { it.infoHashV1 == v1 })
            val pure = rows.count { it.reportedBep52 != null && it.reportedBep52!!.identity.v1 == null }
            assertEquals(rows.count { it.reportedBep52 == null }, capture.inventoriedCount)
            println("PROBE hybrids=${hybrids.size} pureV2=$pure")
            println("PROBE rows=${rows.size} recorded=${capture.inventoriedCount} recovered=${result.recovered} archive=${result.archive.size}")
        } finally {
            for (v1 in v1s) {
                val row = client.torrents().singleOrNull { (it.reportedBep52?.identity?.v1 ?: it.hash) == v1 } ?: continue
                println("PROBE remove ${ops.remove(row.hash, deleteData = true)::class.simpleName}")
            }
        }
    }
}
