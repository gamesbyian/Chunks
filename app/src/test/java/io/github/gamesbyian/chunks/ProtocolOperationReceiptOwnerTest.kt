package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class ProtocolOperationReceiptOwnerTest {
    @Test fun remoteOperationsRestoreUnderFullIdentityAndFencesBothTopicsOnOnlyOneAccount() {
        val profile = "cd".repeat(32)
        val v2 = "ef".repeat(32)
        for (kind in listOf(ProtocolOperationKind.QBITTORRENT_RECOVERY, ProtocolOperationKind.QBITTORRENT_METADATA_STOP, ProtocolOperationKind.QBITTORRENT_START, ProtocolOperationKind.QBITTORRENT_STOP,
            ProtocolOperationKind.QBITTORRENT_PRIORITY, ProtocolOperationKind.QBITTORRENT_CAP,
            ProtocolOperationKind.QBITTORRENT_DOWNLOAD_CAP, ProtocolOperationKind.QBITTORRENT_RENAME, ProtocolOperationKind.QBITTORRENT_MOVE,
            ProtocolOperationKind.QBITTORRENT_PIECE_ORDER))
        for (hash in listOf(v2, "1:${key.hash}:$v2")) {
            val exact = key.copy(profileId = profile, hash = hash)
            val journal = MemoryJournal()
            val before = ProtocolOperationReceiptOwner().also { it.attach(journal) }
            assertThrows(IllegalArgumentException::class.java) { before.begin(exact, "token", ProtocolOperationKind.STOP) }
            assertThrows(IllegalArgumentException::class.java) { before.begin(exact.copy(hash = v2.take(40)), "token", kind) }
            val ticket = requireNotNull(before.begin(exact, "token", kind))
            assertTrue(before.possibleWrite(ticket))
            val after = ProtocolOperationReceiptOwner().also { it.attach(journal) }
            val pending = requireNotNull(after.receipt(exact))
            assertEquals(kind, pending.ticket.kind)
            assertTrue(pending.canReconcile)
            assertNull(after.begin(exact, "new", kind))
            assertFalse(after.blocksWrite(exact.copy(profileId = "ab".repeat(32))))
            assertTrue(after.blocksWrite(exact.copy(hash = v2.take(40))))
            if (hash != v2) assertNull(after.reservePolicy(profile, key.hash, ProtocolOperationKind.SMART_SEEDING))
            assertTrue(after.reconcile(pending.ticket, true))
            assertTrue(journal.stored.isEmpty())
            assertFalse(after.blocksWrite(exact.copy(hash = v2.take(40))))
        }
    }

    @Test fun stopAndReturnSurviveDeathUnderOnlyTheirLocalFullKeys() {
        val legacy = key.copy(profileId = "local")
        val second = legacy.hash + "be".repeat(12)
        for (id in listOf(second, "1:${legacy.hash}:$second")) {
            val exact = legacy.copy(hash = id)
            for (kind in listOf(ProtocolOperationKind.STOP, ProtocolOperationKind.RETURN_TO_QUEUE, ProtocolOperationKind.REMOVE)) {
                val journal = MemoryJournal()
                val first = ProtocolOperationReceiptOwner().apply { attach(journal) }
                assertThrows(IllegalArgumentException::class.java) {
                    first.begin(exact.copy(profileId = "remote"), "token", kind)
                }
                assertTrue(first.possibleWrite(requireNotNull(first.begin(exact, "token", kind))))
                val restored = ProtocolOperationReceiptOwner().apply { attach(journal) }
                assertNull(restored.receipt(legacy))
                assertTrue(restored.blocksWrite(legacy))
                val unknown = requireNotNull(restored.receipt(exact))
                assertEquals(kind, unknown.ticket.kind)
                assertTrue(unknown.canReconcile)
                assertTrue(restored.reconcile(unknown.ticket, present = kind != ProtocolOperationKind.REMOVE))
                assertFalse(restored.blocksWrite(legacy))
                assertTrue(journal.stored.isEmpty())
            }
        }
    }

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
        assertTrue(owner.reconcile(dispatched, present = true))
        assertEquals(ProtocolOperationReceiptOwner.Phase.RECONCILED_PRESENT, owner.receipt(key)?.phase)
        val next = requireNotNull(owner.begin(key, "generation-2", ProtocolOperationKind.STOP))
        assertFalse(owner.reconcile(dispatched, present = false))
        owner.complete(dispatched, ClientOperationOutcome.Verified(key.hash, null))
        assertSame(next, owner.receipt(key)?.ticket)
    }

    @Test fun writeContextRequiresTheLiveOwnerAndDurableReceiptAtAdmission() = runBlocking {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val ticket = requireNotNull(owner.begin(key, "current", ProtocolOperationKind.START))
        var live = true
        var writes = 0
        withContext(owner.writeContext(ticket, { live }) {
            assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE.name, journal.stored.single().phase)
            writes++
        }) {
            val boundary = requireNotNull(currentCoroutineContext()[ClientOperationWriteBoundary])
            live = false
            assertTrue(runCatching { RemoteWriteOwnerFence.check() }.exceptionOrNull() is RemoteWriteOwnerFence.OwnerChanged)
            assertThrows(ClientRefusedException::class.java, boundary::beforeWrite)
            assertEquals(ProtocolOperationReceiptOwner.Phase.PREFLIGHT, owner.receipt(key)?.phase)
            live = true
            journal.failSaves = true
            assertThrows(ClientRefusedException::class.java, boundary::beforeWrite)
            assertEquals(0, writes)
            assertEquals(ProtocolOperationReceiptOwner.Phase.PREFLIGHT, owner.receipt(key)?.phase)
            journal.failSaves = false
            boundary.beforeWrite()
            assertEquals(1, writes)
            assertThrows(ClientRefusedException::class.java, boundary::beforeWrite)
            assertEquals(1, writes)
        }
        owner.cancel(ticket)
        assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
    }

    @Test fun aWriteSequenceKeepsOneReceiptAndRefusesAnyWriteAfterRetirement() = runBlocking {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val ticket = requireNotNull(owner.begin(key, "current", ProtocolOperationKind.COPY_TARGET))
        var live = true
        val sequence = owner.writeSequence(ticket, { live }, "Review expired")
        withContext(sequence.context) {
            val boundary = requireNotNull(currentCoroutineContext()[ClientOperationWriteBoundary])
            sequence.beforeWrite()
            boundary.beforeWrite()
            assertEquals(1, journal.stored.size)
            assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE.name, journal.stored.single().phase)
            live = false
            assertThrows(ClientRefusedException::class.java, sequence.beforeWrite)
            live = true
            owner.cancel(ticket)
            assertThrows(ClientRefusedException::class.java, boundary::beforeWrite)
            assertEquals(ProtocolOperationReceiptOwner.Phase.UNKNOWN, owner.receipt(key)?.phase)
        }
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
        assertTrue(owner.reconcile(first, present = true))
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
        assertTrue(owner.reconcile(ticket, present = false))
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
        assertTrue(owner.reconcile(command, present = true))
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
        assertTrue(owner.reconcile(onB, present = false))
        assertEquals(phase, owner.receipt(key)?.phase)
        assertEquals(listOf(key), owner.checkable(key.profileId).map { it.ticket.key })
        assertFalse("a ticket only reconciles its own key", owner.reconcile(onB, present = false))
        assertTrue(owner.reconcile(onA, present = true))
        assertTrue(owner.checkable(key.profileId).isEmpty())
    }

    @Test fun capacityNeverSilentlyEvictsUnresolvedReceipts() {
        val owner = ProtocolOperationReceiptOwner(capacity = 1)
        val ticket = requireNotNull(owner.begin(key, "generation-1", ProtocolOperationKind.START))
        owner.possibleWrite(ticket)
        owner.cancel(ticket)
        assertNull(owner.begin(sameHashOther, "generation-2", ProtocolOperationKind.STOP))
        assertTrue(owner.reconcile(ticket, present = false))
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
        assertFalse(owner.reconcile(active, present = false))
        assertEquals(ProtocolOperationReceiptOwner.Phase.POSSIBLE_WRITE, owner.receipt(key)?.phase)

        owner.cancel(active)
        assertEquals(phase, owner.receipt(key)?.phase)
        assertTrue(owner.reconcile(active, present = false))
    }

    private class MemoryJournal(var stored: List<ProtocolOperationReceiptOwner.Persisted> = emptyList(),
                                var failSaves: Boolean = false) : ProtocolOperationReceiptOwner.Journal {
        override fun load() = stored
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
        assertEquals(listOf("UNKNOWN"), journal.stored.map { it.phase })
        // A same-hash receipt of another profile is independent.
        assertNotNull(second.begin(sameHashOther, "generation-2", ProtocolOperationKind.START))

        // Only an explicit exact read releases it, and the release is durable.
        assertTrue(second.reconcile(restored.ticket, present = false))
        assertEquals(emptyList<ProtocolOperationReceiptOwner.Persisted>(), journal.stored)
        assertNotNull(second.begin(key, "generation-2", ProtocolOperationKind.REMOVE))
    }

    @Test fun fullLocalStartRestoresOnlyUnderItsCompleteIdentityAndBlocksLegacyWrites() {
        val legacy = key.copy(profileId = "local")
        val v2 = "cd".repeat(32)
        val pair = legacy.copy(hash = "1:${legacy.hash}:$v2")
        val other = legacy.copy(hash = "1:${legacy.hash}:${"ef".repeat(32)}")
        val journal = MemoryJournal()
        val first = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val ticket = requireNotNull(first.begin(pair, "token", ProtocolOperationKind.START))
        assertTrue(first.possibleWrite(ticket))
        val restored = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        for (alias in listOf(legacy, other, legacy.copy(hash = v2), legacy.copy(hash = v2.take(40)),
            legacy.copy(hash = "1:${"aa".repeat(20)}:${v2.take(40)}${"12".repeat(12)}"))) {
            assertNull(restored.receipt(alias))
            assertNull(restored.begin(alias, "new", ProtocolOperationKind.START))
        }
        assertNull(restored.reservePolicy("local", legacy.hash, ProtocolOperationKind.SMART_SEEDING))
        assertNotNull(restored.begin(key, "remote", ProtocolOperationKind.START))
        val pending = requireNotNull(restored.receipt(pair))
        assertEquals(phase, pending.phase)
        assertTrue(restored.reconcile(pending.ticket, true))
        assertNotNull(restored.begin(legacy, "new", ProtocolOperationKind.STOP))
        assertNull(restored.begin(pair, "new", ProtocolOperationKind.START))
    }

    @Test fun hybridQueueDeletePersistsBothTopicsAndRefusesRemoteOrAliasOwnership() {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val pair = key.copy(profileId = "local", hash = "1:${key.hash}:${"bc".repeat(32)}")
        assertThrows(IllegalArgumentException::class.java) {
            owner.begin(pair.copy(profileId = "de".repeat(32)), "token", ProtocolOperationKind.REMOVE_DATA)
        }
        val ticket = requireNotNull(owner.begin(pair, "token", ProtocolOperationKind.REMOVE_DATA))
        assertTrue(owner.possibleWrite(ticket))
        val cold = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        assertNull(cold.begin(pair.copy(hash = key.hash), "other", ProtocolOperationKind.REMOVE_DATA))
        val saved = cold.checkable("local").single()
        assertEquals(pair, saved.ticket.key)
        assertTrue(saved.ticket.kind.localQueueReadback)
        assertTrue(cold.reconcile(saved.ticket, false))
        assertTrue(requireNotNull(cold.receipt(pair)).description().contains("still not independently verified"))
    }

    @Test fun pureV2StartBlocksItsLocatorButNeverPromotesItOrExtendsRemotePermission() {
        val owner = ProtocolOperationReceiptOwner()
        val full = key.copy(profileId = "local", hash = key.hash + "ac".repeat(12))
        assertThrows(IllegalArgumentException::class.java) {
            owner.begin(full.copy(profileId = "remote"), "token", ProtocolOperationKind.START)
        }
        assertThrows(IllegalArgumentException::class.java) {
            owner.begin(full, "token", ProtocolOperationKind.REMOVE_DATA)
        }
        val ticket = requireNotNull(owner.begin(full, "token", ProtocolOperationKind.START))
        assertTrue(owner.possibleWrite(ticket))
        owner.complete(ticket, ClientOperationOutcome.Verified(key.hash, null))
        assertEquals(phase, owner.receipt(full)?.phase)
        assertNull(owner.begin(full.copy(hash = key.hash), "new", ProtocolOperationKind.START))
    }

    @Test fun reviewedPureV2QueueDeletionKeepsTheWholeReceiptWithoutWideningGenericAdmission() {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().apply { attach(journal) }
        val identity = io.github.gamesbyian.chunks.model.TorrentIdentity(null, key.hash + "ac".repeat(12))
        val full = key.copy(profileId = "local", hash = identity.storedIdentity())
        val scope = io.github.gamesbyian.chunks.engine.LocalQueueDeletion.Scope(
            listOf(io.github.gamesbyian.chunks.engine.LocalQueueDeletion.Entry("/fixture", 1, Any())), 1, identity, "token")
        assertThrows(IllegalArgumentException::class.java) {
            owner.begin(full, "token", ProtocolOperationKind.FULL_REMOVE_DATA)
        }
        assertNull(owner.beginReviewedLocalQueueDelete(full.copy(hash = key.hash), "token", scope))
        assertNull(owner.beginReviewedLocalQueueDelete(full, "other", scope))
        assertNull(owner.beginReviewedLocalQueueDelete(full, "token", scope.copy(files = emptyList())))
        assertNull(owner.beginReviewedLocalQueueDelete(full, "token", scope.copy(owner = identity.copy(v2 = "ef".repeat(32)))))
        val ticket = requireNotNull(owner.beginReviewedLocalQueueDelete(full, "token", scope))
        journal.failSaves = true
        assertFalse(owner.possibleWrite(ticket))
        assertTrue(journal.stored.isEmpty())
        journal.failSaves = false
        assertTrue(owner.possibleWrite(ticket))
        owner.cancel(ticket)
        val cold = ProtocolOperationReceiptOwner().apply { attach(journal) }
        val retained = cold.checkable("local").single()
        assertEquals(full, retained.ticket.key)
        assertEquals(ProtocolOperationKind.FULL_REMOVE_DATA, retained.ticket.kind)
        assertTrue(retained.ticket.kind.checkedInLocalDetails)
        assertNull(cold.begin(full.copy(hash = key.hash), "other", ProtocolOperationKind.REMOVE_DATA))
        assertTrue(cold.reconcile(retained.ticket, false))
        assertTrue(requireNotNull(cold.receipt(full)).description().contains("still not independently verified"))
    }

    @Test fun failedCheckKeepsEveryUnresolvedPhaseAndItsExactTicketUntilDurableRelease() {
        for (pending in listOf(null, false, true)) {
            val journal = MemoryJournal()
            val owner = ProtocolOperationReceiptOwner(capacity = 2).apply { attach(journal) }
            val ticket = requireNotNull(owner.begin(key, "first", ProtocolOperationKind.REMOVE_DATA))
            assertTrue(owner.possibleWrite(ticket))
            if (pending == null) owner.cancel(ticket)
            else owner.complete(ticket, ClientOperationOutcome.Pending(key.hash, null, "private", registrationAbsent = pending))
            val other = requireNotNull(owner.begin(sameHashOther, "other", ProtocolOperationKind.STOP))
            assertTrue(owner.possibleWrite(other))
            owner.cancel(other)
            val original = requireNotNull(owner.receipt(key))
            val before = journal.stored
            journal.failSaves = true
            assertFalse(owner.reconcile(ticket, present = false))
            assertSame(original, owner.receipt(key))
            assertEquals(before, journal.stored)
            assertNull(owner.begin(key, "next", ProtocolOperationKind.START))
            assertNull(owner.reservePolicy(key.profileId, key.hash, ProtocolOperationKind.SMART_SEEDING))
            assertNull(owner.begin(key.copy(hash = "ee".repeat(20)), "next", ProtocolOperationKind.STOP))
            journal.failSaves = false
            assertTrue(owner.reconcile(ticket, present = true))
            assertEquals(before.filter { it.profileId == sameHashOther.profileId }, journal.stored)
            val restored = ProtocolOperationReceiptOwner().apply { attach(journal) }
            assertFalse(restored.blocksWrite(key))
            assertTrue(restored.blocksWrite(sameHashOther))
            val newer = requireNotNull(owner.begin(key, "next", ProtocolOperationKind.STOP))
            assertFalse(owner.reconcile(ticket, present = true))
            assertSame(newer, owner.receipt(key)?.ticket)
        }
    }

    @Test fun failureAfterChangingBackingBytesInvalidatesTheCachedSetAndBlocksQueueMoves() {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().apply {
            attach(object : ProtocolOperationReceiptOwner.Journal by journal {
                override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>): Boolean {
                    val removing = journal.stored.isNotEmpty() && entries.isEmpty()
                    journal.save(entries)
                    if (removing) throw java.io.IOException("partial commit")
                    return true
                }
            })
        }
        val ticket = requireNotNull(owner.begin(key, "first", ProtocolOperationKind.QUEUE_ORDER))
        assertTrue(owner.possibleWrite(ticket))
        owner.cancel(ticket)
        val unresolved = journal.stored
        assertEquals(ProtocolReceiptCheck.SAVE_FAILED, owner.reconcileAfterRead(ticket, true))
        assertTrue(journal.stored.isEmpty())
        assertNull(owner.begin(key.copy(hash = "ee".repeat(20)), "new", ProtocolOperationKind.QUEUE_ORDER))
        // A later save of the previous set must reach the store even though its value is unchanged.
        owner.cancel(ticket)
        assertEquals(unresolved, journal.stored)
        assertTrue(ProtocolOperationReceiptOwner().apply { attach(journal) }.blocksWrite(key))
    }

    @Test fun settledDispatchWithFailedJournalRemovalStillRequiresAnExplicitRead() {
        for (outcome in listOf(ClientOperationOutcome.Verified(key.hash, null),
            ClientOperationOutcome.Refused(key.hash, "private"))) {
            val journal = MemoryJournal()
            val owner = ProtocolOperationReceiptOwner().apply { attach(journal) }
            val ticket = requireNotNull(owner.begin(key, "first", ProtocolOperationKind.STOP))
            assertTrue(owner.possibleWrite(ticket))
            journal.failSaves = true
            owner.complete(ticket, outcome)
            val pending = owner.checkable(key.profileId).single()
            assertSame(ticket, pending.ticket)
            assertTrue(pending.description().contains("Could not save"))
            assertFalse(pending.description().contains("private"))
            assertNull(owner.begin(key, "next", ProtocolOperationKind.START))
            assertEquals("POSSIBLE_WRITE", journal.stored.single().phase)
            journal.failSaves = false
            assertTrue(owner.reconcile(ticket, present = true))
            assertTrue(journal.stored.isEmpty())
        }
    }

    @Test fun writeIsRefusedWhenTheJournalCannotBeSaved() {
        val owner = ProtocolOperationReceiptOwner().also { it.attach(MemoryJournal(failSaves = true)) }
        val ticket = requireNotNull(owner.begin(key, "generation-1", ProtocolOperationKind.REMOVE_DATA))
        assertFalse(owner.possibleWrite(ticket))
        assertEquals(ProtocolOperationReceiptOwner.Phase.PREFLIGHT, owner.receipt(key)?.phase)
    }

    @Test fun failedLoadKeepsAllCommandsAndPoliciesBlockedUntilSameJournalRestores() {
        val original = ProtocolOperationReceiptOwner.Persisted(key.profileId, key.hash, "REMOVE", "POSSIBLE_WRITE")
        val journal = MemoryJournal(listOf(original))
        var readable = false
        val owner = ProtocolOperationReceiptOwner()
        owner.attach(object : ProtocolOperationReceiptOwner.Journal by journal {
            override fun load() = if (readable) journal.load() else throw java.io.IOException("unavailable")
        })
        owner.attach(MemoryJournal())
        assertFalse(owner.retryRestore())
        assertTrue(owner.restoreBlocked)
        assertTrue(owner.blocksWrite(key))
        assertNull(owner.reservePolicy(sameHashOther.profileId, key.hash, ProtocolOperationKind.SMART_SEEDING))
        assertNull(owner.begin(sameHashOther, "new", ProtocolOperationKind.START))
        assertEquals(0, journal.saves)
        assertEquals(listOf(original), journal.stored)
        readable = true
        assertTrue(owner.retryRestore())
        assertFalse(owner.restoreBlocked)
        assertTrue(owner.blocksWrite(key))
        assertFalse(owner.blocksWrite(sameHashOther))
        val restored = requireNotNull(owner.receipt(key))
        assertEquals(phase, restored.phase)
        assertTrue(owner.retryRestore())
        assertSame(restored, owner.receipt(key))
        assertTrue(owner.reconcile(restored.ticket, present = false))
        assertTrue(journal.stored.isEmpty())
    }

    @Test fun aCommandBeforeTheJournalIsAttachedDoesNotBlockEveryLaterCommand() {
        val saved = ProtocolOperationReceiptOwner.Persisted(key.profileId, key.hash, "REMOVE", "UNKNOWN")
        val journal = MemoryJournal(listOf(saved))
        val owner = ProtocolOperationReceiptOwner()
        val early = requireNotNull(owner.begin(sameHashOther, "g", ProtocolOperationKind.STOP))
        assertTrue(owner.possibleWrite(early))
        owner.complete(early, ClientOperationOutcome.Uncertain(sameHashOther.hash, "lost"))
        owner.attach(journal)
        assertFalse(owner.restoreBlocked)
        assertTrue(owner.blocksWrite(key))
        assertTrue(owner.blocksWrite(sameHashOther))
        assertEquals(setOf(key.profileId, sameHashOther.profileId), journal.stored.map { it.profileId }.toSet())
        // The same transfer in both would lose one receipt, so nothing is restored or rewritten.
        val clash = ProtocolOperationReceiptOwner()
        requireNotNull(clash.begin(key, "g", ProtocolOperationKind.STOP))
        val kept = MemoryJournal(listOf(saved))
        clash.attach(kept)
        assertTrue(clash.restoreBlocked)
        assertEquals(listOf(saved), kept.stored)
        assertEquals(0, kept.saves)
    }

    @Test fun invalidOrDuplicateRowsAndOverflowNeverPublishOrRewriteAPrefix() {
        val valid = ProtocolOperationReceiptOwner.Persisted(key.profileId, key.hash, "REMOVE", "UNKNOWN")
        for (bad in listOf(valid, valid.copy(kind = "START"), valid.copy(hash = "not-a-hash"),
            valid.copy(profileId = " "), valid.copy(kind = "NOPE"), valid.copy(phase = "NOPE"),
            valid.copy(phase = "RECONCILED_ABSENT"), valid.copy(phase = "PREFLIGHT"),
            valid.copy(phase = "POLICY_RUNNING"), valid.copy(hash = "a".repeat(64)),
            valid.copy(profileId = sameHashOther.profileId))) {
            val rows = listOf(valid, bad)
            val journal = MemoryJournal(rows)
            val owner = ProtocolOperationReceiptOwner(if (bad.profileId == sameHashOther.profileId) 1 else 2)
            owner.attach(journal)
            assertTrue(owner.restoreBlocked)
            assertNull(owner.receipt(key))
            assertNull(owner.begin(key, "next", ProtocolOperationKind.STOP))
            assertFalse(owner.retryRestore())
            assertEquals(rows, journal.stored)
            assertEquals(0, journal.saves)
        }
    }

    @Test fun verifiedOutcomeClearsTheJournal() {
        val journal = MemoryJournal()
        val owner = ProtocolOperationReceiptOwner().also { it.attach(journal) }
        val ticket = requireNotNull(owner.begin(key, "g", ProtocolOperationKind.STOP))
        assertTrue(owner.possibleWrite(ticket))
        owner.complete(ticket, ClientOperationOutcome.Verified(key.hash, null))
        assertEquals(emptyList<ProtocolOperationReceiptOwner.Persisted>(), journal.stored)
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
