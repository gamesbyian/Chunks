package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O042: a remote connection preset is a sequence of single verified edits that stops at the first unverified one. */
class ClientConnectionPresetTest {
    private class Daemon(var value: NativeNetwork, private val failOn: NetworkField? = null,
                         private val loseReplyOn: NetworkField? = null) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val writes = mutableListOf<Pair<NetworkField, NetworkTarget>>()
        override suspend fun nativeNetwork() = value
        override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
            writes += field to target
            if (field == failOn) throw ClientRefusedException("refused by the client")
            val limit = when (target) {
                is NetworkTarget.Count -> NativeNetwork.Limit(true, target.count)
                NetworkTarget.Unlimited -> NativeNetwork.Limit(false, -1)
                NetworkTarget.Inherit, is NetworkTarget.Switch -> error("not a preset limit")
            }
            value = when (field) {
                NetworkField.PEERS_GLOBAL -> value.copy(peersGlobal = limit)
                NetworkField.PEERS_PER_TORRENT -> value.copy(peersPerTorrent = limit)
                NetworkField.UPLOAD_SLOTS_GLOBAL -> value.copy(uploadSlotsGlobal = limit)
                NetworkField.UPLOAD_SLOTS_PER_TORRENT -> value.copy(uploadSlotsPerTorrent = limit)
                else -> error("not a limit")
            }
            if (field == loseReplyOn) throw java.io.IOException("reply lost")
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private val qbittorrent = NativeNetwork(6881, NativeNetwork.Encryption.PREFERRED, true, true, true, true,
        NativeNetwork.Limit(true, 500), NativeNetwork.Limit(false, -1), unlimitedPeersExpressible = true,
        uploadSlotsGlobal = NativeNetwork.Limit(true, 20), uploadSlotsPerTorrent = NativeNetwork.Limit(true, 4))
    private val transmission = NativeNetwork(51413, NativeNetwork.Encryption.PREFERRED, false, true, false, false,
        NativeNetwork.Limit(true, 200), NativeNetwork.Limit(true, 50), unlimitedPeersExpressible = false)

    private fun runner(daemon: Daemon) = ClientConnectionPresetRunner(ClientNetworkEditor(daemon, 2, 0))

    @Test fun lighterStopsAtTheClientsOwnMinimumAndLeavesThatMinimumAlone(): Unit = runBlocking {
        // Stock rTorrent: at least 100 peers and at most 200 for each transfer, with seeds inheriting both.
        val stock = transmission.copy(peersGlobal = null, peersPerTorrent = NativeNetwork.Limit(true, 200), transferDefaults = true,
            normalMinimum = NativeNetwork.Limit(true, 100), seedPeerMinimum = 100, seedPeerLimit = -1)
        val changes = ClientConnectionPreset.LIGHTER.changes(stock)
        assertEquals(listOf<Pair<NetworkField, NetworkTarget>>(NetworkField.PEERS_PER_TORRENT to NetworkTarget.Count(100)), changes)
        val daemon = Daemon(stock)
        assertNull(runner(daemon).run(stock, changes).stoppedAt)
        assertEquals(stock.copy(peersPerTorrent = NativeNetwork.Limit(true, 100)), daemon.value)
        assertTrue(ClientConnectionPreset.LIGHTER.changes(daemon.value).isEmpty())
        val roomy = stock.copy(normalMinimum = NativeNetwork.Limit(true, 5), seedPeerMinimum = 5)
        assertEquals(NetworkTarget.Count(30), ClientConnectionPreset.LIGHTER.changes(roomy).single().second)
    }

    @Test fun presetChangesOnlyLimitsTheClientHasAndNothingAlreadySet() {
        assertEquals("More never lowers or limits an unlimited value", listOf(NetworkField.PEERS_GLOBAL,
            NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkField.UPLOAD_SLOTS_PER_TORRENT),
            ClientConnectionPreset.MORE.changes(qbittorrent).map { it.first })
        val high = transmission.copy(peersGlobal = NativeNetwork.Limit(true, 900))
        assertEquals("More never lowers", listOf(NetworkField.PEERS_PER_TORRENT),
            ClientConnectionPreset.MORE.changes(high).map { it.first })
        assertEquals("Lighter never raises", listOf(NetworkField.PEERS_GLOBAL),
            ClientConnectionPreset.LIGHTER.changes(transmission.copy(peersPerTorrent = NativeNetwork.Limit(true, 10)))
                .map { it.first })
        assertEquals(listOf(NetworkField.PEERS_GLOBAL, NetworkField.PEERS_PER_TORRENT),
            ClientConnectionPreset.LIGHTER.changes(transmission).map { it.first })
        assertEquals(ClientConnectionPreset.ORDER, ClientConnectionPreset.LIGHTER.changes(qbittorrent).map { it.first })
        val already = transmission.copy(peersGlobal = NativeNetwork.Limit(true, 100))
        assertEquals(listOf(NetworkField.PEERS_PER_TORRENT), ClientConnectionPreset.LIGHTER.changes(already).map { it.first })
        assertTrue(ClientConnectionPreset.available(transmission))
    }

    @Test fun presetThenGoBackRestoresTheExactEarlierValuesIncludingUnlimited() = runBlocking {
        val daemon = Daemon(qbittorrent)
        val run = runner(daemon).run(qbittorrent, ClientConnectionPreset.LIGHTER.changes(qbittorrent))
        assertNull(run.stoppedAt)
        assertEquals(ClientConnectionPreset.ORDER, run.applied)
        assertEquals(NativeNetwork.Limit(true, 100), daemon.value.peersGlobal)
        assertEquals(NativeNetwork.Limit(true, 3), daemon.value.uploadSlotsPerTorrent)
        assertEquals("everything but the limits is untouched", qbittorrent.copy(peersGlobal = daemon.value.peersGlobal,
            peersPerTorrent = daemon.value.peersPerTorrent, uploadSlotsGlobal = daemon.value.uploadSlotsGlobal,
            uploadSlotsPerTorrent = daemon.value.uploadSlotsPerTorrent), daemon.value)

        val back = ClientConnectionPreset.reversal(qbittorrent, daemon.value)
        assertEquals(NetworkTarget.Unlimited, back.single { it.first == NetworkField.PEERS_PER_TORRENT }.second)
        val restored = runner(daemon).run(daemon.value, back)
        assertNull(restored.stoppedAt)
        assertEquals(qbittorrent, daemon.value)
        assertTrue(ClientConnectionPreset.reversal(qbittorrent, daemon.value).isEmpty())
    }

    @Test fun aRefusedStepStopsTheRunAndNothingAfterItIsSent() = runBlocking {
        val daemon = Daemon(qbittorrent, failOn = NetworkField.PEERS_PER_TORRENT)
        val run = runner(daemon).run(qbittorrent, ClientConnectionPreset.LIGHTER.changes(qbittorrent))
        assertEquals(listOf(NetworkField.PEERS_GLOBAL), run.applied)
        assertEquals(NetworkField.PEERS_PER_TORRENT, run.stoppedAt)
        assertTrue(run.outcome is SettingEditOutcome.Refused)
        assertEquals(listOf(NetworkField.PEERS_GLOBAL, NetworkField.PEERS_PER_TORRENT), daemon.writes.map { it.first })
        assertEquals(qbittorrent.uploadSlotsGlobal, daemon.value.uploadSlotsGlobal)
    }

    @Test fun aLostReplyIsUncertainAndIsNeitherRetriedNorFollowed() = runBlocking {
        val daemon = Daemon(qbittorrent, loseReplyOn = NetworkField.PEERS_GLOBAL)
        val run = runner(daemon).run(qbittorrent, ClientConnectionPreset.LIGHTER.changes(qbittorrent))
        assertEquals(emptyList<NetworkField>(), run.applied)
        assertEquals(NetworkField.PEERS_GLOBAL, run.stoppedAt)
        assertTrue(run.outcome is SettingEditOutcome.Uncertain)
        assertEquals("one write, never repeated", 1, daemon.writes.size)
    }

    @Test fun aChangeMadeElsewhereMidRunStopsBeforeWriting() = runBlocking {
        val daemon = Daemon(transmission)
        val editor = ClientNetworkEditor(daemon, 2, 0)
        var steps = 0
        val run = ClientConnectionPresetRunner(editor).run(transmission, ClientConnectionPreset.LIGHTER.changes(transmission)) {
            // Someone else changes the client between the two steps.
            if (++steps == 1) daemon.value = daemon.value.copy(dht = true)
        }
        assertEquals(listOf(NetworkField.PEERS_GLOBAL), run.applied)
        assertEquals(NetworkField.PEERS_PER_TORRENT, run.stoppedAt)
        assertTrue(run.outcome is SettingEditOutcome.ChangedSinceReview)
        assertEquals(1, daemon.writes.size)
    }
}
