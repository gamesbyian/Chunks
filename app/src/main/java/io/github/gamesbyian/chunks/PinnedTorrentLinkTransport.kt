package io.github.gamesbyian.chunks

import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import io.github.gamesbyian.chunks.l10n.tr

internal interface TorrentLinkHop : AutoCloseable {
    val status: Int
    val contentLength: Long
    fun header(name: String): String?
    fun body(): InputStream
}

/** A response was received, but its body cannot be relied on. */
internal class IncompletePinnedBody(val exceedsLimit: Boolean = false) : IOException(tr("pinned_torrent_link_transport.incomplete_service_response",
    "Incomplete service response"))

internal fun TorrentLinkHop.readCompleteBody(maxBytes: Int, current: () -> Boolean): ByteArray? =
    try {
        requireCompleteBody(maxBytes, current)
    } catch (_: IncompletePinnedBody) {
        null
    }

/** One complete bounded body for an identified response. Status and representation belong to the caller. */
internal fun TorrentLinkHop.requireCompleteBody(maxBytes: Int, current: () -> Boolean): ByteArray {
    val declared = contentLength
    if (declared > maxBytes) throw IncompletePinnedBody(exceedsLimit = true)
    if (!current()) throw IncompletePinnedBody()
    if (declared >= 0) return body().use { it.readDeclaredBody(declared.toInt(), maxBytes, current) }

    val buffer = ByteArray(minOf(maxBytes, 8191) + 1)
    val output = ByteArrayOutputStream(minOf(maxBytes, buffer.size))
    body().use { input ->
        while (current()) {
            val remaining = maxBytes - output.size()
            val count = input.read(buffer, 0, minOf(buffer.size - 1, remaining) + 1)
            if (count < 0) {
                if (!current()) throw IncompletePinnedBody()
                return output.toByteArray()
            }
            if (count == 0) throw IncompletePinnedBody()
            if (count > remaining) throw IncompletePinnedBody(exceedsLimit = true)
            output.write(buffer, 0, count)
        }
    }
    throw IncompletePinnedBody()
}

private fun InputStream.readDeclaredBody(length: Int, maxBytes: Int, current: () -> Boolean): ByteArray {
    val bytes = ByteArray(length)
    var offset = 0
    while (offset < length) {
        if (!current()) throw IncompletePinnedBody()
        val requested = minOf(length - offset, 8192)
        val count = read(bytes, offset, requested)
        if (count !in 1..requested) throw IncompletePinnedBody()
        offset += count
    }
    if (!current()) throw IncompletePinnedBody()
    if (read() != -1) throw IncompletePinnedBody(exceedsLimit = length == maxBytes)
    if (!current()) throw IncompletePinnedBody()
    return bytes
}

internal fun interface TorrentLinkTransport {
    fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop

    /**
     * F01.18: the same request carrying one site's saved sign-in [headers]. A transport that cannot send them
     * refuses rather than fetching without them.
     */
    fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>): TorrentLinkHop =
        if (headers.isEmpty()) get(uri, addresses, timeoutMs) else throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                  current: () -> Boolean): TorrentLinkHop {
        if (!current()) throw TorrentLinkTransportRefusal(SOURCE_AUTHORITY_CHANGED)
        return getSigned(uri, addresses, timeoutMs, headers)
    }

    /**
     * F12.08: one signed JSON POST to a person-authorized service, on the same pinned route as
     * [getSigned]. Never retried or redirected. A transport without it refuses before connecting.
     */
    fun postJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                       body: ByteArray, current: () -> Boolean): TorrentLinkHop =
        throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    /** One signed JSON PATCH, with the same single-attempt and grant rules as [postJsonSigned]. */
    fun patchJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                        body: ByteArray, current: () -> Boolean): TorrentLinkHop =
        throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                             authorization: String, current: () -> Boolean): TorrentLinkHop = throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    fun inspectDavQuota(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                             authorization: String, current: () -> Boolean): TorrentLinkHop = throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    fun createDavObject(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                        bytes: ByteArray, progress: (Long) -> Unit = {}, current: () -> Boolean): TorrentLinkHop =
        throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    /** [createDavObject] for a file too large to hold: exactly [size] bytes of [source], with no overall deadline. */
    fun createDavStream(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String, size: Long,
                        source: InputStream, progress: (Long) -> Unit, range: DavRange? = null,
                        headers: Map<String, String> = emptyMap(), current: () -> Boolean): TorrentLinkHop =
        throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    /** One MKCOL, MOVE, DELETE or PROPFIND on an exact address, for a folder delivery. Never retried. */
    fun davCommand(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String, method: String,
                   headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop =
        throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    /** A signed read of a large body. Each step still times out; the whole transfer does not. */
    fun getSignedLarge(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                       current: () -> Boolean): TorrentLinkHop = getSigned(uri, addresses, timeoutMs, headers, current)
}

/** An upload that continues the caller's own file at [start] of [total] bytes, instead of creating one. */
internal data class DavRange(val start: Long, val total: Long)

internal class TorrentLinkTransportRefusal(val reason: String, val kind: Kind = Kind.OTHER) : IOException(reason) {
    enum class Kind { OTHER, LOCAL_NETWORK, PROXY }
}

internal val SOURCE_AUTHORITY_CHANGED: String get() = tr("pinned_torrent_link_transport.the_source_review_changed_before_the_connection",
    "The source review changed before the connection.")

private const val MAX_POST_BYTES = 16 * 1024
/** Largest file that delivery, retrieval and relay hold in memory. */
internal const val MAX_DAV_UPLOAD_BYTES = 8 * 1024 * 1024
/** Largest file a new delivery streams from this device and reads back. */
internal const val MAX_DAV_STREAM_BYTES = 64L * 1024 * 1024 * 1024
private const val LARGE_REPLY_MS = 180_000

/**
 * Only this user-authorized public-source transport uses OkHttp. DNS is pinned
 * per hop, TCP has an independent pre-connect guard, and default TLS validates
 * the original URL authority (never an IP substituted into the URL).
 * No proxy fallback, global cookie handler, redirects, response cache or
 * connection reuse across independent hops. Never log URI/exception details.
 */
internal class PinnedTorrentLinkTransport(
    private val proxies: (URI) -> List<Proxy> = { uri ->
        ProxySelector.getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)
    },
    private val beforeConnect: (InetSocketAddress) -> Unit = {},
    private val routeLease: WebTraffic.Lease? = null,
    private val homeUse: HomeServices.Use? = null,
    /** Test seam: sees each built request (headers included) just before it is sent. */
    private val observe: (Request) -> Unit = {}
) : TorrentLinkTransport {
    private companion object {
        // Share immutable HTTP defaults. Each call still owns an empty pool,
        // its exact pins, route socket factory and live admission interceptor.
        val base by lazy {
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .cookieJar(CookieJar.NO_COOKIES)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                // OkHttp may independently follow a 503 with Retry-After: 0.
                // The source-fetch contract reports Busy without a second GET.
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build()
                    else response
                }
                .build()
        }
    }

    override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = getSigned(uri, addresses, timeoutMs, emptyMap())

    override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>): TorrentLinkHop =
        exchange(uri, addresses, timeoutMs, headers)

    override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                           current: () -> Boolean): TorrentLinkHop = exchange(uri, addresses, timeoutMs, headers, null, current)

    override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                      authorization: String, current: () -> Boolean): TorrentLinkHop =
        exchange(uri, addresses, timeoutMs, mapOf("Authorization" to authorization, "Depth" to "0", "Accept" to "application/xml"), current = current) {
            method("PROPFIND", """<?xml version="1.0"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType()))
        }

    override fun inspectDavQuota(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                      authorization: String, current: () -> Boolean): TorrentLinkHop =
        exchange(uri, addresses, timeoutMs, mapOf("Authorization" to authorization, "Depth" to "0", "Accept" to "application/xml"), current = current) {
            method("PROPFIND", """<?xml version="1.0"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:quota-used-bytes/><D:quota-available-bytes/></D:prop></D:propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType()))
        }

    override fun createDavObject(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                 bytes: ByteArray, progress: (Long) -> Unit, current: () -> Boolean): TorrentLinkHop {
        if (bytes.size !in 1..MAX_DAV_UPLOAD_BYTES) throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        val body = object : RequestBody() {
            private val copy = bytes.copyOf()
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = copy.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                var written = 0
                while (written < copy.size) {
                    if (!current()) throw IOException(tr("common.delivery_review_expired", "Delivery review expired"))
                    val count = minOf(copy.size - written, 256 * 1024)
                    sink.write(copy, written, count)
                    written += count
                    progress(written.toLong())
                }
            }
        }
        return exchange(uri, addresses, timeoutMs, mapOf("Authorization" to authorization, "If-None-Match" to "*"),
            current = current) { put(body) }
    }

    override fun createDavStream(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                 size: Long, source: InputStream, progress: (Long) -> Unit,
                                 range: DavRange?, headers: Map<String, String>,
                                 current: () -> Boolean): TorrentLinkHop {
        if (size !in 0..MAX_DAV_STREAM_BYTES || range != null && (size == 0L || range.start !in 1..range.total - size))
            throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                val block = ByteArray(256 * 1024)
                var written = 0L
                while (written < size) {
                    if (!current()) throw IOException(tr("common.delivery_review_expired", "Delivery review expired"))
                    val count = source.read(block, 0, minOf(size - written, block.size.toLong()).toInt())
                    if (count <= 0) throw IOException(tr("pinned_torrent_link_transport.the_source_ended_early", "The source ended early"))
                    sink.write(block, 0, count)
                    written += count
                    progress(written)
                }
            }
        }
        // A server may take a while to store a large file before it answers.
        return exchange(uri, addresses, timeoutMs, headers + mapOf("Authorization" to authorization,
            if (range == null) "If-None-Match" to "*"
            else "Content-Range" to "bytes ${range.start}-${range.start + size - 1}/${range.total}"),
            current = current, replyMs = LARGE_REPLY_MS) { put(body) }
    }

    override fun davCommand(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                            method: String, headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop {
        val body = when (method) {
            "PROPFIND" -> ("""<?xml version="1.0"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/>""" +
                """<D:getcontentlength/></D:prop></D:propfind>""")
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
            "MKCOL", "MOVE", "DELETE" -> null
            else -> throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        }
        return exchange(uri, addresses, timeoutMs, mapOf("Authorization" to authorization) + headers,
            current = current) { method(method, body) }
    }

    override fun getSignedLarge(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                current: () -> Boolean): TorrentLinkHop =
        exchange(uri, addresses, timeoutMs, headers, current = current, replyMs = timeoutMs)

    override fun postJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                body: ByteArray, current: () -> Boolean): TorrentLinkHop {
        if (headers.isEmpty() || body.size > MAX_POST_BYTES) throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        return exchange(uri, addresses, timeoutMs, headers, body.copyOf(), current)
    }

    override fun patchJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                 body: ByteArray, current: () -> Boolean): TorrentLinkHop {
        if (headers.isEmpty() || body.size > MAX_POST_BYTES) throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        return exchange(uri, addresses, timeoutMs, headers, body.copyOf(), current, patch = true)
    }

    private fun exchange(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                         postBody: ByteArray? = null, current: (() -> Boolean)? = null,
                         patch: Boolean = false, replyMs: Int? = null,
                         dav: (Request.Builder.() -> Unit)? = null): TorrentLinkHop {
        fun requireCurrent() {
            if (current?.invoke() == false || routeLease?.current() == false) throw TorrentLinkTransportRefusal(SOURCE_AUTHORITY_CHANGED)
        }
        requireCurrent()
        val pins = addresses.toSet()
        val permitted = HomeServices.peerPermission(uri, homeUse)
        fun requirePermitted() {
            if (pins.isEmpty() || !pins.all(permitted))
                throw TorrentLinkTransportRefusal(TorrentLinkResult.LOCAL_NETWORK, TorrentLinkTransportRefusal.Kind.LOCAL_NETWORK)
        }
        requirePermitted()
        val proxyRoute = routeLease?.route()
        // A system PAC selector can observe the whole URL and perform DNS.
        val routes = try { if (proxyRoute == null) proxies(uri) else listOf(Proxy.NO_PROXY) } catch (_: Exception) {
            throw TorrentLinkTransportRefusal(TorrentLinkResult.PROXY, TorrentLinkTransportRefusal.Kind.PROXY)
        }
        if (routes.isEmpty() || routes.any { it.type() != Proxy.Type.DIRECT })
            throw TorrentLinkTransportRefusal(TorrentLinkResult.PROXY, TorrentLinkTransportRefusal.Kind.PROXY)
        if (uri.scheme.equals("http", ignoreCase = true)) {
            // Only an anonymous read may travel unencrypted: nothing signed, posted or uploaded.
            if (headers.isNotEmpty() || postBody != null || dav != null)
                throw TorrentLinkTransportRefusal(TorrentLinkResult.DOWNGRADE)
            return CleartextTorrentSource.get(uri, pins, proxyRoute, timeoutMs, beforeConnect, ::requireCurrent)
        }
        val ascii = URI(uri.toASCIIString())
        val url = ascii.toString().toHttpUrlOrNull()
            ?: throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        // Refuse ambiguous URL parsing or path/query normalization rather than
        // corrupt a signed request. IPv6 literals may have canonical spelling
        // changes, but their numeric socket address is independently pinned.
        val host = ascii.host?.removePrefix("[")?.removeSuffix("]")
            ?: throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        if (!url.isHttps || ascii.rawUserInfo != null ||
            (!host.contains(':') && !url.host.equals(host, ignoreCase = true)) ||
            url.port != (if (ascii.port == -1) 443 else ascii.port) ||
            url.encodedPath != ascii.rawPath.orEmpty().ifEmpty { "/" } ||
            url.encodedQuery != ascii.rawQuery)
            throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

        if (proxyRoute != null && proxyRoute.resolve(host).toSet() != pins)
            throw TorrentLinkTransportRefusal(TorrentLinkResult.PROXY, TorrentLinkTransportRefusal.Kind.PROXY)
        val pool = ConnectionPool(0, 1, TimeUnit.SECONDS)
        val client = base.newBuilder()
            .connectionPool(pool)
            .dns(Dns { requested ->
                if (!requested.equals(url.host, ignoreCase = true))
                    throw UnknownHostException(tr("pinned_torrent_link_transport.unexpected_source_host", "Unexpected source host"))
                pins.toList()
            })
            .socketFactory(PinnedTorrentSocketFactory(pins, url.port, proxyRoute?.forHost(host), permitted) { address ->
                requireCurrent()
                beforeConnect(address)
                requireCurrent()
            })
            .addNetworkInterceptor { chain ->
                requireCurrent()
                requirePermitted()
                chain.proceed(chain.request())
            }
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout((replyMs ?: timeoutMs).toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(if (replyMs == null) timeoutMs.toLong() * 2 else 0L, TimeUnit.MILLISECONDS)
            // A large upload also waits out a server that pauses while storing it.
            .apply { if (replyMs != null) writeTimeout(replyMs.toLong(), TimeUnit.MILLISECONDS) }
            .build()
        val request = Request.Builder().url(url)
            .header("Accept", "application/x-bittorrent, application/octet-stream;q=0.9, */*;q=0.1")
            .header("User-Agent", "Chunks")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .apply {
                if (dav != null) dav.invoke(this)
                else if (postBody == null) get()
                else {
                    val encoded = postBody.toRequestBody("application/json; charset=utf-8".toMediaType())
                    method(if (patch) "PATCH" else "POST", object : RequestBody() {
                        override fun contentType() = encoded.contentType()
                        override fun contentLength() = encoded.contentLength()
                        override fun isOneShot() = true
                        override fun writeTo(sink: BufferedSink) {
                            // Headers may already have crossed the boundary. A refusal here does
                            // not establish that the receiver saw no request.
                            if (current?.invoke() == false) throw IOException(tr("pinned_torrent_link_transport.request_authority_changed",
                                "Request authority changed"))
                            encoded.writeTo(sink)
                        }
                    })
                }
            }.build()
        observe(request)
        val response = try {
            requireCurrent()
            client.newCall(request).execute()
        } catch (error: Exception) {
            pool.evictAll()
            throw error
        }
        return object : TorrentLinkHop {
            override val status = response.code
            override val contentLength get() = response.body.contentLength()
            override fun header(name: String) = response.header(name)
            override fun body() = response.body.byteStream()
            override fun close() {
                try { response.close() } finally { pool.evictAll() }
            }
        }
    }
}

/**
 * O022: one anonymous GET of a plain-HTTP torrent source over the same pinned, guarded socket.
 * It is not OkHttp because the app's network security configuration keeps cleartext disabled for
 * every client, and that stays. HTTP/1.0 keeps the response unchunked; anything else is refused.
 */
internal object CleartextTorrentSource {
    private const val MAX_HEADER_BYTES = 16 * 1024

    fun get(uri: URI, pins: Set<InetAddress>, route: WebProxyRoute?, timeoutMs: Int,
            beforeConnect: (InetSocketAddress) -> Unit, requireCurrent: () -> Unit): TorrentLinkHop {
        fun unexpected(): Nothing = throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        val ascii = URI(uri.toASCIIString())
        val named = ascii.host ?: unexpected()
        val host = named.removePrefix("[").removeSuffix("]")
        val port = if (ascii.port == -1) 80 else ascii.port
        if (ascii.rawUserInfo != null || ascii.rawQuery != null) unexpected()
        val path = ascii.rawPath.orEmpty().ifEmpty { "/" }
        val address = pins.first()
        if (route != null && route.resolve(host).toSet() != pins)
            throw TorrentLinkTransportRefusal(TorrentLinkResult.PROXY, TorrentLinkTransportRefusal.Kind.PROXY)
        val socket = PinnedTorrentSocketFactory(pins, port, route?.forHost(host)) {
            requireCurrent(); beforeConnect(it); requireCurrent()
        }.createSocket()
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong() * 2)
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(address, port), timeoutMs)
            requireCurrent()
            socket.getOutputStream().apply {
                write(("GET $path HTTP/1.0\r\nHost: $named${if (port == 80) "" else ":$port"}\r\n" +
                    "Accept: application/x-bittorrent, application/octet-stream;q=0.9, */*;q=0.1\r\n" +
                    "Accept-Encoding: identity\r\nUser-Agent: Chunks\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII))
                flush()
            }
            val input = java.io.BufferedInputStream(socket.getInputStream())
            var headerBytes = 0
            fun line(): String {
                val out = StringBuilder()
                while (true) {
                    val byte = input.read()
                    if (byte < 0 || ++headerBytes > MAX_HEADER_BYTES || System.nanoTime() > deadline) unexpected()
                    if (byte == '\n'.code) return out.toString().removeSuffix("\r")
                    out.append(byte.toChar())
                }
            }
            val status = Regex("^HTTP/1\\.[01] ([0-9]{3})(?: .*)?$").find(line())?.groupValues?.get(1)?.toInt()
                ?: unexpected()
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val field = line()
                if (field.isEmpty()) break
                val colon = field.indexOf(':')
                if (colon < 1) unexpected()
                val name = field.substring(0, colon).lowercase(java.util.Locale.ROOT)
                val value = field.substring(colon + 1).trim()
                val earlier = headers.put(name, value)
                if (earlier != null && earlier != value && (name == "content-length" || name == "location")) unexpected()
            }
            if ("transfer-encoding" in headers ||
                headers["content-encoding"]?.equals("identity", ignoreCase = true) == false) unexpected()
            val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: unexpected() } ?: -1L
            val body = object : java.io.FilterInputStream(input) {
                private var left = length
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) < 1) -1 else one[0].toInt() and 0xFF
                }
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    requireCurrent()
                    if (System.nanoTime() > deadline) throw java.net.SocketTimeoutException()
                    if (left == 0L) return -1
                    val read = super.read(buffer, offset, if (left < 0) count else minOf(count.toLong(), left).toInt())
                    if (read < 0 && left > 0) throw IOException(tr("pinned_torrent_link_transport.source_ended_early", "Source ended early"))
                    if (read > 0 && left > 0) left -= read
                    return read
                }
            }
            return object : TorrentLinkHop {
                override val status = status
                override val contentLength = length
                override fun header(name: String) = headers[name.lowercase(java.util.Locale.ROOT)]
                override fun body(): InputStream = body
                override fun close() = socket.close()
            }
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }
}

/**
 * OkHttp uses the unconnected socket factory path. Guard the resolved address
 * and port BEFORE any TCP or TLS traffic. Explicit NO_PROXY also prevents a
 * platform SOCKS fallback. Any other factory overload is refused, not delegated.
 */
internal class PinnedTorrentSocketFactory(
    addresses: Set<InetAddress>,
    private val expectedPort: Int,
    private val route: WebProxyRoute? = null,
    private val permitted: (InetAddress) -> Boolean = TorrentLinkAddressPolicy::allowed,
    /** The port a connected socket says it has. TLS sessions are kept by it, and FTPS resumes one on another port. */
    private val namedPort: Int? = null,
    private val beforeConnect: (InetSocketAddress) -> Unit = {}
) : SocketFactory() {
    private val pins = addresses.toSet()
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun getPort(): Int = namedPort?.takeIf { isConnected } ?: super.getPort()
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val target = endpoint as? InetSocketAddress
            val peer = target?.address
            // Socket.port is zero before connect; compare the frozen route port,
            // never the inherited Java Socket.getPort() property.
            if (target == null || peer == null || target.port != expectedPort ||
                peer !in pins || !permitted(peer))
                throw TorrentLinkTransportRefusal(TorrentLinkResult.LOCAL_NETWORK, TorrentLinkTransportRefusal.Kind.LOCAL_NETWORK)
            beforeConnect(target)
            if (!permitted(peer)) throw TorrentLinkTransportRefusal(TorrentLinkResult.LOCAL_NETWORK, TorrentLinkTransportRefusal.Kind.LOCAL_NETWORK)
            val proxy = route
            if (proxy == null) super.connect(target, timeout)
            else {
                super.connect(proxy.endpoint, timeout)
                proxy.establish(this, target, timeout)
            }
        }
        override fun connect(endpoint: SocketAddress?) = connect(endpoint, 0)
    }
    private fun refused(): Nothing = throw TorrentLinkTransportRefusal(TorrentLinkResult.LOCAL_NETWORK, TorrentLinkTransportRefusal.Kind.LOCAL_NETWORK)
    override fun createSocket(host: String?, port: Int): Socket = refused()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = refused()
    override fun createSocket(host: InetAddress?, port: Int): Socket = refused()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = refused()
}
