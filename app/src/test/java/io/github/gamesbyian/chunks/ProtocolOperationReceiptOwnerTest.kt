package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner.Reconciliation
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ProtocolOperationReceiptOwnerTest {
    private val key = ProtocolOperationReceiptOwner.Key("profile-a", "ab".repeat(20))
    private val sameHashOther = key.copy(profileId = "profile-b")
    private val phase = ProtocolOperationReceiptOwner.Phase.UNKNOWN

    @Test fun cancellationBeforeAdapterEntryReleasesButAfterEntryRetainsUnknown() {
        val owner = ProtocolOperationReceiptOwner()
        val preflight = requireNotNull(owner.begin(key, "generation-1", ProtocolOperationKind.START))
        owner.cancel(preflight)
        assertNull(owner.receipt(key))
        val dispatched = requireNotNull(owner.begin(key, "generation-1", ProtocolOperationKind.START))
        assertTrue(owner.possibleWrite(dispatched))
        assertFalse(owner.possibleWrite(dispatched))
        owner.cancel(dispatched)
        assertEquals(phase, owner.receipt(key)?.phase)
        assertNull(owner.begin(key, "generation-2", ProtocolOperationKind.STOP))
        // An unrelated account's identical hash is independent.
        assertNotNull(owner.begin(sameHashOther, "generation-2", ProtocolOperationKind.STOP))
        assertEquals(Reconciliation.RELEASED, owner.reconcile(dispatched, present = true))
        assertEquals(ProtocolOperationReceiptOwner.Phase.RECONCILED_PRESENT, owner.receipt(key)?.phase)
        val next = requireNotNull(owner.begin(key, "generation-2", ProtocolOperationKind.STOP))
        assertEquals(Reconciliation.NOT_CHECKABLE, owner.reconcile(dispatched, present = false))
        owner.complete(dispatched, ClientOperationOutcome.Verified(key.hash, null))
        assertSame(next, owner.receipt(key)?.ticket)
    }

    @Test fun anotherQueueMoveRequiresReconciliationOnTheSameProfile() {
        val owner = ProtocolOperationReceiptOwner()
        val first = requireNotNull(owner.begin(key, "g1", ProtocolOperationKind.QUEUE_ORDER))
        val differentHash = key.copy(hash = "12".repeat(20))
        assertNull(owner.begin(differentHash, "g1", ProtocolOperationKind.QUEUE_ORDER))
        assertNotNull(owner.begin(sameHashOther, "g1", ProtocolOperationKind.QUEUE_ORDER))
        assertTrue(owner.possibleWrite(first))
        owner.cancel(first)
        assertNull(owner.begin(differentHash, "g2", ProtocolOperationKind.QUEUE_ORDER))
        assertEquals(Reconciliation.RELEASED, owner.reconcile(first, present = true))
        assertNotNull(owner.begin(differentHash, "g2", ProtocolOperationKind.QUEUE_ORDER))
    }

    @Test fun unverifiedPayloadDeletionRetainsReceiptWithoutStoringServerResponse() {
        val owner = ProtocolOperationReceiptOwner()
        val ticket = requireNotNull(owner.begin(key, "generation-1", ProtocolOperationKind.REMOVE_DATA))
        assertTrue(owner.possibleWrite(ticket))
        owner.complete(ticket, ClientOperationOutcome.Pending(key.hash, null, "/private/path?secret=x",
            registrationAbsent = true))
        val receipt = requireNotNull(owner.receipt(key))
        assertEquals(ProtocolOperationReceiptOwner.Phase.REGISTRATION_ABSENT, receipt.phase)
        assertTrue(receipt.blocksWrites)
        assertFalse(receipt.description().contains("secret"))
        assertEquals(Reconciliation.RELEASED, owner.reconcile(ticket, present = false))
        assertTrue(requireNotNull(owner.receipt(key)).description().contains("not independently verified"))
    }

    @Test fun policyAndExplicitCommandExcludeEachOtherOnlyForTheSameJob() {
        val owner = ProtocolOperationReceiptOwner()
        val policy = requireNotNull(owner.reservePolicy(key.profileId, key.hash.uppercase(), ProtocolOperationKind.FINISH_IN_ORDER))
        assertNull(owner.begin(key, "g1", ProtocolOperationKind.STOP))
        assertNull(owner.reservePolicy(key.profileId, key.hash, ProtocolOperationKind.SMART_SEEDING))
        assertNotNull(owner.begin(sameHashOther, "g1", ProtocolOperationKind.STOP))
        policy.close()

        val command = requireNotNull(owner.begin(key, "g1", ProtocolOperationKind.STOP))
        assertTrue(owner.possibleWrite(command))
        owner.cancel(command)
        assertNull(owner.reservePolicy(key.profileId, key.hash, ProtocolOperationKind.FINISH_IN_ORDER))
        policy.close()
        assertEquals(phase, owner.receipt(key)?.phase)
        assertEquals(Reconciliation.RELEASED, owner.reconcile(command, present = true))
        owner.reservePolicy(key.profileId, key.hash, ProtocolOperationKind.FINISH_IN_ORDER)?.use {
            assertNull(owner.begin(key, "g2", ProtocolOperationKind.FILE_PRIORITIES))
        } ?: fail("Read-only reconciliation should release the command block")
        assertNotNull(owner.begin(key, "g2", ProtocolOperationKind.FILE_PRIORITIES))
    }

    @Test fun sameHashOnAnotherProfileIsCheckedAndReleasedSeparately() {
        val owner = ProtocolOperationReceiptOwner()
        fun unknown(k: ProtocolOperationReceiptOwner.Key): ProtocolOperationReceiptOwner.Ticket {
            val t = requireNotNull(owner.begin(k, "g1", ProtocolOperationKind.REMOVE))
            assertTrue(owner.possibleWrite(t))
            owner.cancel(t)
            return t
        }
        val onA = unknown(key)
        val onB = unknown(sameHashOther)
        assertEquals(listOf(key), owner.checkable(key.profileId).map { it.ticket.key })
        assertEquals(listOf(sameHashOther), owner.checkable(sameHashOther.profileId).map { it.ticket.key })
        // Reconciling the other profile's same hash never settles this profile's receipt.
        assertEquals(Reconciliation.RELEASED, owner.reconcile(onB, present = false))
        assertEquals(phase, owner.receipt(key)?.phase)
        assertEquals(listOf(key), owner.checkable(key.profileId).map { it.ticket.key })
        assertEquals("a ticket only reconciles its own key", Reconciliation.NOT_CHECKABLE, owner.reconcile(onB, present = false))
        assertEquals(Reconciliation.RELEASED, owner.reconcile(onA, present = true))
        assertTrue(owner.checkable(key.profileId).isEmpty())
    }

    @Test fun capacityNeverSilentlyEvictsUnresolvedReceipts() {
        val owner = ProtocolOperationReceiptOwner(capacity = 1)
        val ticket = requireNotNull(owner.begin(key, "generation-1", ProtocolOperationKind.START))
        owner.possibleWrite(ticket)
        owner.cancel(ticket)
        assertNull(owner.begin(sameHashOther, "generation-2", ProtocolOperationKind.STOP))
        assertEquals(Reconciliation.RELEASED, owner.reconcile(ticket, present = false))
        assertNotNull(owner.begin(sameHashOther, "generation-2", ProtocolOperationKind.STOP))
        assertNull(owner.receipt(key))
    }

    @Test fun aDepartingDetailsRouteCanRevokePreflightButCannotSettleAnActiveWrite() {
        val owner = ProtocolOperationReceiptOwner()
        val preflight = requireNotNull(owner.begin(key, "g1", ProtocolOperationKind.REMOVE))
        owner.abandonPreflight(preflight)
        assertFalse(owner.possibleWrite(preflight))

        val active = requireNotNull(owner.begin(key, "g1", ProtocolOperationKind.REMOVE))
        assertTrue(owner.possibleWrite(active))
        owner.abandonPreflight(active)
        assertNull(owner.begin(key, "g2", ProtocolOperationKind.REMOVE))
        assertEquals(Reconciliation.NOT_CHECKABLE, owner.reconcile(active, present = false))
        assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE, owner.receipt(key)?.phase)

        owner.cancel(active)
        assertEquals(phase, owner.receipt(key)?.phase)
        assertEquals(Reconciliation.RELEASED, owner.reconcile(active, present = false))
    }

    private class MemoryJournal(var stored: List<ProtocolOperationReceiptOwner.Persisted> = emptyList(),
                                var failSaves: Boolean = false,
                                var failLoads: Boolean = false) : ProtocolOperationReceiptOwner.Journal {
        override fun load(): List<ProtocolOperationReceiptOwner.Persisted> {
            if (failLoads) throw IOException("Journal unreadable")
            return stored
        }
        var saves = 0
        override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>): Boolean {
            saves++
            if (failSaves) return false
            stored = entries
            return true
        }
    }

    @Test fun possibleWriteSurvivesProcessDeathAsUnknownAndBlocksWrites() {
        val journal = MemoryJournal()
        val first = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val ticket = requireNotNull(first.begin(key, "generation-1", ProtocolOperationKind.REMOVE_DATA))
        assertTrue(first.possibleWrite(ticket))
        assertEquals(listOf("POSSIBLE_WRITE"), journal.stored.map { it.phase })
        assertFalse(journal.stored.toString().contains("generation"))

        // New process: nothing in RAM, only the journal.
        val second = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val restored = requireNotNull(second.receipt(key))
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, restored.phase)
        assertEquals(ProtocolOperationKind.REMOVE_DATA, restored.ticket.kind)
        assertNull(second.begin(key, "generation-2", ProtocolOperationKind.REMOVE))
        assertEquals(listOf("POSSIBLE_WRITE"), journal.stored.map { it.phase })
        // A same-hash receipt of another profile is independent.
        assertNotNull(second.begin(sameHashOther, "generation-2", ProtocolOperationKind.START))

        // Only an explicit exact read releases it, and the release is durable.
        assertEquals(Reconciliation.RELEASED, second.reconcile(restored.ticket, present = false))
        assertEquals(emptyList<ProtocolOperationReceiptOwner.Persisted>(), journal.stored)
        assertNotNull(second.begin(key, "generation-2", ProtocolOperationKind.REMOVE))
    }

    @Test fun writeIsRefusedWhenTheJournalCannotBeSaved() {
        val owner = ProtocolOperationReceiptOwner().also { it.attach(MemoryJournal(failSaves = true)) }
        val ticket = requireNotNull(owner.begin(key, "generation-1", ProtocolOperationKind.REMOVE_DATA))
        assertFalse(owner.possibleWrite(ticket))
        assertEquals(ProtocolOperationReceiptOwner.Phase.PREFLIGHT, owner.receipt(key)?.phase)
    }

    @Test fun coldUnreadableJournalCannotBeOverwrittenBeforeItsOriginalReceiptsAreRestored() {
        val uncertain = ProtocolOperationReceiptOwner.Persisted(key.profileId, key.hash, "REMOVE", "POSSIBLE_WRITE")
        val journal = MemoryJournal(listOf(uncertain), failLoads = true)
        val owner = ProtocolOperationReceiptOwner(requireJournal = true)
        assertNull(owner.begin(key, "g1", ProtocolOperationKind.START))
        owner.attach(journal)
        assertTrue(owner.journalNeedsRead)
        assertFalse(owner.retryJournalRead())
        assertNull(owner.begin(key, "g2", ProtocolOperationKind.REMOVE))
        assertNull(owner.reservePolicy(sameHashOther.profileId, key.hash, ProtocolOperationKind.SMART_SEEDING))
        assertEquals(listOf(uncertain), journal.stored)
        assertEquals(0, journal.saves)

        journal.failLoads = false
        assertTrue(owner.retryJournalRead())
        assertFalse(owner.journalNeedsRead)
        assertEquals(phase, owner.receipt(key)?.phase)
        assertNull(owner.begin(key, "g2", ProtocolOperationKind.REMOVE))
        assertNotNull(owner.begin(sameHashOther, "g2", ProtocolOperationKind.REMOVE))
        assertEquals(0, journal.saves)
    }

    @Test fun malformedDuplicateAndOverflowRecordsNeverBecomePartialHistory() {
        val valid = ProtocolOperationReceiptOwner.Persisted(key.profileId, key.hash, "REMOVE", "UNKNOWN")
        val invalid = listOf(valid.copy(hash = "not-a-hash"), valid.copy(kind = "NOPE"),
            valid.copy(phase = "RECONCILED_ABSENT"), valid)
        invalid.forEach { bad ->
            val journal = MemoryJournal(listOf(valid, bad))
            val owner = ProtocolOperationReceiptOwner().also { it.attach(journal) }
            assertTrue(owner.journalNeedsRead)
            assertNull(owner.receipt(key))
            assertNull(owner.begin(key, "g", ProtocolOperationKind.STOP))
            assertEquals(0, journal.saves)
            assertEquals(listOf(valid, bad), journal.stored)
        }
        val overflow = MemoryJournal(listOf(valid, valid.copy(profileId = sameHashOther.profileId)))
        assertTrue(ProtocolOperationReceiptOwner(capacity = 1).also { it.attach(overflow) }.journalNeedsRead)
        assertEquals(0, overflow.saves)
    }

    @Test fun failedSettlementKeepsTheFenceUntilAReadOnlyCheckCanSave() {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val ticket = requireNotNull(owner.begin(key, "g", ProtocolOperationKind.STOP))
        assertTrue(owner.possibleWrite(ticket))
        journal.failSaves = true
        assertFalse(owner.complete(ticket, ClientOperationOutcome.Verified(key.hash, null)))
        assertEquals(phase, owner.receipt(key)?.phase)
        assertEquals(Reconciliation.SAVE_FAILED, owner.reconcile(ticket, present = true))
        assertNull(owner.begin(key, "g2", ProtocolOperationKind.STOP))
        assertEquals(listOf("POSSIBLE_WRITE"), journal.stored.map { it.phase })
        val cold = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        assertEquals(phase, cold.receipt(key)?.phase)
        assertNull(cold.begin(key, "g2", ProtocolOperationKind.STOP))
        journal.failSaves = false
        assertEquals(Reconciliation.RELEASED, owner.reconcile(ticket, present = true))
        assertEquals(emptyList<ProtocolOperationReceiptOwner.Persisted>(), journal.stored)
        assertNotNull(ProtocolOperationReceiptOwner().also { it.attach(journal) }
            .begin(key, "g3", ProtocolOperationKind.START))
    }

    @Test fun transientLeasesAndPreflightDoNotTouchTheJournal() {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val baseline = journal.saves
        repeat(5) {
            owner.reservePolicy("profile-a", key.hash, ProtocolOperationKind.SMART_SEEDING)?.close()
            owner.begin(key, "g", ProtocolOperationKind.START)?.let(owner::cancel)
        }
        assertEquals(baseline, journal.saves)
    }
}
