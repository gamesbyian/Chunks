package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemotePeerDirections
import io.github.gamesbyian.chunks.model.remotePeerDirectionLines
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** F08.07 remote peer direction: client replies are counted by direction and locality, never shown or invented. */
class RemotePeerDirectionsTest {
    @Test fun qBittorrentFlagIMarksIncomingAndAddressesAreOnlyClassified() {
        val facts = qBittorrentPeerDirections("""{"full_update":true,"rid":1,"peers":{
            "8.8.8.8:6881":{"ip":"8.8.8.8","port":6881,"flags":"D I E"},
            "192.168.1.9:6881":{"ip":"192.168.1.9","port":6881,"flags":"I"},
            "1.1.1.1:6881":{"ip":"1.1.1.1","port":6881,"flags":"D U X H"},
            "9.9.9.9:6881":{"ip":"9.9.9.9","port":6881,"flags":"d D"},
            "[2001:4860::8888]:1":{"ip":"2001:4860::8888","port":1}}}""")
        assertEquals(RemotePeerDirections(5, 1, 1, 0, 1), facts)
        assertEquals("an X (peer exchange) or d flag is not incoming", 2, facts.incomingNow)
    }

    @Test fun qBittorrentMalformedOrMissingListIsAnErrorNotZeroPeers() {
        assertThrows(IOException::class.java) { qBittorrentPeerDirections("""{"full_update":true}""") }
        assertThrows(IOException::class.java) { qBittorrentPeerDirections("""{"peers":[]}""") }
        assertThrows(IOException::class.java) { qBittorrentPeerDirections("""{"peers":{"a":1}}""") }
        assertThrows(IOException::class.java) { qBittorrentPeerDirections("not json") }
        assertEquals(RemotePeerDirections(0, 0, 0, 0, 0), qBittorrentPeerDirections("""{"peers":{}}"""))
    }

    @Test fun transmissionIsIncomingIsReadAndANonBooleanIsUnreported() {
        val facts = transmissionPeerDirections(JSONObject("""{"hashString":"x","peers":[
            {"address":"100.64.1.1","isIncoming":true},
            {"address":"203.0.113.7","isIncoming":false},
            {"address":"","isIncoming":true},
            {"address":"8.8.4.4","isIncoming":"yes"}]}"""))
        assertEquals("carrier NAT is private; an unreadable address is unclassified", RemotePeerDirections(4, 0, 1, 1, 1), facts)
        assertThrows(IOException::class.java) { transmissionPeerDirections(JSONObject("""{"hashString":"x"}""")) }
        assertThrows(IOException::class.java) { transmissionPeerDirections(JSONObject("""{"peers":[3]}""")) }
    }

    @Test fun linesSeparateTestedFromUnknownAndNeverClaimTheInternetFromLocalSuccess() {
        val local = remotePeerDirectionLines(RemotePeerDirections(3, 0, 2, 0, 0), "qBittorrent")
        assertTrue(local.contains("Connected now: 3 peers, of which 2 connected in to qBittorrent."))
        assertTrue(local.any { it.startsWith("Tested: 2 of them connected from a private or local address.") })
        assertFalse(local.any { it.contains("from the internet for this transfer") })
        val public = remotePeerDirectionLines(RemotePeerDirections(2, 1, 0, 1, 0), "qBittorrent")
        assertTrue(public.any { it.contains("qBittorrent accepted a connection from the internet for this transfer") })
        assertTrue(public.contains("1 incoming peers had an address that could not be read."))
        val none = remotePeerDirectionLines(RemotePeerDirections(2, 0, 0, 0, 1), "Transmission")
        assertTrue(none.any { it.startsWith("Unknown: no peer is connected in right now.") })
        assertTrue(none.contains("1 peers had no direction reported by the client."))
        assertTrue(none.last().startsWith("Read from the client now. Peer addresses are counted, not shown or kept."))
        val unreadable = remotePeerDirectionLines(RemotePeerDirections(1, 0, 0, 1, 0), "Transmission")
        assertTrue(unreadable.any { it.startsWith("Tested: 1 of them connected in, from an address that could not be read") })
        assertThrows(IllegalArgumentException::class.java) { RemotePeerDirections(1, 1, 1, 0, 0) }
    }

    @Test fun aReplyAboveTheBoundIsRefused() {
        val many = (1..RemotePeerDirections.MAX_PEERS + 1).joinToString(",") { """{"address":"10.0.0.1","isIncoming":true}""" }
        assertThrows(IOException::class.java) { transmissionPeerDirections(JSONObject("""{"peers":[$many]}""")) }
        assertFalse("Deluge and rTorrent adapters do not claim it",
            DelugeClient(RemoteCredentials("https://deluge.example/json", "", "x"), "d").reportsPeerDirections)
    }
}
