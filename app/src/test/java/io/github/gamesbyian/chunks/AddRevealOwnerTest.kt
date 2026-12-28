package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentCapabilities
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UniversalAddAdmission
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import io.github.gamesbyian.chunks.model.UniversalAddExecutor
import io.github.gamesbyian.chunks.model.UniversalAddIntent
import io.github.gamesbyian.chunks.model.UniversalAddPlace
import io.github.gamesbyian.chunks.model.UniversalAddSettlement
import io.github.gamesbyian.chunks.model.UniversalAddSource
import io.github.gamesbyian.chunks.model.UniversalAddTarget
import io.github.gamesbyian.chunks.model.UniversalAddWriteBoundary
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which finished Adds move the person: only the one they sent from the open Add screen and stayed with. */
@RunWith(RobolectricTestRunner::class)
class AddRevealOwnerTest {
    private val hash = "c".repeat(40)
    private val profile = "deluge-one"
    private val owner = LocalAddAttemptOwner().apply {
        addDestination.value = UniversalAddRouteTarget.Protocol(profile)
        reveal.shown(inAdd = true, inTransfers = false)
    }

    private fun send(settlement: UniversalAddSettlement, coordinator: UniversalAddCoordinator = owner.protocolAttempt.coordinator(profile)): UniversalAddCoordinator {
        val target = UniversalAddTarget.ProtocolClient(EnvironmentId(profile))
        val intent = UniversalAddIntent(UniversalAddSource.magnet("magnet:?xt=urn:btih:$hash", hash), target,
            UniversalAddPlace.RemoteCustom("/dl"), startWhenAdded = false, allowArtwork = false)
        val ticket = requireNotNull(UniversalAddAdmission.authorize(coordinator, intent,
            EnvironmentCapabilities.unprobed(target.environment), EnvironmentAvailability.LIVE, { true }, 1L).ticket)
        assertTrue(owner.attempts.launch(coordinator, ticket, object : UniversalAddExecutor<String> {
            override suspend fun execute(ticket: UniversalAddCoordinator.Ticket, boundary: UniversalAddWriteBoundary): String {
                boundary.enter(); return "sent"
            }
            override suspend fun settle(ticket: UniversalAddCoordinator.Ticket, result: String) = settlement
        }))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        return coordinator
    }

    private fun verified() = UniversalAddSettlement.Observed(UniversalAddCoordinator.ExactSessionObservation(
        EnvironmentId(profile), hash, 1_000L, registered = true, reviewedPlaceVerified = true, started = false,
        newRegistrationVerified = true))

    /** One digest in the list is enough only when it is this torrent's own. */
    @Test fun aClientThatListsOneOfTwoHashesIsStillFoundAndNoOtherIs() {
        val here = EnvironmentId(profile)
        val added = UnifiedTransferKey.verified(here, io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "e".repeat(64)))
        fun source(key: UnifiedTransferKey) = io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot(key.environment,
            EnvironmentAvailability.LIVE, true, 1L, listOf(io.github.gamesbyian.chunks.model.UnifiedTransferObservation(
                key, "A", "A", 1, 0, false, 0, 0, 0)))
        val single = UnifiedTransferKey.of(here, hash)
        assertEquals(single, listedKey(added, listOf(source(single))))
        val another = UnifiedTransferKey.verified(here, io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "f".repeat(64)))
        assertEquals("same first hash, another torrent", added, listedKey(added, listOf(source(another))))
        assertEquals("another client", added, listedKey(added, listOf(source(UnifiedTransferKey.of(EnvironmentId("two"), hash)))))
    }

    @Test fun aDuplicateStaysInAdd() {
        send(UniversalAddSettlement.Observed(verified().observation.copy(newRegistrationVerified = false)))
        assertNull(owner.reveal.arrived)
    }

    @Test fun theirOwnVerifiedAddIsFollowedToExactlyThatClient() {
        send(verified())
        assertEquals(UnifiedTransferKey.of(EnvironmentId(profile), hash), owner.reveal.arrived?.key)
        assertTrue(owner.addFinished(EnvironmentId(profile)))
        // Leaving happens once.
        val arrived = requireNotNull(owner.reveal.arrived)
        owner.reveal.leave(arrived)
        assertEquals(arrived, owner.reveal.target)
        assertTrue(owner.reveal.take(arrived))
        assertFalse(owner.reveal.take(arrived))
    }

    @Test fun aQuestionOrAProblemAboutTheOriginalFileIsReadInAddFirst() {
        send(verified())
        owner.protocolAttempt.originalDocument.problem = true
        assertFalse(owner.addFinished(EnvironmentId(profile)))
        owner.protocolAttempt.originalDocument.problem = false
        assertTrue(owner.addFinished(EnvironmentId(profile)))
    }

    @Test fun anUncertainOrRefusedAddStaysInAdd() {
        send(UniversalAddSettlement.ReadbackRequired)
        assertNull(owner.reveal.arrived)
    }

    @Test fun anAddThatChunksSentByItselfNeverMoves() {
        send(verified(), UniversalAddCoordinator())
        assertNull(owner.reveal.arrived)
    }

    @Test fun someoneWhoIsNotInAddIsNotMoved() {
        owner.reveal.shown(inAdd = false, inTransfers = false)
        send(verified())
        owner.reveal.shown(inAdd = true, inTransfers = false)
        assertNull(owner.reveal.arrived)
    }

    @Test fun anotherTorrentOfferedMeanwhileKeepsThemInAdd() {
        send(verified())
        assertNotNull(owner.reveal.arrived)
        owner.offerAdd(ExternalAddSource.Magnet("magnet:?xt=urn:btih:" + "d".repeat(40)))
        assertNull(owner.reveal.arrived)
    }

    @Test fun localWaitsForItsOwnLastSteps() {
        owner.addDestination.value = UniversalAddRouteTarget.Local
        assertTrue(owner.addFinished(EnvironmentSnapshots.LOCAL))
        owner.session.working = true
        assertFalse(owner.addFinished(EnvironmentSnapshots.LOCAL))
        owner.session.working = false; owner.session.attention = true
        assertFalse(owner.addFinished(EnvironmentSnapshots.LOCAL))
    }
}
