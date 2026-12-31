package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.rpc.ProxySignIn
import io.github.gamesbyian.chunks.rpc.ProxySignInLookup
import io.github.gamesbyian.chunks.rpc.ProxySignIns
import io.github.gamesbyian.chunks.storage.readBoundedRecord
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Only numeric CONNECT. Neither the system resolver nor a proxy DNS answer may substitute the origin. */
internal class WebProxyRoute private constructor(val endpoint: InetSocketAddress,
                                                 private val pins: Map<String, InetAddress>,
                                                 private val socks: Boolean,
                                                 private val overrides: Map<String, WebProxyRoute> = emptyMap()) {

    /** Choose by exact host before opening a socket. Different origins can share a pinned IP. */
    fun forHost(host: String): WebProxyRoute {
        val key = host.lowercase(Locale.ROOT)
        val address = pins[key] ?: throw UnknownHostException(tr("web_proxy_route.no_proxy_route_for_this_host",
            "No proxy route for this host"))
        return overrides[key] ?: if (pins.size == 1) this
        else WebProxyRoute(endpoint, mapOf(key to address), socks)
    }

    val protocol get() = if (socks) "SOCKS5" else tr("web_proxy_route.http_connect", "HTTP CONNECT")

    private val address = (if (socks) "socks5://" else "http://") + "${endpoint.address.hostAddress}:${endpoint.port}"

    /** Every proxy these hosts can use, as the exact address its sign-in is saved for. */
    val proxies: List<String> get() = (listOf(address) + overrides.values.map { it.address }).distinct()

    private fun signIn(): ProxySignIn? = when (val found = ProxySignIns.source.lookup(address)) {
        ProxySignInLookup.None -> null
        ProxySignInLookup.Unreadable -> throw IOException(tr("web_proxy_route.the_saved_proxy_sign_in_cannot_be",
            "The saved proxy sign-in cannot be read"))
        is ProxySignInLookup.Saved -> found.signIn
    }

    fun resolve(host: String): List<InetAddress> = listOf(pins[host.lowercase(Locale.ROOT)]
        ?: throw UnknownHostException(tr("web_proxy_route.no_proxy_route_for_this_host", "No proxy route for this host")))

    fun probe(port: Int = 443) {
        val origin = pins.values.first()
        PinnedTorrentSocketFactory(setOf(origin), port, forHost(pins.keys.first())).createSocket().use {
            it.connect(InetSocketAddress(origin, port), 5000)
        }
    }

    fun establish(socket: Socket, origin: InetSocketAddress, timeout: Int) {
        if (origin.address !in pins.values || origin.port !in 1..65535) throw IOException(tr("web_proxy_route.unlisted_origin",
            "Unlisted origin"))
        val destination = "${origin.address.hostAddress}:${origin.port}"
        val previous = socket.soTimeout
        val signIn = signIn()
        socket.soTimeout = if (timeout in 1..15000) timeout else 15000
        val deadline = System.nanoTime() + socket.soTimeout * 1_000_000L
        if (socks) {
            socksConnect(socket, origin, deadline, signIn)
            socket.soTimeout = previous
            return
        }
        val login = signIn?.let { "Proxy-Authorization: ${it.basic}\r\n" }.orEmpty()
        socket.getOutputStream().write("CONNECT $destination HTTP/1.1\r\nHost: $destination\r\n$login\r\n".toByteArray(Charsets.US_ASCII))
        val input = socket.getInputStream()
        val header = StringBuilder()
        repeat(4096) {
            if (System.nanoTime() > deadline) throw IOException(tr("web_proxy_route.proxy_timed_out", "Proxy timed out"))
            val byte = input.read()
            if (byte < 0) throw IOException(tr("web_proxy_route.incomplete_proxy_response", "Incomplete proxy response"))
            header.append(byte.toChar())
            if (header.endsWith("\r\n\r\n")) {
                val status = header.toString().substringBefore("\r\n")
                if (!status.matches(Regex("HTTP/1[.][01] 200( [ -~]*)?"))) throw IOException(tr("web_proxy_route.proxy_refused_tunnel",
                    "Proxy refused tunnel"))
                socket.soTimeout = previous
                return
            }
        }
        throw IOException(tr("web_proxy_route.proxy_response_too_large", "Proxy response too large"))
    }

    /** RFC 1928 CONNECT, with RFC 1929 when a sign-in is saved. No platform proxy selector or destination DNS. */
    private fun socksConnect(socket: Socket, origin: InetSocketAddress, deadline: Long, signIn: ProxySignIn?) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        fun octet(): Int {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw IOException(tr("web_proxy_route.proxy_timed_out", "Proxy timed out"))
            socket.soTimeout = (remaining / 1_000_000L).toInt().coerceAtLeast(1)
            return input.read().also { if (it < 0) throw IOException(tr("web_proxy_route.incomplete_socks_reply", "Incomplete SOCKS reply")) }
        }
        output.write(if (signIn == null) byteArrayOf(5, 1, 0) else byteArrayOf(5, 2, 0, 2))
        val method = if (octet() == 5) octet() else -1
        if (method == 2 && signIn != null) {
            val user = signIn.user.toByteArray()
            val password = signIn.password.toByteArray()
            output.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(password.size.toByte()) + password)
            if (octet() != 1 || octet() != 0) throw IOException(tr("web_proxy_route.the_proxy_refused_the_sign_in",
                "The proxy refused the sign-in"))
        } else if (method != 0) throw IOException(tr("web_proxy_route.the_socks5_proxy_needs_a_sign_in",
            "The SOCKS5 proxy needs a sign-in Chunks does not have"))
        val ip = origin.address.address
        if (ip.size != 4) throw IOException("IPv4 required")
        output.write(byteArrayOf(5, 1, 0, 1) + ip + byteArrayOf((origin.port ushr 8).toByte(), origin.port.toByte()))
        if (octet() != 5 || octet() != 0 || octet() != 0) throw IOException(tr("web_proxy_route.socks_tunnel_refused",
            "SOCKS tunnel refused"))
        // Consume exactly BND.ADDR and BND.PORT. These are opaque, never a replacement destination.
        val size = when (octet()) {
            1 -> 4
            3 -> octet().also { if (it == 0) throw IOException(tr("web_proxy_route.missing_bound_name", "Missing bound name")) }
            4 -> 16
            else -> throw IOException(tr("web_proxy_route.invalid_bound_address", "Invalid bound address"))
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

internal enum class WebTraffic(private val labelMessage: Message, val parent: WebTraffic? = null) {
    LINKS(message("web_proxy_route.added_links_and_manual_torrent_retrieval", "Added links and manual .torrent retrieval")), DISCOVERY(message("web_proxy_route.discovery_feeds", "Discovery feeds")),
    MEDIA(message("web_proxy_route.artwork_and_title_lookup", "Artwork and title lookup")), MANAGERS(message("common.media_managers", "Media managers")),
    DELIVERY(message("web_proxy_route.webdav_and_ftps", "WebDAV and FTPS")), SFTP(message("web_proxy_route.openssh_file_delivery", "OpenSSH file delivery")),
    INDEXERS(message("web_proxy_route.torznab_searches_including_imported_prowlarr_indexers",
        "Torznab searches, including imported Prowlarr indexers"), DISCOVERY),
    INTAKE(message("web_proxy_route.automatic_feed_torrent_retrieval", "Automatic feed .torrent retrieval"), LINKS),
    MONIT(message("web_proxy_route.monit_server_checks", "Monit server checks"), LINKS),
    PROWLARR(message("web_proxy_route.prowlarr_connection_and_import", "Prowlarr connection and import"), DISCOVERY),
    DAV_ATOM(message("web_proxy_route.webdav_atom_snapshot_upload_and_readback", "WebDAV Atom snapshot upload and readback"), DELIVERY),
    DAV_RELAY(message("web_proxy_route.webdav_destination_of_a_remote_file_copy", "WebDAV destination of a remote file copy"), DELIVERY),
    DAV_QUOTA(message("web_proxy_route.webdav_quota_in_server_tools", "WebDAV quota in server tools"), DELIVERY),
    PUBLISHING(message("web_proxy_route.release_listing_and_publishing", "Release listing and publishing"), DELIVERY),
    HOSTED_ATOM(message("web_proxy_route.anonymous_public_atom_verification", "Anonymous public Atom verification"), PUBLISHING),
    WATCH_FEEDS(message("web_proxy_route.scheduled_discovery_feed_checks", "Scheduled Discovery feed checks"), DISCOVERY),
    WATCH_INDEXERS(message("web_proxy_route.scheduled_torznab_searches", "Scheduled Torznab searches"), INDEXERS),
    INTAKE_FEEDS(message("web_proxy_route.automatic_intake_feed_checks", "Automatic intake feed checks"), DISCOVERY),
    WEBHOOKS(message("web_proxy_route.completion_webhooks", "Completion webhooks"), DELIVERY),
    PLEX(message("web_proxy_route.plex_library_scans_and_checks", "Plex library scans and checks"), MANAGERS),
    SONARR(message("common.sonarr", "Sonarr"), MANAGERS),
    RADARR(message("common.radarr", "Radarr"), MANAGERS),
    ARTWORK(message("web_proxy_route.artwork_downloads_and_custom_image_urls", "Artwork downloads and custom image URLs"), MEDIA),
    TMDB(message("web_proxy_route.tmdb_metadata", "TMDB metadata"), MEDIA),
    TVMAZE(message("web_proxy_route.tvmaze_metadata", "TVmaze metadata"), MEDIA),
    WIKIDATA(message("web_proxy_route.wikidata_and_wikimedia_commons_metadata", "Wikidata and Wikimedia Commons metadata"), MEDIA),
    ANILIST(message("web_proxy_route.anilist_metadata", "AniList metadata"), MEDIA),
    OPENLIBRARY(message("web_proxy_route.open_library_metadata", "Open Library metadata"), MEDIA),
    MUSICBRAINZ(message("web_proxy_route.musicbrainz_and_cover_art_archive_metadata", "MusicBrainz and Cover Art Archive metadata"), MEDIA);
    val label: String get() = labelMessage.text

    val supportsHostRoutes: Boolean get() = this == DISCOVERY || this == INTAKE || parent?.supportsHostRoutes == true
    fun parse(value: String) = WebProxyRoute.parse(value, supportsHostRoutes)

    @Volatile private var generation = 0L
    @Volatile private var failed = false
    private var parsed: Pair<String, WebProxyRoute>? = null

    @Synchronized fun raw(): String {
        val parent = directory ?: return ""
        val file = AtomicFile(File(parent, "web-route-$name"))
        if (java.nio.file.Files.notExists(file.baseFile.toPath()) &&
            java.nio.file.Files.notExists(File(file.baseFile.path + ".bak").toPath())) return ""
        val value = file.readBoundedRecord(MAX_STORED_BYTES).decodeToString(throwOnInvalidSequence = true)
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
        file.writeDurableRecord { it.write(value.ifEmpty { "DEFAULT" }.encodeToByteArray()) }
        failed = raw() != value
        !failed
    } catch (_: Exception) { false }

    /** Reopen the current record every time. Only reuse parsing for the same confirmed bytes. */
    @Synchronized private fun observedRoute(): WebProxyRoute? {
        val value = raw()
        if (value.isEmpty()) {
            parsed = null
            return null
        }
        parsed?.let { (seen, route) -> if (seen == value) return route }
        return parse(value).also { parsed = value to it }
    }

    fun lease(): Lease = Lease(this, generation, parent?.lease())

    class Lease(private val traffic: WebTraffic, private val revision: Long, private val inherited: Lease?) {
        fun belongsTo(traffic: WebTraffic): Boolean = this.traffic == traffic

        fun current(): Boolean = !traffic.failed && revision == traffic.generation && inherited?.current() != false
        fun route(): WebProxyRoute? = try {
            check(current())
            // No override inherits the parent. A malformed stored override still refuses the route.
            val route = traffic.observedRoute() ?: inherited?.route()
            check(current())
            route
        } catch (_: Exception) { throw UnknownHostException(tr("web_proxy_route.web_routing_unavailable", "Web routing unavailable")) }

        fun resolver(direct: (String) -> List<InetAddress>): (String) -> List<InetAddress> = { host ->
            route()?.resolve(host) ?: direct(host)
        }
    }

    companion object {
        private const val MAX_STORED_BYTES = 8192 * 4
        @Volatile private var directory: File? = null
        fun initialize(context: Context) { directory = context.noBackupFilesDir }
    }
}

internal fun managerHttp(kind: io.github.gamesbyian.chunks.media.MediaManagerKind) = managerHttp(when (kind) {
    io.github.gamesbyian.chunks.media.MediaManagerKind.SONARR -> WebTraffic.SONARR
    io.github.gamesbyian.chunks.media.MediaManagerKind.RADARR -> WebTraffic.RADARR
})

internal fun managerHttp(traffic: WebTraffic) = PinnedServiceHttp(
    use = HomeServices.Use.MEDIA, traffic = traffic)
