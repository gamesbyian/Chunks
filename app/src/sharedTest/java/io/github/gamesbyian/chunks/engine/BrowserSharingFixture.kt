package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t

/**
 * O108 shared by the JVM and installed suites: a Local transfer shared with browsers reaches a
 * WebRTC peer (a second native session) through a minimal WSS WebTorrent signaling service.
 * Loopback only, disposable files only.
 */
internal object BrowserSharingFixture {
    /** Test-only self-signed CN=127.0.0.1 PKCS12 (password changeit); never used outside loopback tests. */
    private const val TEST_ONLY_KEYSTORE = "MIIDTgIBAzCCAwcGCSqGSIb3DQEHAaCCAvgEggL0MIIC8DCB1QYJKoZIhvcNAQcBoIHHBIHEMIHBMIG+BgsqhkiG9w0BDAoBAqB3MHUwKQYKKoZIhvcNAQwBAzAbBBQPuMmTR6TwoJZaPU4iv22hJHmWDQIDAMNQBEiItuXDIt40OJGWy+M+XGCJpo8FLLb/pDCwYkBfJ/5/BWys2WDLP0uI7WOLmM1PjNAREdCsnOauAOQLC7U2qv7/xc4h30x1bNgxNjARBgkqhkiG9w0BCRQxBB4CAHMwIQYJKoZIhvcNAQkVMRQEElRpbWUgMTc5NzQ3NTY4NDAwNTCCAhQGCSqGSIb3DQEHBqCCAgUwggIBAgEAMIIB+gYJKoZIhvcNAQcBMCkGCiqGSIb3DQEMAQYwGwQUdJwuZfr1Y5ab8tDpupQ64fmzMN0CAwDDUICCAcAM1kriFGOtMiNVO3yYHgFUe/bOBJg0WXPbDXjRyhk4BkZ7735pD0ew5h4bf4Z0tcecD7wSL/B/ygPVXh88S90E1d2QMLDvf+5duf42hCcmqLVnGWbghvG0xBGmtjY+GPmTPdROaHnQHNUB7eUcbOGuCjmrXiRIXkQwxlFD2Isie5WZNycCJh9taNnBXspI9xfZZD744j+O4eiVsTTweVfzbk2WZzC7JTsydkkk0EepHkLKCsLk6+YGZ8XJQRUXPMZfuNWFnqQhyCONzFJRdlv7g1PWgIEEvFNtiyNmOjK9XR55/5ezIFtvHGYH5EnOSsAvCifgTgpDsVqT9ZgjkXT12Z/X+uWhabcAY/hp0tw2FwbB/D/ORMMSxKmTdambqpWipILlP+nw4hVh1V9h2W/GmUxU9ESGE+ueHC/l5V1qZFb1eV0JJMCnhzQTvOeI5tqTvwYeugLq6IcskqozJcTKwj6cFq6qVrOmCkvsL8qH/LqT0/q1uNsIKE3jw+C41y3oCzFqrxevp5m+Uk0cZ7ivO3Jxn+4Tiy+1NW1WunVwMA7nbhy1AqPhpG+bzfuYPD3HwkyQAGc1E/PDVTs3IBONMD4wITAJBgUrDgMCGgUABBRmcZ88bsQE2h7l6/B4cifZ7+/oAwQUYBJYBoUgwzhiYjzD4/BPtaZUX2YCAwGGoA=="

    private val closers = mutableListOf<AutoCloseable>()

    private fun waitFor(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    private val payload = ByteArray(300_001).also { java.util.Random(7).nextBytes(it) }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, enableDht = false, enableLsd = false
    )).also { it.start(); closers += AutoCloseable { it.close() } }

    /** The test signaling service uses a self-signed certificate; production keeps validation on. */
    private fun trustTestCertificate(engine: LocalTorrentEngine) {
        val field = LocalTorrentEngine::class.java.getDeclaredField("session").apply { isAccessible = true }
        (field.get(engine) as SessionManager).applySettings(SettingsPack().apply {
            setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
        })
    }

    private fun seeding(temp: TemporaryFolder, engine: LocalTorrentEngine, tracker: String): Pair<LocalTransferStatus, ByteArray> {
        val parent = temp.newFolder()
        val file = File(parent, "shared.bin").apply { writeBytes(payload) }
        val torrent = TorrentBuilder().path(file).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker(tracker).generate().entry().bencode()
        val added = (engine.addStopped(torrent, parent) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
        waitFor(30_000, "seeding") { engine.status(added.infoHash)?.state == LocalTransferState.SEEDING }
        return requireNotNull(engine.status(added.infoHash)) to torrent
    }

    /** Counts STUN binding requests and answers each with the address it came from. */
    private class StunService : AutoCloseable {
        private val socket = java.net.DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val address = "127.0.0.1:${socket.localPort}"
        init {
            Thread {
                val packet = java.net.DatagramPacket(ByteArray(1500), 1500)
                while (!socket.isClosed) {
                    packet.length = 1500
                    try { socket.receive(packet) } catch (_: Exception) { break }
                    val ask = packet.data
                    if (packet.length < 20 || ask[0].toInt() != 0 || ask[1].toInt() != 1) continue
                    requests.incrementAndGet()
                    val ip = packet.address.address
                    val port = packet.port xor 0x2112
                    val reply = byteArrayOf(1, 1, 0, 12) + ask.copyOfRange(4, 20) +
                        byteArrayOf(0, 0x20, 0, 8, 0, 1, (port shr 8).toByte(), port.toByte()) +
                        ByteArray(4) { (ip[it].toInt() xor ask[4 + it].toInt()).toByte() }
                    runCatching { socket.send(java.net.DatagramPacket(reply, reply.size, packet.socketAddress)) }
                }
            }.apply { isDaemon = true; start() }
        }
        override fun close() = socket.close()
    }

    /** An http tracker that answers every announce with no peers, so tier 0 counts as working. */
    private class OrdinaryTracker : AutoCloseable {
        private val socket = java.net.ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val announces = java.util.concurrent.atomic.AtomicInteger()
        val announceUrl = "http://127.0.0.1:${socket.localPort}/announce"
        init {
            Thread {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    runCatching {
                        client.use {
                            val input = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val line = input.readLine().orEmpty()
                            while (input.readLine()?.isNotEmpty() == true) Unit
                            if (line.startsWith("GET /announce?")) announces.incrementAndGet()
                            val body = "d8:intervali1800e5:peers0:e".toByteArray()
                            it.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray() + body)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
        }
        override fun close() = socket.close()
    }

    fun run(temp: TemporaryFolder) = try { exercise(temp) } finally {
        closers.asReversed().forEach { runCatching { it.close() } }
        closers.clear()
    }

    private fun exercise(temp: TemporaryFolder) {
        val signaling = SignalingService().also { closers += it }
        // An ordinary tracker already answering in the first tier must not keep browsers away.
        val ordinary = OrdinaryTracker().also { closers += it }
        val seeder = engine()
        trustTestCertificate(seeder)
        val (row, torrent) = seeding(temp, seeder, ordinary.announceUrl)
        waitFor(30_000, "ordinary announce") { ordinary.announces.get() >= 1 }
        assertEquals(LocalBrowserShareOutcome.NEEDS_ALL_TIERS, seeder.startBrowserSharing(row, signaling.url))
        assertTrue(seeder.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        val stun = StunService().also { closers += it }
        assertEquals(LocalBrowserShareOutcome.STARTED, seeder.startBrowserSharing(row, signaling.url, stun.address))
        waitFor(30_000, "seeder announce") { signaling.announcers.isNotEmpty() }

        val target = temp.newFolder("browser")
        val browser = SessionManager(false)
        browser.start(SessionParams(SettingsPack().listenInterfaces("127.0.0.1:0").apply {
            setEnableDht(false); setEnableLsd(false); setWebtorrentStunServer("")
            setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
        }))
        closers += AutoCloseable { browser.stop() }
        val params = AddTorrentParams()
        params.setTorrentInfo(TorrentInfo(torrent))
        params.setSavePath(target.absolutePath)
        params.setTrackers(listOf(signaling.url))
        params.setTrackerTiers(listOf(0))
        params.setFlags(torrent_flags_t())
        val error = error_code()
        val handle = browser.swig().add_torrent(params.swig(), error)
        assertEquals(0, error.value())
        waitFor(90_000, "WebRTC download") { handle.status().is_seeding }
        assertTrue(payload.contentEquals(File(target, "shared.bin").readBytes()))
        val shared = requireNotNull(seeder.browserSharing(row.infoHash))
        assertEquals("127.0.0.1", shared.host)
        assertTrue("$shared", shared.browserConnections >= 1 && shared.requestedHere)
        assertTrue(signaling.answersRelayed.get() >= 1)
        assertTrue("the named STUN service was asked", stun.requests.get() >= 1)

        val exported = requireNotNull(seeder.exportTorrentFile(row.infoHash))
        assertFalse(String(exported, Charsets.ISO_8859_1).contains("wss://"))

        // Turning every tier off ends sharing rather than leaving it silently unannounced.
        assertTrue(seeder.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = false)))
        assertNull(seeder.browserSharing(row.infoHash))
        assertEquals(LocalBrowserShareOutcome.STOPPED, seeder.stopBrowserSharing(row.infoHash))
        assertNull(seeder.browserSharing(row.infoHash))
        assertEquals(1, seeder.status(row.infoHash)?.trackers?.total)
    }

    /**
     * The WebTorrent signaling exchange (as bittorrent-tracker serves it) over TLS WebSockets:
     * announces carry offers, which go to the other peers of the swarm; answers go back by peer id.
     */
    private class SignalingService : AutoCloseable {
        private val socket: SSLServerSocket
        val announcers = CopyOnWriteArrayList<String>()
        val answersRelayed = java.util.concurrent.atomic.AtomicInteger()
        private val swarms = ConcurrentHashMap<String, ConcurrentHashMap<String, Peer>>()
        @Volatile private var open = true

        init {
            val keys = KeyStore.getInstance("PKCS12").apply { load(Base64.getDecoder().decode(TEST_ONLY_KEYSTORE).inputStream(), "changeit".toCharArray()) }
            val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(keys, "changeit".toCharArray()) }
            val context = SSLContext.getInstance("TLS").apply { init(factory.keyManagers, null, null) }
            socket = context.serverSocketFactory.createServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            Thread {
                while (open) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    Thread { serve(client) }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }

        val url = "wss://127.0.0.1:${socket.localPort}/announce"

        private inner class Peer(val socket: Socket) {
            private val out = socket.getOutputStream()
            @Synchronized fun send(text: String) {
                val body = text.toByteArray(Charsets.UTF_8)
                out.write(0x81)
                when {
                    body.size < 126 -> out.write(body.size)
                    body.size < 65_536 -> { out.write(126); out.write(body.size shr 8); out.write(body.size and 0xff) }
                    else -> { out.write(127); for (shift in 56 downTo 0 step 8) out.write((body.size.toLong() shr shift).toInt() and 0xff) }
                }
                out.write(body)
                out.flush()
            }
        }

        private fun serve(client: Socket) = client.use {
            val input = client.getInputStream().buffered()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append((input.read().takeIf { it >= 0 } ?: return).toChar())
            val key = head.lines().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            client.getOutputStream().apply {
                write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()); flush()
            }
            val peer = Peer(client)
            val message = java.io.ByteArrayOutputStream()
            while (open) {
                val first = input.read().takeIf { it >= 0 } ?: return
                val second = input.read().takeIf { it >= 0 } ?: return
                var length = (second and 0x7f).toLong()
                if (length == 126L) length = ((input.read() shl 8) or input.read()).toLong()
                else if (length == 127L) { length = 0; repeat(8) { length = (length shl 8) or input.read().toLong() } }
                val mask = if (second and 0x80 != 0) ByteArray(4) { input.read().toByte() } else null
                val data = ByteArray(length.toInt()).also { var at = 0; while (at < it.size) at += input.read(it, at, it.size - at) }
                if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (first and 0x0f) {
                    0x8 -> return
                    0x9 -> synchronized(peer) { client.getOutputStream().apply { write(0x8a); write(data.size); write(data); flush() } }
                    0x0, 0x1 -> {
                        message.write(data)
                        if (first and 0x80 != 0) { handle(peer, message.toString(Charsets.UTF_8)); message.reset() }
                    }
                }
            }
        }

        private fun handle(peer: Peer, text: String) {
            val json = JSONObject(text)
            if (json.optString("action") != "announce") return
            val hash = json.getString("info_hash")
            val id = json.getString("peer_id")
            val swarm = swarms.getOrPut(hash) { ConcurrentHashMap() }
            swarm[id] = peer
            announcers += id
            if (json.has("answer")) {
                val to = swarm[json.getString("to_peer_id")] ?: return
                to.send(JSONObject().put("action", "announce").put("answer", json.get("answer"))
                    .put("offer_id", json.get("offer_id")).put("peer_id", id).put("info_hash", hash).toString())
                answersRelayed.incrementAndGet()
                return
            }
            peer.send(JSONObject().put("action", "announce").put("interval", 120).put("info_hash", hash)
                .put("complete", 0).put("incomplete", swarm.size).toString())
            val offers = json.optJSONArray("offers") ?: return
            val others = swarm.filterKeys { it != id }.values.toList()
            for (i in 0 until minOf(offers.length(), others.size)) {
                val offer = offers.getJSONObject(i)
                others[i].send(JSONObject().put("action", "announce").put("offer", offer.get("offer"))
                    .put("offer_id", offer.get("offer_id")).put("peer_id", id).put("info_hash", hash).toString())
            }
        }

        override fun close() { open = false; socket.close() }
    }
}
