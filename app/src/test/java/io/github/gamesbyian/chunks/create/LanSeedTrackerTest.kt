package io.github.gamesbyian.chunks.create

import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanSeedTrackerTest {
    private val hash = "00ff20412bdeadbeefedcba98765432100102030"
    private val address = ipv4(127, 0, 0, 1)
    private val invite = LanSeedTracker.prepare(address, 24, 6_881, hash)
    private val path = invite.announceUrl.substringAfter(":${invite.trackerPort}")
    private val encodedHash = hash.chunked(2).joinToString("") { "%$it" }
    private val peers = byteArrayOf(127, 0, 0, 1, 0x1a, 0xe1.toByte())
    private val expected = Bencode.encode(mapOf("interval" to 30L, "min interval" to 15L, "peers" to peers))
    private val query = "?info_hash=$encodedHash&peer_id=abcdefghijklmnopqrst&port=51413&compact=1"

    @Test fun invitationQrDecodesToTheExactTemporaryMagnet() {
        assertCode(invite.magnet, invite.qrModules())
    }

    @Test fun checkedLinksEncodeExactlyAndOversizedLinksStayCopyOnly() {
        for (url in listOf("https://example.org/feed.atom", "https://github.com/org/repo/releases/tag/v1.2",
            "https://example.org/" + "a".repeat(1004))) {
            assertCode(url, requireNotNull(publicLinkModules(url)))
        }
        assertNull(publicLinkModules("https://example.org/" + "a".repeat(1024)))
        assertNull(publicLinkModules("http://example.org/feed"))
    }

    @Test fun browserPeerCodeScansAsExactTextWithoutSignaling() {
        val code = javaClass.getResource("/browser-peer-code.txt")!!.readText().trim()
        assertCode(code, requireNotNull(peerCodeModules(code)))
        assertNull(peerCodeModules(code.padEnd(1025, 'A')))
        assertNull(peerCodeModules("wss://tracker.example/announce"))
    }

    private fun assertCode(expectedText: String, modules: com.google.zxing.common.BitMatrix) {
        val first = modules.topLeftOnBit
        val width = modules.width - first[0] * 2
        val code = com.google.zxing.common.BitMatrix(width)
        for (y in 0 until width) for (x in 0 until width) {
            if (modules[first[0] + x, first[1] + y]) code.set(x, y)
        }
        assertEquals(expectedText, com.google.zxing.qrcode.decoder.Decoder().decode(code).text)
    }

    @Test fun bindsOnlyScopedSeedAndRejectsMalformedAnnounces() {
        assertArrayEquals(expected, invite.announce(path + query + "&ip=192.0.2.99&ipv6=::1")?.body)
        assertArrayEquals(Bencode.encode(mapOf("interval" to 30L, "min interval" to 15L, "peers" to byteArrayOf())),
            invite.announce(path + query + "&event=stopped")?.body)
        assertNull(invite.announce("/announce/missing$query"))
        assertNull(invite.announce(path + query.replace("%00", "%01")))
        assertNull(invite.announce(path + query.replace("%00", "%x0")))
        assertNull(invite.announce(path + query.replace("51413", "65536")))
        assertNull(invite.announce(path + query + "&info_hash=$encodedHash"))
        assertNull(invite.announce(path + query.replace("&compact=1", "")))
        assertNull(invite.announce(path + query.replace("abcdefghijklmnopqrst", "short")))
        assertFalse(invite.toString().contains(path))
        assertFalse(invite.toString().contains(hash))
        val private = LanSeedTracker.prepare(ipv4(192, 168, 22, 12), 27, 6881, hash)
        assertTrue(private.permitsPeer(ipv4(192, 168, 22, 31)))
        assertFalse(private.permitsPeer(ipv4(192, 168, 22, 32)))
        assertFalse(private.permitsPeer(address))
        assertFalse(private.permitsPeer(ipv4(203, 0, 113, 13)))
    }

    @Test fun anOutsideInvitationOffersTheForwardedSeedOnlyThroughItsOwnLink() {
        val public = ipv4(93, 184, 216, 34)
        val stranger = ipv4(8, 8, 4, 4)
        for (no in listOf(ipv4(192, 168, 1, 2), ipv4(100, 64, 0, 9), ipv4(127, 0, 0, 1), ipv4(169, 254, 1, 1)))
            assertTrue(runCatching { LanSeedTracker.Outside(no, 4000, 4001) }.isFailure)
        val forwarded = LanSeedTracker.Outside(public, 4000, 4001)
        val outside = invite.from(forwarded)
        assertTrue(outside.announceUrl.startsWith("http://93.184.216.34:4000/announce/"))
        val outsidePath = outside.announceUrl.substringAfter(":4000")
        val far = Bencode.encode(mapOf("interval" to 30L, "min interval" to 15L,
            "peers" to byteArrayOf(93, 184.toByte(), 216.toByte(), 34, 0x0f, 0xa1.toByte())))
        assertArrayEquals(far, outside.announce(outsidePath + query, fromInternet = true)?.body)
        // A router that hides where a peer comes from still leads to the forwarded address.
        assertArrayEquals(far, outside.announce(outsidePath + query)?.body)
        // Links of the local invitation end with it, and never work from the internet.
        assertNull(outside.announce(path + query))
        assertNull(invite.announce(path + query, fromInternet = true))
        assertNull(invite.announce(outsidePath + query))
        assertTrue(outside.accepts(stranger) && outside.accepts(ipv4(127, 0, 0, 9)))
        assertFalse(outside.accepts(ipv4(192, 168, 1, 9)) || outside.accepts(ipv4(100, 64, 0, 9)))
        assertFalse(invite.accepts(stranger))
        assertNull(LanSeedTracker.start(outside, { true }, ::elapsed, peerList = "127.0.0.2"))
        requireNotNull(LanSeedTracker.start(outside, { true }, ::elapsed)).use { tracker ->
            assertArrayEquals(far, request("GET $outsidePath$query", outside).takeLast(far.size).toByteArray())
            assertTrue(tracker.peerAnnounced)
            assertFalse("this peer was on this network", tracker.reachedFromInternet)
        }
    }

    @Test fun restrictedInvitationUsesSocketPeerAndRejectsInvalidListsBeforeBinding() {
        for (input in listOf("", "127.1", "localhost", "127.0.0.1", "127.0.0.02", "127.0.1.2",
            "127.0.0.2,", "127.0.0.2,127.0.0.2", "127.0.0.256", (2..10).joinToString(",") { "127.0.0.$it" }))
            assertNull(LanSeedTracker.start(invite, { true }, ::elapsed, peerList = input))
        val list = "127.0.0.2, 127.0.0.3"
        assertEquals(2, invite.peerList(list)?.size)
        requireNotNull(LanSeedTracker.start(invite, { true }, ::elapsed, singleReply = true, peerList = list)).use { tracker ->
            val denied = try {
                request("GET $path$query&ip=127.0.0.2", invite)
            } catch (_: java.net.SocketException) { ByteArray(0) }
            assertTrue(denied.isEmpty())
            assertFalse(tracker.spent)
            val reply = Socket(address, invite.trackerPort, ipv4(127, 0, 0, 2), 0).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write("GET $path$query HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                socket.getInputStream().readBytes()
            }
            assertArrayEquals(expected, reply.takeLast(expected.size).toByteArray())
            awaitClosed(tracker)
            assertTrue(tracker.spent)
        }
    }

    @Test fun socketRefusesOldLinksAfterRevocationAndIssuesFreshInvitation() {
        val allowed = AtomicBoolean(true)
        requireNotNull(LanSeedTracker.start(invite, allowed::get, ::elapsed)).use { tracker ->
            assertTrue(String(request("GET /scrape$query", invite)).startsWith("HTTP/1.1 404"))
            assertEquals(0, request("POST $path$query", invite).size)
            assertFalse(tracker.peerAnnounced)
            val response = request("GET $path$query", invite)
            assertTrue(String(response).startsWith("HTTP/1.1 200"))
            assertArrayEquals(expected, response.takeLast(expected.size).toByteArray())
            assertTrue(tracker.peerAnnounced)
            allowed.set(false)
            awaitClosed(tracker)
        }
        assertNull(LanSeedTracker.start(invite, allowed::get, ::elapsed))
        val replacement = LanSeedTracker.prepare(address, 24, 6881, hash)
        requireNotNull(LanSeedTracker.start(replacement, { true }, ::elapsed)).use {
            assertTrue(String(request("GET $path$query", replacement)).startsWith("HTTP/1.1 404"))
        }
    }

    @Test fun oneReplyIgnoresWrongTokenAndStopsOnlyOnSeedDisclosure() {
        requireNotNull(LanSeedTracker.start(invite, { true }, ::elapsed, singleReply = true)).use { tracker ->
            assertTrue(String(request("GET /wrong$query", invite)).startsWith("HTTP/1.1 404"))
            assertTrue(String(request("GET $path$query&numwant=0", invite)).startsWith("HTTP/1.1 200"))
            assertTrue(String(request("GET $path$query&event=stopped", invite)).startsWith("HTTP/1.1 200"))
            assertFalse(tracker.spent)
            val response = request("GET $path$query", invite)
            assertArrayEquals(expected, response.takeLast(expected.size).toByteArray())
            awaitClosed(tracker)
            assertTrue(tracker.spent)
            assertTrue(tracker.peerAnnounced)
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { request("GET $path$query", invite) }
        }
    }

    @Test fun lifetimeClosesEvenWithoutIncomingRequests() {
        val time = AtomicLong(1_000)
        requireNotNull(LanSeedTracker.start(invite, { true }, time::get)).use { tracker ->
            assertEquals("15:00", trackerClock(tracker.remainingMillis()))
            time.addAndGet(61_000)
            assertEquals("13:59", trackerClock(tracker.remainingMillis()))
            time.addAndGet(LanSeedTracker.LIFETIME_MS - 61_001)
            assertEquals("0:01", trackerClock(tracker.remainingMillis()))
            time.incrementAndGet()
            awaitClosed(tracker)
            assertEquals("0:00", trackerClock(tracker.remainingMillis()))
        }
    }

    private fun request(line: String, target: LanSeedTracker.Invitation) = Socket(address, target.trackerPort).use { socket ->
        socket.soTimeout = 3_000
        socket.getOutputStream().write("$line HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
        socket.getInputStream().readBytes()
    }

    private fun awaitClosed(tracker: LanSeedTracker) {
        val deadline = elapsed() + 3_000
        while (tracker.isRunning() && elapsed() < deadline) Thread.sleep(20)
        assertFalse(tracker.isRunning())
    }

    private fun ipv4(a: Int, b: Int, c: Int, d: Int) =
        InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())) as Inet4Address

    private fun elapsed() = System.nanoTime() / 1_000_000
}
