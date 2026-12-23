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

internal interface TorrentLinkHop : AutoCloseable {
    val status: Int
    val contentLength: Long
    fun header(name: String): String?
    fun body(): InputStream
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
                       body: ByteArray): TorrentLinkHop = throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

    /** A mutation must keep checking the current grant through the final network boundary. */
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
}

internal class TorrentLinkTransportRefusal(val reason: String) : IOException(reason)

internal const val SOURCE_AUTHORITY_CHANGED = "The source review changed before the connection."

private const val MAX_POST_BYTES = 16 * 1024
internal const val MAX_DAV_UPLOAD_BYTES = 8 * 1024 * 1024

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
    /** Test seam: sees each built request (headers included) just before it is sent. */
    private val observe: (Request) -> Unit = {}
) : TorrentLinkTransport {
    private val base by lazy {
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

    override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = getSigned(uri, addresses, timeoutMs, emptyMap())

    override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>): TorrentLinkHop =
        exchange(uri, addresses, timeoutMs, headers)

    override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                           current: () -> Boolean): TorrentLinkHop = exchange(uri, addresses, timeoutMs, headers, null, current)

    override fun postJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                body: ByteArray): TorrentLinkHop {
        if (headers.isEmpty() || body.size > MAX_POST_BYTES) throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        return exchange(uri, addresses, timeoutMs, headers, body.copyOf())
    }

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
                    if (!current()) throw IOException("Delivery review expired")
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
                         patch: Boolean = false, dav: (Request.Builder.() -> Unit)? = null): TorrentLinkHop {
        fun requireCurrent() {
            if (current?.invoke() == false || routeLease?.current() == false) throw TorrentLinkTransportRefusal(SOURCE_AUTHORITY_CHANGED)
        }
        requireCurrent()
        val pins = addresses.toSet()
        if (pins.isEmpty() || !pins.all(TorrentLinkAddressPolicy::allowed))
            throw TorrentLinkTransportRefusal(TorrentLinkResult.LOCAL_NETWORK)
        val proxyRoute = routeLease?.route()
        // A system PAC selector can observe the whole URL and perform DNS.
        val routes = try { if (proxyRoute == null) proxies(uri) else listOf(Proxy.NO_PROXY) } catch (_: Exception) {
            throw TorrentLinkTransportRefusal(TorrentLinkResult.PROXY)
        }
        if (routes.isEmpty() || routes.any { it.type() != Proxy.Type.DIRECT })
            throw TorrentLinkTransportRefusal(TorrentLinkResult.PROXY)
        val ascii = URI(uri.toASCIIString())
        val url = ascii.toString().toHttpUrlOrNull()
            ?: throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        // Refuse ambiguous URL parsing or path/query normalization rather than
        // corrupt a signed request. IPv6 literals may have canonical spelling
        // changes, but their numeric socket address is independently pinned.
        val host = ascii.host?.removePrefix("[")?.removeSuffix("]")
            ?: throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        val plain = PlainTorrentLink.isPlain(ascii)
        // Nothing signed, posted or written ever leaves without encryption.
        if (plain && (headers.isNotEmpty() || postBody != null || dav != null || PlainTorrentLink.mayCarrySecret(ascii)))
            throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
        if (url.isHttps == plain || ascii.rawUserInfo != null ||
            (!host.contains(':') && !url.host.equals(host, ignoreCase = true)) ||
            url.port != (if (ascii.port == -1) (if (plain) 80 else 443) else ascii.port) ||
            url.encodedPath != ascii.rawPath.orEmpty().ifEmpty { "/" } ||
            url.encodedQuery != ascii.rawQuery)
            throw TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)

        if (proxyRoute != null && proxyRoute.resolve(host).toSet() != pins)
            throw TorrentLinkTransportRefusal(TorrentLinkResult.PROXY)
        val sockets = PinnedTorrentSocketFactory(pins, url.port, proxyRoute?.forHost(host)) { address ->
            requireCurrent()
            beforeConnect(address)
            requireCurrent()
        }
        if (plain) return PlainTorrentLink.get(ascii, pins.first(), sockets, timeoutMs, ::requireCurrent)
        val pool = ConnectionPool(0, 1, TimeUnit.SECONDS)
        val client = base.newBuilder()
            .connectionPool(pool)
            .dns(Dns { requested ->
                if (!requested.equals(url.host, ignoreCase = true))
                    throw UnknownHostException("Unexpected source host")
                pins.toList()
            })
            .socketFactory(sockets)
            .apply {
                if (current != null || routeLease != null) addNetworkInterceptor { chain ->
                    requireCurrent()
                    chain.proceed(chain.request())
                }
            }
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong() * 2, TimeUnit.MILLISECONDS)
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
                            if (current?.invoke() == false) throw IOException("Request authority changed")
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
 * OkHttp uses the unconnected socket factory path. Guard the resolved address
 * and port BEFORE any TCP or TLS traffic. Explicit NO_PROXY also prevents a
 * platform SOCKS fallback. Any other factory overload is refused, not delegated.
 */
internal class PinnedTorrentSocketFactory(
    addresses: Set<InetAddress>,
    private val expectedPort: Int,
    private val route: WebProxyRoute? = null,
    private val beforeConnect: (InetSocketAddress) -> Unit = {}
) : SocketFactory() {
    private val pins = addresses.toSet()
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val target = endpoint as? InetSocketAddress
            val peer = target?.address
            // Socket.port is zero before connect; compare the frozen route port,
            // never the inherited Java Socket.getPort() property.
            if (target == null || peer == null || target.port != expectedPort ||
                peer !in pins || !TorrentLinkAddressPolicy.allowed(peer))
                throw TorrentLinkTransportRefusal(TorrentLinkResult.LOCAL_NETWORK)
            beforeConnect(target)
            val proxy = route
            if (proxy == null) super.connect(target, timeout)
            else {
                super.connect(proxy.endpoint, timeout)
                proxy.establish(this, target, timeout)
            }
        }
        override fun connect(endpoint: SocketAddress?) = connect(endpoint, 0)
    }
    private fun refused(): Nothing = throw TorrentLinkTransportRefusal(TorrentLinkResult.LOCAL_NETWORK)
    override fun createSocket(host: String?, port: Int): Socket = refused()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = refused()
    override fun createSocket(host: InetAddress?, port: Int): Socket = refused()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = refused()
}
