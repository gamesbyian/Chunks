package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class SnapshotVerifiedTorrentDocumentV1Test {
    private val info = ("d6:lengthi5e4:name8:test.txt12:piece lengthi16384e" +
        "6:pieces20:01234567890123456789e").toByteArray()
    private val torrent = ("d4:info" + info.toString(Charsets.UTF_8) + "e").toByteArray()
    private val hash = MessageDigest.getInstance("SHA-1").digest(info)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private val inventoryHash = "b".repeat(40)

    private fun verified() = SnapshotManifestV1.decode(SnapshotManifestV1.encode(
        SnapshotManifestV1.Manifest(
            "chunks-android", "2026-10-27T19:00:00Z",
            SnapshotManifestV1.Source.LOCAL, listOf(
                SnapshotManifestV1.Item(hash, "test.txt",
                    SnapshotManifestV1.Recovery.METAINFO),
                SnapshotManifestV1.Item(inventoryHash, "historical-title-private",
                    SnapshotManifestV1.Recovery.INVENTORY)
            )
        ), mapOf(hash to torrent)
    ))

    @Test fun separatelyPickedTorrentChecksExactV1NameTopicAndSourceWithoutInheritingAuthority() {
        for (kind in listOf(SnapshotManifestV1.Source.ARIA2, SnapshotManifestV1.Source.BIGLYBT,
            SnapshotManifestV1.Source.RTORRENT, SnapshotManifestV1.Source.QBITTORRENT)) {
            fun archive(name: String, topic: String) = SnapshotManifestV1.decode(SnapshotManifestV1.encode(
                SnapshotManifestV1.Manifest("chunks-android", "2026-10-27T19:00:00Z", kind,
                    listOf(SnapshotManifestV1.Item(topic, name, SnapshotManifestV1.Recovery.INVENTORY))), emptyMap()))
            val source = archive("test.txt", hash)
            val item = source.manifest.items.single()
            val bytes = torrent.copyOf()
            val draft = SnapshotAddDraft.Definition.matchInventory(source, bytes, item)
            bytes[0] = 0
            assertArrayEquals(torrent, draft.reviewed.bytes)
            assertNull(draft.reviewed.originalDocument)
            assertNull(draft.reviewed.snapshotChoices)
            assertNull(draft.alias)
            assertTrue(source.metainfoByHash.isEmpty())
            for (bad in listOf(archive("other", hash), archive("test.txt", inventoryHash))) {
                assertThrows(IllegalArgumentException::class.java) {
                    SnapshotAddDraft.Definition.matchInventory(bad, torrent, bad.manifest.items.single())
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotAddDraft.Definition.matchInventory(source, torrent, item.copy())
            }
        }
    }

    @Test fun separateBep52DocumentChecksBothTopicsAndNeverMatchesByV1Alone() {
        for (kind in listOf("v2", "hybrid")) {
            val bytes = requireNotNull(javaClass.getResourceAsStream("/bep52/$kind.torrent")).use { it.readBytes() }
            val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
            val record = SnapshotManifestV1.Bep52Inventory(preview.identity, preview.name)
            fun archive(row: SnapshotManifestV1.Bep52Inventory) = SnapshotManifestV1.decode(SnapshotManifestV1.encode(
                SnapshotManifestV1.Manifest("chunks-android", "2026-10-27T19:00:00Z", SnapshotManifestV1.Source.LOCAL,
                    emptyList(), listOf(row)), emptyMap()))
            val source = archive(record)
            val draft = SnapshotAddDraft.Definition.matchInventory(source, bytes, row = source.manifest.bep52.single())
            assertEquals(preview.identity, draft.reviewed.preview.identity)
            val other = archive(record.copy(identity = io.github.gamesbyian.chunks.model.TorrentIdentity(
                preview.infoHashV1, "e".repeat(64))))
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotAddDraft.Definition.matchInventory(other, bytes, row = other.manifest.bep52.single())
            }
            val item = SnapshotManifestV1.Item(preview.identity.legacyLocator(), preview.name, SnapshotManifestV1.Recovery.INVENTORY)
            val legacy = SnapshotManifestV1.decode(SnapshotManifestV1.encode(source.manifest.copy(
                items = listOf(item), bep52 = emptyList()), emptyMap()))
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotAddDraft.Definition.matchInventory(legacy, bytes, item = legacy.manifest.items.single())
            }
        }
    }

    @Test fun manualAddOnlyPreparesExactIntactDefinitions() {
        val source = verified()
        val (review, bytes) = source.addSource(hash, null)
        assertEquals(hash, review.infoHashV1)
        assertArrayEquals(torrent, bytes)
        assertThrows(IllegalArgumentException::class.java) { source.addSource(inventoryHash, null) }
        source.metainfoByHash.getValue(hash)[0] = 0
        assertThrows(IllegalArgumentException::class.java) { source.addSource(hash, null) }
    }

    @Test fun embeddedBep52DefinitionKeepsWholeBytesAndTheCheckedPreview() {
        for (kind in listOf("v2", "hybrid")) {
            val bytes = requireNotNull(javaClass.getResourceAsStream("/bep52/$kind.torrent")).use { it.readBytes() }
            val expected = TorrentMetainfoReader.reviewLocalFile(bytes)
            val hash = requireNotNull(expected.v2InfoHash)
            val row = SnapshotManifestV1.Bep52Inventory(expected.identity, expected.name, hasDefinition = true)
            val source = SnapshotManifestV1.decode(SnapshotManifestV1.encode(
                SnapshotManifestV1.Manifest("chunks-android", "2026-10-27T19:00:00Z",
                    SnapshotManifestV1.Source.LOCAL, emptyList(), listOf(row)), mapOf(hash to bytes)))
            val (preview, original) = source.addSource(hash, row)
            assertEquals(expected, preview)
            assertArrayEquals(bytes, original)
            original[0] = 0
            assertArrayEquals(bytes, source.originalDefinition(row))
            source.metainfoByHash.getValue(hash)[0] = 0
            reject { source.addSource(hash, row) }
        }
    }

    @Test fun exportsOriginalExactVerifiedBytesWithoutLeakingTitleInFilename() {
        val source = verified()
        val prepared = SnapshotVerifiedTorrentDocumentV1.prepare(source, hash)
        assertArrayEquals(torrent, prepared.bytes)
        assertEquals(hash, prepared.infoHashV1)
        assertEquals("test.txt", prepared.originalName)
        assertEquals("chunks-" + hash.take(12) + ".torrent", prepared.suggestedFilename)
        prepared.bytes[0] = 0
        assertArrayEquals(torrent, source.metainfoByHash.getValue(hash))
    }

    @Test fun authenticatesOriginalWholeDocumentEvenWhenTrackerChangesKeepTheSameInfohash() {
        val source = verified()
        val differentTracker = ("d8:announce17:http://other/test4:info" +
            info.toString(Charsets.UTF_8) + "e").toByteArray()
        assertEquals(hash, TorrentMetainfoReader.preview(differentTracker).infoHashV1)
        assertFalse(torrent.contentEquals(differentTracker))

        val substituted = source.copy(metainfoByHash = mapOf(hash to differentTracker))
        reject { SnapshotVerifiedTorrentDocumentV1.prepare(substituted, hash) }

        val prepared = SnapshotVerifiedTorrentDocumentV1.prepare(source, hash)
        reject { prepared.copy(bytes = differentTracker).copyVerifiedBytes() }
        assertArrayEquals(torrent, prepared.copyVerifiedBytes())
    }

    @Test fun inventoryOnlyAndUnknownOrNoncanonicalIdentifiersAreRefused() {
        val source = verified()
        reject { SnapshotVerifiedTorrentDocumentV1.prepare(source, inventoryHash) }
        reject { SnapshotVerifiedTorrentDocumentV1.prepare(source, "a".repeat(40)) }
        reject { SnapshotVerifiedTorrentDocumentV1.prepare(source, hash.uppercase()) }
    }

    @Test fun evenAHandConstructedUnverifiedWrapperCannotExportWrongTorrent() {
        val source = verified()
        val forged = source.copy(metainfoByHash = mapOf(hash to "bad-torrent".toByteArray()))
        reject { SnapshotVerifiedTorrentDocumentV1.prepare(forged, hash) }
        val empty = source.copy(metainfoByHash = mapOf(hash to ByteArray(0)))
        reject { SnapshotVerifiedTorrentDocumentV1.prepare(empty, hash) }
        val huge = source.copy(metainfoByHash = mapOf(hash to ByteArray(2 * 1024 * 1024 + 1)))
        reject { SnapshotVerifiedTorrentDocumentV1.prepare(huge, hash) }
    }

    private fun reject(action: () -> Unit) {
        try {
            action()
            fail("Unsafe or unrecoverable original torrent was accepted")
        } catch (_: IllegalArgumentException) { }
    }
}
