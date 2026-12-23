package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalPeerTuning
import io.github.gamesbyian.chunks.engine.LocalQueuePolicy
import io.github.gamesbyian.chunks.engine.LocalSeedRotation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalTuningChangesTest {
    private val queue = LocalQueuePolicy(true, 0, 7000, 20, 10, 512)
    private val peer = LocalPeerTuning(15, 30, 240, false, true, true, LocalSeedRotation.ANTI_LEECH,
        strictEndGame = false, groupPieces = true, queueSeconds = 8, wholeSeconds = 1,
        knownPeers = 2500, pausedPeers = 400,
        incomingRequests = 64, outgoingRequests = 16, pieceSeconds = 5, requestSeconds = 10,
            handshakeSeconds = 5, inactiveSeconds = 60, unchokeSeconds = 10, optimisticSeconds = 10,
            minimumKiB = 4, maximumKiB = 16, bufferFactor = 1, reconnectSeconds = 10, failureLimit = 1,
            portFirst = 1024, portLast = 1039, dscp = 0, dhtBytes = 1024, countOverhead = false, limitLan = true)

    @Test fun everyChangedValueAppearsOnceAndRestoringReversesTheDirection() {
        fun checkFields(settings: List<SettingDescriptor>, lines: List<String>) {
            assertEquals(settings.map { it.label }, lines.map { it.substringBefore(" · ") })
        }
        checkFields(SettingsRegistry.queueTuning, LocalQueuePolicy().changesTo(queue))
        checkFields(SettingsRegistry.peerTuning, LocalPeerTuning().changesTo(peer))
        assertTrue(peer.changesTo(peer).isEmpty())
        assertTrue(queue.changesTo(queue).isEmpty())
        assertEquals(listOf("Strict end game · Off → On"), peer.changesTo(peer.copy(strictEndGame = true)))
        assertEquals(listOf("File checking target (blocks) · 512 (8192 KiB) → 256 (4096 KiB)"),
            queue.changesTo(queue.copy(checkingBlocks = 256)))
    }

    @Test fun nextStartPreferencesRoundTripAndRejectStaleRestorationWithoutOpeningAnEngine() {
        io.github.gamesbyian.chunks.engine.DesktopLibtorrent.ensureLoaded()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val originalPeer = LocalEngineHolder.peerTuningReview(context)
        val originalQueue = LocalEngineHolder.queuePolicyReview(context)
        assertNull(originalPeer.engine)
        assertNull(originalQueue.engine)
        try {
            assertTrue(LocalEngineHolder.savePeerTuning(context, originalPeer, peer))
            assertTrue(LocalEngineHolder.saveQueuePolicy(context, originalQueue, queue))
            assertFalse(LocalEngineHolder.savePeerTuning(context, originalPeer, peer.copy(attempts = 1)))
            assertFalse(LocalEngineHolder.saveQueuePolicy(context, originalQueue, queue.copy(downloadBytes = 1)))
            assertEquals(peer, LocalEngineHolder.peerTuningReview(context).saved)
            assertEquals(queue, LocalEngineHolder.queuePolicyReview(context).saved)
            assertNull(LocalEngineHolder.current())
        } finally {
            LocalEngineHolder.savePeerTuning(context, LocalEngineHolder.peerTuningReview(context), originalPeer.saved)
            LocalEngineHolder.saveQueuePolicy(context, LocalEngineHolder.queuePolicyReview(context), originalQueue.saved)
        }
        assertEquals(originalPeer, LocalEngineHolder.peerTuningReview(context))
        assertEquals(originalQueue, LocalEngineHolder.queuePolicyReview(context))
    }
}
