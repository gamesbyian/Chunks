package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.model.LocalReachability
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A short-lived LAN invitation for exactly one public v1 seed. It only advertises that seed. The listener always binds the
 * reviewed LAN address; an [LanSeedTracker.Outside] address only works through port forwards the person made on the router.
 */
internal class LanSeedTracker private constructor(
    private val invitation: Invitation,
    private val listener: ServerSocket,
    private val allowed: () -> Boolean,
    private val elapsedMillis: () -> Long,
    val singleReply: Boolean,
    private val permitted: Set<Inet4Address>?
) : Closeable {
    /** What the person's own router forwards to this device: the address and ports that peers on the internet use. */
    data class Outside(val address: Inet4Address, val trackerPort: Int, val seedPort: Int) {
        init { require(isPublic(address) && trackerPort in 1..65535 && seedPort in 1..65535) }
        override fun toString() = "Outside address"
    }

    class Invitation internal constructor(
        val address: Inet4Address,
        private val prefixLength: Int,
        val trackerPort: Int,
        private val seedPort: Int,
        private val infoHash: String,
        private val token: String,
        val outside: Outside? = null,
        /** The outside link has its own token, so a link given out for the local network never works from the internet. */
        private val outsideToken: String? = null
    ) {
        private val path = "/announce/$token"
        private val outsidePath = outsideToken?.let { "/announce/$it" }
        val addressText: String get() = address.hostAddress.orEmpty()
        val announceUrl: String get() = outside?.let { "http://${it.address.hostAddress}:${it.trackerPort}$outsidePath" }
            ?: "http://$addressText:$trackerPort$path"
        val magnet: String get() = "magnet:?xt=urn:btih:$infoHash&tr=" + URLEncoder.encode(announceUrl, "UTF-8")

        /** A new invitation for the same seed and listener. Links made before it stop working. */
        fun from(outside: Outside) = Invitation(address, prefixLength, trackerPort, seedPort, infoHash, newToken(), outside, newToken())
        private val hashBytes = ByteArray(20) { infoHash.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        private val compactSeed = compact(address, seedPort)
        private val outsideSeed = outside?.let { compact(it.address, it.seedPort) }

        init {
            require(prefixLength in 1..30 && trackerPort in 1024..65535 && seedPort in 1..65535)
            require(token.length == 48 && (outside == null) == (outsideToken == null) && outsideToken?.length in listOf(null, 48))
        }

        /** Peers on the internet only with an outside address, and then only through its own link. */
        fun accepts(peer: Inet4Address) = permitsPeer(peer) || outside != null && isPublic(peer)

        fun permitsPeer(peer: Inet4Address): Boolean {
            if (address.isSiteLocalAddress != peer.isSiteLocalAddress || address.isLoopbackAddress != peer.isLoopbackAddress ||
                !address.isSiteLocalAddress && !address.isLoopbackAddress) return false
            val local = address.address
            val remote = peer.address
            return local.indices.all { index ->
                val bits = (prefixLength - index * 8).coerceIn(0, 8)
                val mask = (0xff shl (8 - bits)) and 0xff
                (local[index].toInt() and mask) == (remote[index].toInt() and mask)
            }
        }

        /** Never resolve a peer name or trust an address supplied in an announce. */
        fun peerList(input: String): Set<Inet4Address>? {
            if (input.length !in 1..160) return null
            val items = input.split(',')
            if (items.size !in 1..8) return null
            val peers = linkedSetOf<Inet4Address>()
            for (item in items) {
                val peer = ipv4(item) ?: return null
                if (peer == address || !permitsPeer(peer) || !peers.add(peer)) return null
            }
            return peers
        }

        internal fun announce(target: String, fromInternet: Boolean = false): Reply? {
            val requestPath = target.substringBefore('?')
            fun given(path: String?) = path != null &&
                MessageDigest.isEqual(path.toByteArray(Charsets.US_ASCII), requestPath.toByteArray(Charsets.US_ASCII))
            // Some routers show their own address instead of the peer's, so the link and not the source picks the seed address.
            val throughRouter = given(outsidePath)
            if (!throughRouter && (fromInternet || !given(path))) return null
            val parameters = LinkedHashMap<String, String>()
            for (field in target.substringAfter('?', "").split('&')) {
                val key = field.substringBefore('=')
                if (key in ANNOUNCE_FIELDS && parameters.put(key, field.substringAfter('=', "")) != null) return null
            }
            val hash = unescape(parameters["info_hash"]) ?: return null
            val peerId = unescape(parameters["peer_id"]) ?: return null
            val port = parameters["port"]?.toIntOrNull() ?: return null
            val event = parameters["event"]
            if (!MessageDigest.isEqual(hashBytes, hash) || peerId.size != 20 || port !in 1..65535 ||
                parameters["compact"] != "1" || event !in EVENTS) return null
            // No caller-supplied IP, port, or peer list is ever advertised. Stopping needs no discovery result.
            val offersSeed = event != "stopped" && parameters["numwant"] != "0"
            val body = Bencode.encode(mapOf("interval" to 30L, "min interval" to 15L,
                "peers" to if (!offersSeed) byteArrayOf() else if (throughRouter) requireNotNull(outsideSeed) else compactSeed))
            return Reply(body, offersSeed)
        }

        override fun toString() = "Local network tracker invitation"
    }

    internal class Reply(val body: ByteArray, val offersSeed: Boolean)

    private val closed = AtomicBoolean(false)
    private val activeLock = Any()
    @Volatile private var active: Socket? = null
    private val expiresAt = elapsedMillis() + LIFETIME_MS
    @Volatile var peerAnnounced = false
        private set

    @Volatile var spent = false
        private set

    /** A peer with an internet address got the seed address. Only this shows that the tracker is reachable from outside. */
    @Volatile var reachedFromInternet = false
        private set

    fun isRunning(): Boolean = !closed.get()

    fun remainingMillis(): Long = if (isRunning()) (expiresAt - elapsedMillis()).coerceAtLeast(0L) else 0L

    private fun authorized(): Boolean = isRunning() && elapsedMillis() < expiresAt &&
        runCatching(allowed).getOrDefault(false)

    private fun serve() {
        try {
            while (authorized()) {
                val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                socket.use { connection ->
                    synchronized(activeLock) {
                        if (closed.get()) return
                        active = connection
                    }
                    try {
                        val peer = connection.inetAddress as? Inet4Address
                        if (peer != null && invitation.accepts(peer) &&
                            (permitted == null || peer in permitted) && authorized()) respond(connection, isPublic(peer))
                    } catch (_: IOException) {
                        // One disconnected or slow peer does not affect availability for the next peer.
                    } finally {
                        synchronized(activeLock) { active = null }
                    }
                }
            }
        } catch (_: IOException) {
            // Closing or losing the listener ends this invitation. Never rebind it automatically.
        } finally {
            close()
        }
    }

    private fun respond(socket: Socket, fromInternet: Boolean) {
        val request = readRequest(socket) ?: return
        if (!authorized()) return
        val reply = invitation.announce(request, fromInternet)
        val body = reply?.body
        val status = if (body != null) "200 OK" else "404 Not Found"
        val out = socket.getOutputStream()
        out.write(("HTTP/1.1 $status\r\nContent-Type: text/plain\r\nCache-Control: no-store\r\n" +
            "Connection: close\r\nContent-Length: ${body?.size ?: 0}\r\n\r\n").toByteArray(Charsets.US_ASCII))
        if (reply != null && authorized()) {
            // The accept loop is serial. Even a partial write may disclose the endpoint.
            if (reply.offersSeed && singleReply) spent = true
            try {
                out.write(reply.body)
                out.flush()
                if (reply.offersSeed) {
                    if (fromInternet) reachedFromInternet = true
                    peerAnnounced = true
                }
            } finally {
                if (spent) close()
            }
        } else out.flush()
    }

    private fun readRequest(socket: Socket): String? {
        val input = BufferedInputStream(socket.getInputStream())
        socket.soTimeout = 500
        val deadline = elapsedMillis() + 1_500
        var remaining = 8_192
        fun readLine(): String? {
            val line = StringBuilder()
            while (remaining-- > 0 && elapsedMillis() < deadline) {
                val next = input.read()
                if (next == '\r'.code) return if (remaining-- > 0 && input.read() == '\n'.code) line.toString() else null
                if (next !in 32..126) return null
                line.append(next.toChar())
            }
            return null
        }
        val request = readLine()?.split(' ', limit = 4) ?: return null
        if (request.size != 3 || request[0] != "GET" || request[1].length > 2_048 ||
            request[2] !in HTTP_VERSIONS) return null
        while (true) {
            val header = readLine() ?: return null
            if (header.isEmpty()) return request[1]
            val name = header.substringBefore(':')
            if (header.length == name.length || name.equals("Transfer-Encoding", true) ||
                name.equals("Content-Length", true) && header.substringAfter(':').trim() != "0") return null
        }
    }

    override fun close() {
        synchronized(activeLock) {
            if (!closed.compareAndSet(false, true)) return
            runCatching { listener.close() }
            active?.let { runCatching { it.close() } }
        }
    }

    companion object {
        const val LIFETIME_MS = 15 * 60 * 1_000L
        private val ANNOUNCE_FIELDS = setOf("info_hash", "peer_id", "port", "compact", "event", "numwant")
        private val EVENTS = setOf(null, "started", "completed", "stopped")
        private val HTTP_VERSIONS = setOf("HTTP/1.0", "HTTP/1.1")
        private val random = SecureRandom()

        private fun newToken() = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        private fun compact(address: Inet4Address, port: Int) = address.address + byteArrayOf((port shr 8).toByte(), port.toByte())

        /** An address literal; no name is ever looked up. */
        fun ipv4(text: String): Inet4Address? {
            val parts = text.trim().split('.')
            if (parts.size != 4 || parts.any { !it.matches(Regex("0|[1-9][0-9]{0,2}")) || it.toInt() > 255 }) return null
            return java.net.InetAddress.getByAddress(ByteArray(4) { parts[it].toInt().toByte() }) as Inet4Address
        }

        fun isPublic(address: Inet4Address) = LocalReachability.addressKind(address.hostAddress.orEmpty()) ==
            LocalReachability.AddressKind.PUBLIC

        fun prepare(address: Inet4Address, prefixLength: Int, seedPort: Int, hash: String): Invitation {
            require(hash.matches(Regex("[0-9a-f]{40}")))
            val trackerPort = 49_152 + random.nextInt(16_384)
            return Invitation(address, prefixLength, trackerPort, seedPort, hash, newToken())
        }

        fun start(invitation: Invitation, allowed: () -> Boolean, elapsedMillis: () -> Long,
                  singleReply: Boolean = false, peerList: String? = null): LanSeedTracker? {
            if (peerList != null && invitation.outside != null) return null
            val permitted = if (peerList == null) null else invitation.peerList(peerList) ?: return null
            if (!runCatching(allowed).getOrDefault(false)) return null
            val listener = try { ServerSocket() } catch (_: IOException) { return null }
            return try {
                listener.soTimeout = 500
                listener.bind(InetSocketAddress(invitation.address, invitation.trackerPort), 8)
                check(allowed())
                LanSeedTracker(invitation, listener, allowed, elapsedMillis, singleReply, permitted).also { tracker ->
                    Thread(tracker::serve, "Chunks LAN tracker").apply { isDaemon = true }.start()
                }
            } catch (_: Exception) {
                runCatching { listener.close() }
                null
            }
        }

        /** BEP 3 binary query fields. A raw plus follows HTML query encoding. */
        private fun unescape(value: String?): ByteArray? {
            if (value == null || value.length !in 20..60) return null
            val bytes = ByteArray(20)
            var read = 0
            var written = 0
            while (read < value.length && written < bytes.size) {
                val char = value[read++]
                bytes[written++] = when {
                    char == '%' -> {
                        if (read + 2 > value.length) return null
                        val high = value[read++].digitToIntOrNull(16) ?: return null
                        val low = value[read++].digitToIntOrNull(16) ?: return null
                        ((high shl 4) or low).toByte()
                    }
                    char == '+' -> ' '.code.toByte()
                    else -> char.code.toByte()
                }
            }
            return bytes.takeIf { written == bytes.size && read == value.length }
        }
    }
}
