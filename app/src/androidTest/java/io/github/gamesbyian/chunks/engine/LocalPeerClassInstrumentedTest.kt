package io.github.gamesbyian.chunks.engine

import org.junit.Assert.*
import org.junit.Test

class LocalPeerClassInstrumentedTest {
    @Test fun peerClassesReadBackAcrossRestartsIndependentlyOfBans() {
        val limit = LocalPeerTuning(limitLan = true, dhtBytes = 4096, countOverhead = false,
            portFirst = 50000, portLast = 50063, dscp = 0, reconnectSeconds = 120, failureLimit = 2)
        for (tuning in listOf(LocalPeerTuning(), limit, LocalPeerTuning())) {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", peerTuning = tuning)).use { engine ->
                engine.start()
                assertEquals(tuning, engine.peerTuning())
                assertEquals(false, engine.peerFilterBlocks("192.168.1.7"))
                assertTrue(engine.setBlockedPeerAddresses(setOf("192.168.1.7")))
                assertEquals(true, engine.peerFilterBlocks("192.168.1.7"))
                assertEquals(false, engine.peerFilterBlocks("192.168.1.8"))
                assertEquals(tuning, engine.peerTuning())
                assertTrue(engine.setBlockedPeerAddresses(emptySet()))
                assertEquals(false, engine.peerFilterBlocks("192.168.1.7"))
                assertEquals(tuning, engine.peerTuning())
            }
        }
    }
}
