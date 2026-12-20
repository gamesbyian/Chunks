package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.Locale

/** Only numeric CONNECT. Neither the system resolver nor a proxy DNS answer may substitute the origin. */
internal class WebProxyRoute private constructor(val endpoint: InetSocketAddress,
                                                 private val pins: Map<String, InetAddress>,
                                                 private val socks: Boolean,
                                                 private val overrides: Map<String, WebProxyRoute> = emptyMap()) {

    /** Choose by exact host before opening a socket. Different origins can share a pinned IP. */
    fun forHost(host: String): WebProxyRoute {
        val key = host.lowercase(Locale.ROOT)
        val address = pins[key] ?: throw UnknownHostException("No proxy route for this host")
        return overrides[key] ?: WebProxyRoute(endpoint, mapOf(key to address), socks)
    }

    val protocol get() = if (socks) "SOCKS5" else "HTTP CONNECT"

    fun resolve(host: String): List<InetAddress> = listOf(pins[host.lowercase(Locale.ROOT)]
        ?: throw UnknownHostException("No proxy route for this host"))

    fun probe(port: Int = 443) {
        val origin = pins.values.first()
        PinnedTorrentSocketFactory(setOf(origin), port, forHost(pins.keys.first())).createSocket().use {
            it.connect(InetSocketAddress(origin, port), 5000)
        }
    }

    fun establish(socket: Socket, origin: InetSocketAddress, timeout: Int) {
        if (origin.address !in pins.values || origin.port !in 1..65535) throw IOException("Unlisted origin")
        val destination = "${origin.address.hostAddress}:${origin.port}"
        val previous = socket.soTimeout
        socket.soTimeout = if (timeout in 1..15000) timeout else 15000
        val deadline = System.nanoTime() + socket.soTimeout * 1_000_000L
        if (socks) {
            socksConnect(socket, origin, deadline)
            socket.soTimeout = previous
            return
        }
        socket.getOutputStream().write("CONNECT $destination HTTP/1.1\r\nHost: $destination\r\n\r\n".toByteArray(Charsets.US_ASCII))
        val input = socket.getInputStream()
        val header = StringBuilder()
        repeat(4096) {
            if (System.nanoTime() > deadline) throw IOException("Proxy timed out")
            val byte = input.read()
            if (byte < 0) throw IOException("Incomplete proxy response")
            header.append(byte.toChar())
            if (header.endsWith("\r\n\r\n")) {
                val status = header.toString().substringBefore("\r\n")
                if (!status.matches(Regex("HTTP/1[.][01] 200( [ -~]*)?"))) throw IOException("Proxy refused tunnel")
                socket.soTimeout = previous
                return
            }
        }
        throw IOException("Proxy response too large")
    }

    /** RFC 1928 CONNECT. No platform proxy selector, destination DNS or sign-in negotiation. */
    private fun socksConnect(socket: Socket, origin: InetSocketAddress, deadline: Long) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        fun octet(): Int {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw IOException("Proxy timed out")
            socket.soTimeout = (remaining / 1_000_000L).toInt().coerceAtLeast(1)
            return input.read().also { if (it < 0) throw IOException("Incomplete SOCKS reply") }
        }
        output.write(byteArrayOf(5, 1, 0))
        if (octet() != 5 || octet() != 0) throw IOException("SOCKS5 requires a no-authentication proxy")
        val ip = origin.address.address
        if (ip.size != 4) throw IOException("IPv4 required")
        output.write(byteArrayOf(5, 1, 0, 1) + ip + byteArrayOf((origin.port ushr 8).toByte(), origin.port.toByte()))
        if (octet() != 5 || octet() != 0 || octet() != 0) throw IOException("SOCKS tunnel refused")
        // Consume exactly BND.ADDR and BND.PORT. These are opaque, never a replacement destination.
        val size = when (octet()) {
            1 -> 4
            3 -> octet().also { if (it == 0) throw IOException("Missing bound name") }
            4 -> 16
            else -> throw IOException("Invalid bound address")
        }
        repeat(size + 2) { octet() }
    }

    companion object {
        private fun ip(value: String): InetAddress {
            val octets = value.split('.')
            require(octets.size == 4)
            return InetAddress.getByAddress(octets.map {
                val n = it.toInt()
                require(n in 0..255 && n.toString() == it)
                n.toByte()
            }.toByteArray())
        }

        private fun endpoint(value: String): InetSocketAddress {
            val address = value.removePrefix("socks5://")
            val proxy = ip(address.substringBefore(':'))
            require(!proxy.isAnyLocalAddress && !proxy.isMulticastAddress)
            val port = address.substringAfter(':').toInt()
            require(port in 1..65535)
            return InetSocketAddress(proxy, port)
        }

        fun parse(value: String, hostRoutes: Boolean = false): WebProxyRoute {
            require(value.length in 1..8192)
            val lines = value.trim().lines()
            require(lines.size in 2..65)
            val socks = lines.first().startsWith("socks5://")
            val proxy = endpoint(lines.first())
            val overrides = mutableMapOf<String, WebProxyRoute>()
            val pins = mutableMapOf<String, InetAddress>()
            for (line in lines.drop(1)) {
                val host = line.substringBefore('=').trim().lowercase(Locale.ROOT)
                require(host.length in 1..253 && host.matches(Regex("[a-z0-9.-]+")) && host !in pins)
                val fields = line.substringAfter('=').trim().split(" via ")
                require(fields.size == 1 || (hostRoutes && fields.size == 2))
                val address = ip(fields.first())
                require(TorrentLinkAddressPolicy.allowed(address))
                pins[host] = address
                if (fields.size == 2) overrides[host] = WebProxyRoute(endpoint(fields.last()),
                    mapOf(host to address), fields.last().startsWith("socks5://"))
            }
            return WebProxyRoute(proxy, pins, socks, overrides)
        }
    }
}

internal enum class WebTraffic(val label: String, val parent: WebTraffic? = null) {
    LINKS("Added links and manual .torrent retrieval"), DISCOVERY("Discovery feeds"),
    MEDIA("Artwork and title lookup"), MANAGERS("Media managers"),
    DELIVERY("WebDAV"), SFTP("OpenSSH file delivery"),
    INDEXERS("Torznab searches, including imported Prowlarr indexers", DISCOVERY),
    INTAKE("Automatic feed .torrent retrieval", LINKS),
    MONIT("Monit server checks", LINKS),
    PROWLARR("Prowlarr connection and import", DISCOVERY),
    DAV_ATOM("WebDAV Atom snapshot upload and readback", DELIVERY),
    DAV_RELAY("WebDAV destination of a remote file copy", DELIVERY),
    DAV_QUOTA("WebDAV quota in server tools", DELIVERY),
    PUBLISHING("Release listing and publishing", DELIVERY),
    HOSTED_ATOM("Anonymous public Atom verification", PUBLISHING),
    WATCH_FEEDS("Scheduled Discovery feed checks", DISCOVERY),
    WATCH_INDEXERS("Scheduled Torznab searches", INDEXERS),
    INTAKE_FEEDS("Automatic intake feed checks", DISCOVERY),
    WEBHOOKS("Completion webhooks", DELIVERY),
    PLEX("Plex library scans and checks", MANAGERS),
    SONARR("Sonarr", MANAGERS),
    RADARR("Radarr", MANAGERS),
    ARTWORK("Artwork downloads and custom image URLs", MEDIA),
    TMDB("TMDB metadata", MEDIA),
    TVMAZE("TVmaze metadata", MEDIA),
    WIKIDATA("Wikidata and Wikimedia Commons metadata", MEDIA),
    ANILIST("AniList metadata", MEDIA),
    OPENLIBRARY("Open Library metadata", MEDIA),
    MUSICBRAINZ("MusicBrainz and Cover Art Archive metadata", MEDIA);

    val supportsHostRoutes: Boolean get() = this == DISCOVERY || this == INTAKE || parent?.supportsHostRoutes == true
    fun parse(value: String) = WebProxyRoute.parse(value, supportsHostRoutes)

    @Volatile private var generation = 0L
    @Volatile private var failed = false

    @Synchronized fun raw(): String {
        val parent = directory ?: return ""
        val file = AtomicFile(File(parent, "web-route-$name"))
        if (java.nio.file.Files.notExists(file.baseFile.toPath()) &&
            java.nio.file.Files.notExists(File(file.baseFile.path + ".bak").toPath())) return ""
        val value = file.openRead().bufferedReader().use { it.readText() }
        if (value == "DEFAULT") return ""
        require(value.isNotBlank())
        return value
    }

    @Synchronized fun save(expected: String, value: String): Boolean = try {
        require(expected == raw())
        if (value.isNotEmpty()) parse(value)
        val file = AtomicFile(File(requireNotNull(directory), "web-route-$name"))
        generation++
        failed = true
        val stream = file.startWrite()
        try {
            stream.write(value.ifEmpty { "DEFAULT" }.toByteArray())
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        failed = raw() != value
        !failed
    } catch (_: Exception) { false }

    fun lease(): Lease = Lease(this, generation, parent?.lease())

    class Lease(private val traffic: WebTraffic, private val revision: Long, private val inherited: Lease?) {
        fun current(): Boolean = !traffic.failed && revision == traffic.generation && inherited?.current() != false
        fun route(): WebProxyRoute? = try {
            val raw = traffic.raw()
            check(current())
            // No override means the pre-upgrade route still owns this traffic. Never let a
            // malformed override or a changed parent fall back to a direct connection.
            val route = if (raw.isEmpty()) inherited?.route() else traffic.parse(raw)
            check(current())
            route
        } catch (_: Exception) { throw UnknownHostException("Web routing unavailable") }

        fun resolver(direct: (String) -> List<InetAddress>): (String) -> List<InetAddress> = { host ->
            route()?.resolve(host) ?: direct(host)
        }
    }

    companion object {
        @Volatile private var directory: File? = null
        fun initialize(context: Context) { directory = context.noBackupFilesDir }
    }
}

internal fun managerHttp(kind: io.github.gamesbyian.chunks.media.MediaManagerKind) = managerHttp(when (kind) {
    io.github.gamesbyian.chunks.media.MediaManagerKind.SONARR -> WebTraffic.SONARR
    io.github.gamesbyian.chunks.media.MediaManagerKind.RADARR -> WebTraffic.RADARR
})

internal fun managerHttp(traffic: WebTraffic) = io.github.gamesbyian.chunks.discovery.PinnedServiceHttp(
    defaultTorrentLinkResolver(traffic), defaultTorrentLinkTransport(traffic))
