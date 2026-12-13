package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class SnapshotInventoryCaptureV1Test {
    private val h1 = "a".repeat(40)
    private val h2 = "b".repeat(40)
    private val clock = Instant.parse("2026-10-27T19:00:00Z")

    private fun remote(hash: String, name: String, directory: String = "/home/private/secret") =
        RemoteTransfer(
            hash = hash, name = name, sizeBytes = 100L, completedBytes = 99L,
            started = true, directory = directory)

    @Test fun remoteInventoryExportsOnlyWhatReadOnlyRpcActuallyKnows() {
        val captured = SnapshotInventoryCaptureV1.remote(listOf(
            remote(h1.uppercase(), "Show 😀"),
            remote(h2, "Episode 02")), clock)
        assertEquals(2, captured.sourceCount)
        assertEquals(2, captured.inventoriedCount)
        assertEquals(0, captured.verifiedRestorableCount)
        assertTrue(captured.omitted.isEmpty())
        assertEquals(SnapshotManifestV1.Source.RTORRENT, captured.manifest.source)
        val archive = captured.toArchive()
        val verified = SnapshotManifestV1.decode(archive)
        assertEquals(0, verified.restorableCount)
        assertEquals(2, verified.inventoryOnlyCount)
        assertEquals(setOf(h1, h2), verified.manifest.items.map { it.infoHashV1 }.toSet())
        assertTrue(verified.metainfoByHash.isEmpty())
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("/home/private/secret"))
        assertTrue(verified.manifest.items.all { it.sourceDirectoryHint == null })
    }

    @Test fun historicalServerDirectoriesAreOptInHintsAndNeverRecoveryGuarantees() {
        val inventory = listOf(remote(h1, "Episode", "/seedbox/media"))
        val default = SnapshotInventoryCaptureV1.remote(inventory, clock)
        val opted = SnapshotInventoryCaptureV1.remote(
            inventory, clock, includeHistoricalDirectories = true)
        assertNull(default.manifest.items.single().sourceDirectoryHint)
        val verified = SnapshotManifestV1.decode(opted.toArchive())
        assertEquals("/seedbox/media", verified.manifest.items.single().sourceDirectoryHint)
        assertEquals(SnapshotManifestV1.Recovery.INVENTORY,
            verified.manifest.items.single().recovery)
        assertEquals(0, verified.restorableCount)
    }

    @Test fun avoidsPretendingV2AndUnsafeTransferNamesAreRestorable() {
        val captured = SnapshotInventoryCaptureV1.remote(listOf(
            remote("e".repeat(64), "v2-only"),
            remote(h1, "bad\nname"),
            remote(h2, "Safe Label")
        ), clock)
        assertEquals(3, captured.sourceCount)
        assertEquals(1, captured.inventoriedCount)
        assertEquals(2, captured.omitted.size)
        assertEquals(SnapshotInventoryCaptureV1.OmissionReason.UNSUPPORTED_IDENTITY,
            captured.omitted[0].reason)
        assertEquals(SnapshotInventoryCaptureV1.OmissionReason.UNSAFE_NAME,
            captured.omitted[1].reason)
        assertEquals(1, SnapshotManifestV1.decode(captured.toArchive()).inventoryOnlyCount)
    }

    @Test fun rejectsDuplicateObservedIdentitiesRatherThanPickingArbitraryVersion() {
        try {
            SnapshotInventoryCaptureV1.remote(
                listOf(remote(h1, "old"), remote(h1.uppercase(), "new")), clock)
            fail("Conflicting duplicate remote rows must not be silently collapsed")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun oversizedRemoteInventoriesRequireExplicitSplitAndCannotSilentlyTruncate() {
        try {
            SnapshotInventoryCaptureV1.remote(
                List(513) { remote(h1, "row " + it) }, clock)
            fail("Export must not silently omit transfer 513")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun localStatusOnlyMeansInventoryOnlyEvenIfProgressSaysComplete() {
        val local = LocalTransferStatus(
            infoHash = h1, name = "Local complete", state = LocalTransferState.SEEDING,
            stopped = false, progressPpm = 1_000_000, wantedBytes = 100,
            doneBytes = 100, payloadDownloadedBytes = 100, payloadUploadedBytes = 0,
            peers = 0, savePath = "/internal/files", error = null)
        val captured = SnapshotInventoryCaptureV1.local(listOf(local), clock)
        assertEquals(SnapshotManifestV1.Source.LOCAL, captured.manifest.source)
        assertEquals(0, SnapshotManifestV1.decode(captured.toArchive()).restorableCount)
        assertTrue(captured.toArchive().contentEquals(captured.toArchive()))
    }

    @Test fun unsafeDirectoryHintIsOmittedAndReportedNotEmbedded() {
        val captured = SnapshotInventoryCaptureV1.remote(
            listOf(remote(h1, "Safe", "/path\u0000with-control")), clock,
            includeHistoricalDirectories = true)
        assertEquals(1, captured.omittedDirectoryHints)
        assertNull(SnapshotManifestV1.decode(captured.toArchive()).manifest.items[0].sourceDirectoryHint)
    }

    @Test fun fullLocalIdentitiesRemainSearchableWithoutEnteringRestoreOrRekeyingTheJournal() {
        val original = LocalTransferStatus(h1, "First", LocalTransferState.SEEDING, true, 1_000_000,
            100, 100, 0, 0, 0, savePath = "/secret", error = null)
        val pure = TorrentIdentity(null, h2 + "c".repeat(24))
        val hybrid = TorrentIdentity("d".repeat(40), "e".repeat(64))
        val rows = listOf(original, original.copy(infoHash = h2, verifiedV2Identity = pure),
            original.copy(infoHash = hybrid.legacyLocator(), verifiedV2Identity = hybrid))
        val capture = SnapshotInventoryCaptureV1.local(rows, clock)
        val decoded = SnapshotManifestV1.decode(capture.toArchive())
        assertEquals(3, capture.inventoriedCount)
        assertEquals(3, decoded.inventoryOnlyCount)
        assertEquals(0, decoded.restorableCount)
        assertEquals(h1, decoded.manifest.items.single().infoHashV1)
        val local = rows.map(SnapshotRestorePreviewV1::observe)
        fun compare(observed: List<SnapshotRestorePreviewV1.LocalObservation>) =
            SnapshotRestorePreviewV1.plan(decoded, observed.map { it.locator }, true, observed)
        assertEquals(2, compare(local).bep52Matches)
        assertEquals(1, compare(local).alreadyPresentCount)
        val different = local[1].copy(identity = TorrentIdentity(null, h2 + "f".repeat(24)))
        assertEquals(0, compare(listOf(different)).bep52Matches)
        val collision = compare(listOf(local.first().copy(identity = TorrentIdentity(null, h1 + "0".repeat(24)))))
        assertEquals(1, collision.blockedLocators)
        assertEquals(0, collision.alreadyPresentCount)
        assertEquals(0, collision.candidateCount)
        val unresolved = original.copy(identityUnresolved = true)
        assertEquals(0, SnapshotInventoryCaptureV1.local(listOf(unresolved), clock).inventoriedCount)
        assertEquals(1, compare(listOf(SnapshotRestorePreviewV1.observe(unresolved))).blockedLocators)
        val inventory = decoded.manifest.bep52
        assertEquals(setOf(pure, hybrid), inventory.map { it.identity }.toSet())
        assertTrue(inventory.all { it.sourceDirectoryHint == null })
        val legacy = SnapshotManifestV1.decode(SnapshotInventoryCaptureV1.local(listOf(original), clock).toArchive())
        assertEquals(SnapshotManifestV1.definitionArchiveFingerprint(legacy),
            SnapshotManifestV1.definitionArchiveFingerprint(decoded))
        assertEquals(pure, SnapshotInspectCatalogV1.select(decoded.manifest.items,
            "C".repeat(24), null, 0, inventory).bep52.single().identity)
        val boundary = SnapshotInspectCatalogV1.select(List(19) { decoded.manifest.items.single() },
            "", null, 0, inventory)
        assertEquals(20, boundary.lastIndex)
        assertEquals(1, boundary.bep52.size)
        assertTrue(boundary.hasNext)
        assertEquals(0, SnapshotInspectCatalogV1.select(emptyList(), "",
            SnapshotManifestV1.Recovery.METAINFO, 0, inventory).matchingCount)
    }

    @Test fun schemaThreeRejectsAmbiguousLocatorsDowngradesAndRestoreFields() {
        val id = TorrentIdentity(null, h1 + "b".repeat(24))
        val row = SnapshotManifestV1.Bep52Inventory(id, "Only")
        val base = SnapshotManifestV1.Manifest("chunks-android", clock.toString(),
            SnapshotManifestV1.Source.LOCAL, emptyList(), listOf(row))
        fun refused(block: () -> Unit) {
            try { block(); fail("Accepted ambiguous identity or restore authority") }
            catch (_: IllegalArgumentException) { }
        }
        refused { SnapshotManifestV1.encode(base.copy(items = listOf(SnapshotManifestV1.Item(
            h1, "Other", SnapshotManifestV1.Recovery.INVENTORY))), emptyMap()) }
        val bytes = SnapshotManifestV1.encode(base, emptyMap())
        val json = SnapshotArchiveV1.decode(bytes).manifestJson.decodeToString()
        for (bad in listOf(json.replace("\"schemaVersion\":3", "\"schemaVersion\":1"),
            json.replace(id.encode(), "1:$h1:"), json.replace(id.encode(), "1::$h1"),
            json.replace("\"identity\"", "\"recovery\":\"complete-metainfo\",\"identity\""))) {
            refused { SnapshotManifestV1.decode(SnapshotArchiveV1.encode(bad.toByteArray(), emptyMap())) }
        }
    }
}
