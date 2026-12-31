package io.github.gamesbyian.chunks

import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

private const val MAX_SERVICE_BODY_BYTES = 1024 * 1024

/** One bounded service request with no redirects. */
internal fun interface ServiceHttp {
    /** Status and body, or throws [IOException] with a person-readable message. */
    fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray>

    fun get(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> {
        if (!current()) throw ServiceRequestNotSent(SOURCE_AUTHORITY_CHANGED)
        return get(uri, headers)
    }

    /**
     * One signed JSON POST, never retried. [ServiceRequestNotSent] proves nothing left the
     * device; any other [IOException] means the request may have been received.
     */
    fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray, current: () -> Boolean): Pair<Int, ByteArray> =
        throw ServiceRequestNotSent(tr("service_http.this_service_connection_cannot_send_requests_nothing",
            "This service connection cannot send requests. Nothing was sent."))

    /**
     * One GET that asks the service to act (such as a Plex library scan), never retried. Like [postJson],
     * [ServiceRequestNotSent] proves nothing left the device; any other [IOException] means it may have been received.
     */
    fun sendGet(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> =
        throw ServiceRequestNotSent(tr("service_http.this_service_connection_cannot_send_requests_nothing",
            "This service connection cannot send requests. Nothing was sent."))
}

internal enum class ServiceHttpProblem { INVALID_ADDRESS, HOST_UNAVAILABLE, PRIVATE_ADDRESS, REPLY_TOO_LARGE }

internal open class ServiceHttpFailure(val problem: ServiceHttpProblem?, message: String? = null) : IOException(message)

/** The service request did not cross its write boundary. */
internal class ServiceRequestNotSent(message: String? = null, problem: ServiceHttpProblem? = null) :
    ServiceHttpFailure(problem, message)

/** HTTPS service requests use current Home Services consent and a pinned connection. */
internal class PinnedServiceHttp(
    resolve: ((String) -> List<InetAddress>)? = null,
    transport: TorrentLinkTransport? = null,
    private val timeoutMs: Int = 15_000,
    private val use: HomeServices.Use = HomeServices.Use.SOURCES,
    traffic: WebTraffic
) : ServiceHttp {
    private val route = defaultTorrentLinkRoute(traffic, use, resolve, transport)

    override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> = exchange(uri, headers, null)

    override fun get(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> =
        exchange(uri, headers, null, current)

    override fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray, current: () -> Boolean): Pair<Int, ByteArray> =
        exchange(uri, headers, body, current)

    override fun sendGet(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> =
        exchange(uri, headers, null, current, write = true)

    private fun exchange(uri: URI, headers: Map<String, String>, body: ByteArray?,
                         current: () -> Boolean = { true }, write: Boolean = body != null): Pair<Int, ByteArray> {
        // Every refusal before the transport connects proves the request was not sent.
        fun notSent(problem: ServiceHttpProblem? = null, message: String? = null): Nothing =
            if (write) throw ServiceRequestNotSent(message, problem) else throw ServiceHttpFailure(problem, message)
        if (!current()) notSent(message = SOURCE_AUTHORITY_CHANGED)
        val check = TorrentLinkCheck.inspect(uri.toString()) as? TorrentLinkCheck.Fetchable
            ?: notSent(ServiceHttpProblem.INVALID_ADDRESS)
        val host = check.uri.host ?: notSent(ServiceHttpProblem.INVALID_ADDRESS)
        val addresses = try { route.resolve(host) } catch (_: UnknownHostException) { notSent(ServiceHttpProblem.HOST_UNAVAILABLE) }
        if (!current()) notSent(message = SOURCE_AUTHORITY_CHANGED)
        if (addresses.isEmpty()) notSent(ServiceHttpProblem.HOST_UNAVAILABLE)
        if (!HomeServices.admits(check.uri, addresses, use)) notSent(ServiceHttpProblem.PRIVATE_ADDRESS)
        try {
            (if (body == null) route.transport.getSigned(check.uri, addresses, timeoutMs, headers, current)
                else route.transport.postJsonSigned(check.uri, addresses, timeoutMs, headers, body, current)).use { hop ->
                return hop.status to hop.requireCompleteBody(MAX_SERVICE_BODY_BYTES, current)
            }
        } catch (invalid: IncompletePinnedBody) {
            if (invalid.exceedsLimit) throw ServiceHttpFailure(ServiceHttpProblem.REPLY_TOO_LARGE)
            throw invalid
        } catch (refused: TorrentLinkTransportRefusal) { notSent(message = refused.reason) }
    }
}

/** `scheme://host[:port][/base]` without a trailing slash; no query, fragment or sign-in in the address. */
internal fun normalServiceBase(raw: String, allowHttp: Boolean = false): String? {
    val uri = try { URI(raw.trim()) } catch (_: Exception) { return null }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (!(scheme == "https" || (allowHttp && scheme == "http")) || uri.host.isNullOrEmpty() ||
        uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    val path = uri.rawPath.orEmpty().trimEnd('/')
    if (path.split('/').any { it == ".." || it == "." }) return null
    return "$scheme://${uri.host.lowercase(Locale.ROOT)}" + (if (uri.port == -1) "" else ":${uri.port}") + path
}
