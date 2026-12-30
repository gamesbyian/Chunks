package io.github.gamesbyian.chunks.snapshots

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SnapshotRestoreJournalV1Test {
    private val archive = "a".repeat(64)
    private val target = "b".repeat(64)
    private val place = "c".repeat(64)
    private val alternatePlace = "d".repeat(64)
    private val one = "1".repeat(40)
    private val two = "2".repeat(40)

    private class MemoryStore : SnapshotRestoreJournalV1.Store {
        val content = mutableMapOf<String, String>()
        var canCommit = true
        override fun read(key: String): String? = content[key]
        override fun compareAndCommit(
            key: String, expected: String?, value: String
        ): Boolean {
            if (!canCommit || content[key] != expected) return false
            content[key] = value
            return true
        }
    }

    private fun open(store: MemoryStore, names: List<String> = listOf(one, two)) =
        SnapshotRestoreJournalV1.open(store, archive, target, names)

    @Test fun addingOrChangingSettingsCannotUnblockAnUncertainDefinitionAdd() {
        val torrent = ("d4:infod6:lengthi5e4:name8:test.txt12:piece lengthi16384e" +
            "6:pieces20:01234567890123456789ee").toByteArray()
        val hash = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        val item = SnapshotManifestV1.Item(hash, "test.txt", SnapshotManifestV1.Recovery.METAINFO)
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-11-23T00:00:00Z",
            SnapshotManifestV1.Source.LOCAL, listOf(item))
        val originals = mapOf(hash to torrent)
        val v1 = SnapshotManifestV1.encode(manifest, originals)
        val legacyKey = SnapshotArchiveV1.digest(v1)
        val store = MemoryStore()
        val started = SnapshotRestoreJournalV1.open(store, legacyKey, target, listOf(hash))
        started.prepare(hash, place)
        started.beforeAdd(hash, place)
        for (alias in listOf("One", "Two")) {
            val updated = manifest.copy(items = listOf(item.copy(
                settings = SnapshotManifestV1.Settings(alias,
                    listOf(SnapshotFilePriorities.Level.LOW)))))
            val archive = SnapshotManifestV1.encode(updated, originals)
            assertNotEquals(legacyKey, SnapshotArchiveV1.digest(archive))
            val key = SnapshotManifestV1.definitionArchiveFingerprint(SnapshotManifestV1.decode(archive))
            assertEquals(legacyKey, key)
            val recovered = SnapshotRestoreJournalV1.openExisting(store, key, target, listOf(hash))
            assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT, recovered.entries().single().phase)
            reject { recovered.beforeAdd(hash, place) }
        }
        assertEquals(1, store.content.size)
    }

    @Test fun readOnlyRecoveryDoesNotCreateAnAbsentJournal() {
        val store = MemoryStore()
        reject {
            SnapshotRestoreJournalV1.openExisting(store, archive, target, listOf(one))
        }
        assertTrue("A read-only check must not initialize a journal", store.content.isEmpty())
        val started = open(store, listOf(one))
        started.prepare(one, place)
        started.beforeAdd(one, place)
        val recovered = SnapshotRestoreJournalV1.openExisting(
            store, archive, target, listOf(one))
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
            recovered.entries().single().phase)
        reject {
            SnapshotRestoreJournalV1.openExisting(store, archive, target, listOf(two))
        }
    }

    @Test fun journalSurvivesProcessDeathWithoutRetryingUnacknowledgedAdds() {
        val store = MemoryStore()
        var journal = open(store)
        assertEquals(2, journal.entries().size)
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW, journal.entries()[0].phase)
        reject { journal.beforeAdd(one, place) }
        journal.prepare(one, place)
        journal.beforeAdd(one, place)
        journal = open(store)
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT, journal.entries()[0].phase)
        reject { journal.beforeAdd(one, place) }
        journal.reconcileWithStoppedProof(SnapshotTargetInventory.requireValid(emptyList()), emptyList())
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT, open(store).entries()[0].phase)
        reject { journal.explicitlyRetryAfterAbsence(one, emptyList(), true, false) }
        reject { journal.explicitlyRetryAfterAbsence(one, listOf(one), true, true) }
        reject { journal.explicitlyRetryAfterAbsence(one, emptyList(), false, true) }
        journal.explicitlyRetryAfterAbsence(one, emptyList(), true, true)
        assertEquals(SnapshotRestoreJournalV1.Phase.READY, open(store).entries()[0].phase)
        reject { journal.beforeAdd(one, alternatePlace) }
        journal.beforeAdd(one, place)
        journal.acknowledged(one)
        journal.reconcileWithStoppedProof(SnapshotTargetInventory.requireValid(listOf(one)), listOf(one))
        assertEquals(SnapshotRestoreJournalV1.Phase.VERIFIED, open(store).entries()[0].phase)
        reject { journal.beforeAdd(one, place) }
        reject { journal.explicitlyRetryAfterAbsence(one, emptyList(), true, true) }
    }

    @Test fun aFailedDurableCommitNeverAdvancesAnInMemoryState() {
        val store = MemoryStore()
        val journal = open(store, listOf(one))
        journal.prepare(one, place)
        store.canCommit = false
        try {
            journal.beforeAdd(one, place)
            fail("No Add may begin if IN_FLIGHT could not be durably stored")
        } catch (_: IOException) { }
        assertEquals(SnapshotRestoreJournalV1.Phase.READY, journal.entries()[0].phase)
        assertEquals(SnapshotRestoreJournalV1.Phase.READY,
            open(store, listOf(one)).entries()[0].phase)
        store.canCommit = true
        journal.beforeAdd(one, place)
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
            open(store, listOf(one)).entries()[0].phase)
    }

    @Test fun immutableArchiveTargetAndRosterPreventWrongProfileReplay() {
        val store = MemoryStore()
        val journal = open(store)
        journal.prepare(one, place)
        reject { SnapshotRestoreJournalV1.open(store, archive, target, listOf(one)) }
        reject { SnapshotRestoreJournalV1.open(store, archive, target, listOf(one, one)) }
        reject { SnapshotRestoreJournalV1.open(store, archive, target, listOf("a".repeat(64))) }
        reject { SnapshotRestoreJournalV1.open(store, archive, target, List(513) { one }) }
        val differentProfile = SnapshotRestoreJournalV1.open(
            store, archive, "e".repeat(64), listOf(one, two))
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW,
            differentProfile.entries().first().phase)
        val differentArchive = SnapshotRestoreJournalV1.open(
            store, "f".repeat(64), target, listOf(one, two))
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW,
            differentArchive.entries().first().phase)
    }

    @Test fun partialOrCorruptObservationsCannotResolveUncertainWrites() {
        val store = MemoryStore()
        val journal = open(store)
        journal.prepare(one, place)
        journal.beforeAdd(one, place)
        reject { SnapshotTargetInventory.requireValid(listOf("bad")) }
        val letters = "a".repeat(40)
        reject { SnapshotTargetInventory.requireValid(listOf(letters, letters.uppercase())) }
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
            journal.entries()[0].phase)
        journal.reconcileWithStoppedProof(SnapshotTargetInventory.requireValid(listOf(two)), emptyList())
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
            journal.entries()[0].phase)
        // A matching hash from another Add is NOT evidence of a stopped
        // restore to the selected destination. Preserve the uncertain ticket.
        journal.reconcileWithStoppedProof(SnapshotTargetInventory.requireValid(listOf(one.uppercase())), emptyList())
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT, journal.entries()[0].phase)
        reject { journal.reconcileWithStoppedProof(SnapshotTargetInventory.requireValid(listOf(two)), listOf(one)) }
        reject { journal.reconcileWithStoppedProof(SnapshotTargetInventory.requireValid(listOf(one)), listOf("bad")) }
        journal.reconcileWithStoppedProof(SnapshotTargetInventory.requireValid(listOf(one.uppercase())), listOf(one.uppercase()))
        assertEquals(SnapshotRestoreJournalV1.Phase.VERIFIED,
            journal.entries()[0].phase)
    }

    @Test fun stoppedPlaceProofIsSpecificToEachOutstandingJournalEntry() {
        val store = MemoryStore()
        val journal = open(store)
        journal.prepare(one, place)
        journal.prepare(two, alternatePlace)
        journal.beforeAdd(one, place)
        journal.beforeAdd(two, alternatePlace)
        val observed = SnapshotTargetInventory.requireValid(listOf(one, two, "A".repeat(64)))
        reject { journal.reconcileWithStoppedProof(observed, listOf("3".repeat(40))) }
        journal.reconcileWithStoppedProof(observed, listOf(one))
        assertEquals(SnapshotRestoreJournalV1.Phase.VERIFIED, journal.entries()[0].phase)
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT, journal.entries()[1].phase)
        journal.reconcileWithStoppedProof(observed, listOf(two))
        assertEquals(SnapshotRestoreJournalV1.Phase.VERIFIED, journal.entries()[1].phase)
    }

    @Test fun aStaleScreenCannotRollBackAnotherScreensJournal() {
        val store = MemoryStore()
        val oldScreen = open(store)
        val newScreen = open(store)
        newScreen.prepare(one, place)
        reject {
            oldScreen.refuse(two)
        }
        assertEquals(SnapshotRestoreJournalV1.Phase.READY,
            open(store).entries().first().phase)
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW,
            open(store).entries()[1].phase)
    }

    @Test fun persistedTamperingOrUnknownVersionIsRejectedBeforeUse() {
        val store = MemoryStore()
        open(store)
        val key = store.content.keys.single()
        store.content[key] = store.content.getValue(key).replace(
            "chunks-import-journal-v1", "chunks-import-journal-v2")
        reject { open(store) }
        store.content[key] = "not-a-journal"
        reject { open(store) }
    }

    @Test fun all512ReviewedEntriesFitDurableJournalAfterTargetPlaceReview() {
        val store = MemoryStore()
        val names = (0 until 512).map { it.toString(16).padStart(40, '0') }
        val journal = open(store, names)
        for (name in names) journal.prepare(name, place)
        assertEquals(512, open(store, names).entries().count {
            it.phase == SnapshotRestoreJournalV1.Phase.READY
        })
    }

    @Test fun anExplicitRefusalCannotBeResumedAsAnAdd() {
        val store = MemoryStore()
        val journal = open(store)
        journal.refuse(one)
        assertEquals(SnapshotRestoreJournalV1.Phase.REFUSED,
            open(store).entries().first().phase)
        reject { journal.prepare(one, place) }
        reject { journal.beforeAdd(one, place) }
        journal.prepare(two, alternatePlace)
        assertEquals(SnapshotRestoreJournalV1.Phase.READY,
            open(store).entries()[1].phase)
    }

    private fun reject(block: () -> Unit) {
        try {
            block()
            fail("Unsafe transition or input should have been rejected")
        } catch (_: IllegalArgumentException) {
        } catch (_: IllegalStateException) {
        } catch (_: IOException) {
        }
    }
}
