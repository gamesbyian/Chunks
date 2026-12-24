package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.FullIdentityJobTransfer
import io.github.gamesbyian.chunks.rpc.FullJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullIdentityJobMoveTest {
    private val v1 = "ab".repeat(20)
    private val v2 = "cd".repeat(32)
    private val hybrid = TorrentIdentity(v1, v2)
    private val pure = TorrentIdentity(null, v2)
    private val source = "1".repeat(64)
    private val destination = "2".repeat(64)

    private fun record(identity: TorrentIdentity) = TransferMove.Record(TransferMove.Direction.CLIENT_TO_CLIENT,
        identity.storedIdentity(), "n", source, "", TransferMove.Stage.TARGET_VERIFIED, targetScopeDigest = destination)

    @Test fun aFullIdentityMoveKeepsBothDigestsAndIsOnlyEverClientToClient() {
        for (identity in listOf(hybrid, pure)) {
            val saved = requireNotNull(TransferMove.decode(record(identity).encode()))
            assertEquals(identity, saved.fullIdentity)
            // Any locator or topic of the job keeps the record. Only none of them means it is gone.
            for (listed in listOfNotNull(identity.storedIdentity(), identity.v1, identity.v2, v2.take(40)))
                assertTrue(listed, saved.listedIn(setOf(listed)))
            assertTrue(!saved.listedIn(setOf("ef".repeat(20))))
        }
        for (bad in listOf("1:$v1:", "1::$v2", v2.uppercase()))
            assertTrue(bad, runCatching { TransferMove.Record(TransferMove.Direction.CLIENT_TO_CLIENT, bad, "n", source,
                "", TransferMove.Stage.TARGET_VERIFIED, targetScopeDigest = destination) }.isFailure)
        assertTrue(runCatching { TransferMove.start(TransferMove.Direction.LOCAL_TO_SERVER, v2, "n", source, "h") }.isFailure)
        assertNull(record(TorrentIdentity(v1, null)).fullIdentity)
    }

    @Test fun fullReceiptsAreKeyedByTheCompleteIdentityAndVetoTheSharedLocator() {
        val owner = ProtocolOperationReceiptOwner()
        val key = ProtocolOperationReceiptOwner.Key(destination, hybrid.storedIdentity())
        assertTrue(runCatching { owner.begin(ProtocolOperationReceiptOwner.Key(destination, v1), "g",
            ProtocolOperationKind.FULL_COPY_TARGET) }.isFailure)
        val ticket = requireNotNull(owner.begin(key, "g", ProtocolOperationKind.FULL_COPY_TARGET))
        assertTrue(owner.possibleWrite(ticket))
        owner.complete(ticket, ClientOperationOutcome.Uncertain(key.hash, "lost"))
        assertTrue(requireNotNull(owner.receipt(key)).canReconcile)
        assertTrue(owner.blocksWrite(ProtocolOperationReceiptOwner.Key(destination, v1)))
    }

    private class Port(var job: FullJob?) : FullIdentityJobPort {
        var added = 0
        var removed = 0
        var definition: ByteArray? = byteArrayOf(1)
        var onAdd: (TorrentIdentity) -> ClientOperationOutcome = {
            ClientOperationOutcome.Verified(it.storedIdentity(), null)
        }
        override suspend fun fullJob(identity: TorrentIdentity) = job
        override suspend fun fullDefinition(job: FullJob) = definition
        override suspend fun addFullStopped(identity: TorrentIdentity, definition: ByteArray, approvedFolder: String?,
                                            beforeWrite: () -> Unit): ClientOperationOutcome {
            beforeWrite(); added++
            return onAdd(identity).also {
                if (it is ClientOperationOutcome.Verified) job = FullJob(identity, "n", ClientRunState.STOPPED, "/d", "t")
            }
        }
        override suspend fun removeFullJob(job: FullJob, beforeWrite: () -> Unit): ClientOperationOutcome {
            val key = job.identity.storedIdentity()
            return try {
                beforeWrite(); removed++; this.job = null
                ClientOperationOutcome.Verified(key, null)
            } catch (refused: ClientRefusedException) {
                ClientOperationOutcome.Refused(key, refused.message.orEmpty())
            }
        }
    }

    private fun job(registration: String) = FullJob(hybrid, "n", ClientRunState.STOPPED, "/s", registration)

    @Test fun copyNeedsTheExactSourceAndAnEmptyDestinationAndUncertaintyGrantsNoRemoval() = runBlocking {
        for (scenario in listOf("noSource", "noDefinition", "duplicate", "uncertain", "ok")) {
            val from = Port(job("a").takeUnless { scenario == "noSource" })
            val to = Port(job("z").takeIf { scenario == "duplicate" })
            if (scenario == "noDefinition") from.definition = null
            if (scenario == "uncertain") to.onAdd = { ClientOperationOutcome.Uncertain(it.storedIdentity(), "lost") }
            val result = FullIdentityJobTransfer(from, to).copy(hybrid, {})
            when (scenario) {
                "ok" -> assertTrue(result is FullIdentityJobTransfer.CopyResult.Copied)
                "uncertain" -> assertTrue(result is FullIdentityJobTransfer.CopyResult.NotCopied)
                else -> assertTrue(scenario, result is FullIdentityJobTransfer.CopyResult.Refused)
            }
            assertEquals(scenario, if (scenario == "ok" || scenario == "uncertain") 1 else 0, to.added)
            assertEquals(0, from.removed)
        }
    }

    @Test fun removalRechecksBothSidesAndJournalsBeforeTheOneWrite() = runBlocking {
        for (scenario in listOf("noTarget", "replaced", "unsaved", "ok")) {
            val from = Port(job(if (scenario == "replaced") "b" else "a"))
            val to = Port(job("z").takeUnless { scenario == "noTarget" })
            var journaled = 0
            val outcome = FullIdentityJobTransfer(from, to).retireSource(job("a"), { journaled++; scenario != "unsaved" })
            assertEquals(hybrid.storedIdentity(), outcome.hash)
            assertEquals(scenario, scenario == "ok", outcome is ClientOperationOutcome.Verified)
            assertEquals(scenario, if (scenario == "ok") 1 else 0, from.removed)
            assertEquals(scenario, if (scenario == "ok" || scenario == "unsaved") 1 else 0, journaled)
        }
    }
}
