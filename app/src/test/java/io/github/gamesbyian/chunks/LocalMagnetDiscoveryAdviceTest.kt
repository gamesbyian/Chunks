package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMagnetDiscoveryAdviceTest {
    private val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)

    @Test fun trackerlessMagnetWarnsOnlyWhenDhtIsOff() {
        assertTrue(LocalMagnetDiscoveryAdvice.inspect(magnet, dhtPreferred = false).warn)
        assertFalse(LocalMagnetDiscoveryAdvice.inspect(magnet, dhtPreferred = true).warn)
    }

    @Test fun usableTrackerAvoidsMissingDiscoveryRouteWarning() {
        val valid = magnet + "&tr=udp%3A%2F%2Ftracker.example%3A6969"
        assertFalse(LocalMagnetDiscoveryAdvice.inspect(valid, dhtPreferred = false).warn)
    }

    @Test fun malformedTrackerDoesNotSuppressTheWarning() {
        assertTrue(LocalMagnetDiscoveryAdvice.inspect(magnet + "&tr=%GG", dhtPreferred = false).warn)
        assertTrue(LocalMagnetDiscoveryAdvice.inspect(magnet + "&tr=not-a-tracker", dhtPreferred = false).warn)
    }

    @Test fun missingOrUnboundedMagnetIsNotPresentedAsVerifiedDiscoveryAdvice() {
        assertFalse(LocalMagnetDiscoveryAdvice.inspect("", dhtPreferred = false).warn)
        assertFalse(LocalMagnetDiscoveryAdvice.inspect("anything else", dhtPreferred = false).warn)
        assertFalse(LocalMagnetDiscoveryAdvice.inspect(magnet + "x".repeat(8192), dhtPreferred = false).warn)
    }

    @Test fun aWellFormedDirectPeerReplacesTheMissingRouteWarning() {
        val copy = magnet + "&x.pe=203.0.113.9:51413&x.pe=%5B2001%3Adb8%3A%3A7%5D%3A6881"
        assertEquals(listOf("203.0.113.9:51413", "[2001:db8::7]:6881"),
            LocalMagnetDiscoveryAdvice.inspect(copy, dhtPreferred = false).directPeers)
        assertFalse(LocalMagnetDiscoveryAdvice.inspect(copy, dhtPreferred = false).warn)
    }

    @Test fun malformedOrHostnamePeersAreIgnored() {
        for (bad in listOf("seed.example:51413", "999.1.1.1:80", "203.0.113.9:0",
                "203.0.113.9:70000", "203.0.113.9", "[not-ipv6]:80", "[2001:::9]:80",
                "[::]:51413", "0.0.0.0:80", "224.0.0.1:80", "%ZZ")) {
            val advice = LocalMagnetDiscoveryAdvice.inspect("$magnet&x.pe=$bad", dhtPreferred = false)
            assertEquals(bad, emptyList<String>(), advice.directPeers)
            assertTrue(bad, advice.warn)
        }
    }
}
