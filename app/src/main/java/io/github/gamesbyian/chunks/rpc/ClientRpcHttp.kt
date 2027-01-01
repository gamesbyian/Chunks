package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import io.github.gamesbyian.chunks.l10n.tr

/** A one-shot exact client request. Cancellation closes the socket and joins the worker before returning. */
internal object ClientRpcHttp {
    /** The server had ended a kept connection. Nothing was sent on it, so even a write may go on a new one. */
    private class ClosedBeforeUse : IOException("Connection closed before use")

    /** An HTTP/1.0 server ends the connection after its reply without having to say so. */
    private class EndsConnection { @Volatile var connection: Connection? = null }

    private val base = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val connection = chain.connection()
            if (connection != null && !kept.add(connection) && closedByServer(connection.socket())) {
                connection.socket().closeQuietly()
                throw ClosedBeforeUse()
            }
            val response = chain.proceed(chain.request())
            if (connection != null && response.protocol == Protocol.HTTP_1_0 &&
                !response.header("Connection").equals("keep-alive", ignoreCase = true))
                chain.request().tag(EndsConnection::class.java)?.connection = connection
            // OkHttp otherwise follows a 503 carrying Retry-After: 0.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()
    /** Connections that have carried a request. */
    private val kept: MutableSet<Connection> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val inFlightCount = AtomicInteger()
    val inFlight: Int get() = inFlightCount.get()

    private fun closedByServer(socket: Socket): Boolean = try {
        val timeout = socket.soTimeout
        try {
            socket.soTimeout = 1
            // Between requests there is nothing to read: an end, or a byte nobody asked for, makes it unusable.
            socket.getInputStream().read()
            true
        } finally { socket.soTimeout = timeout }
    } catch (_: SocketTimeoutException) { false } catch (_: IOException) { true }

    private fun Socket.closeQuietly() { try { close() } catch (_: IOException) { } }

    /** Sends one request, passing over kept connections that ended before it was sent. */
    private fun <T> send(first: Call, read: (Response) -> T, replaced: (Call) -> Unit): T {
        var call = first
        repeat(MAX_KEPT_CONNECTIONS) {
            try { return receive(call, read) } catch (_: ClosedBeforeUse) { call = call.clone().also(replaced) }
        }
        return receive(call, read)
    }

    private fun <T> receive(call: Call, read: (Response) -> T): T = try { call.execute().use(read) } finally {
        call.request().tag(EndsConnection::class.java)?.connection?.socket()?.closeQuietly()
    }

    /** More than OkHttp keeps idle for one server. */
    private const val MAX_KEPT_CONNECTIONS = 8

    suspend fun <T> exchange(
        endpoint: URI, account: String, method: String, payload: ByteArray?, contentType: MediaType?,
        requestHeaders: Map<String, String?>, timeoutMs: Long? = null, readTimeoutMs: Long? = null,
        beforeDispatch: (() -> Unit)? = null,
        read: (Response) -> T
    ): T {
        val owner = currentCoroutineContext()[RemoteWriteOwnerFence]
        val retired = CompletableDeferred<Unit>()
        try {
            return suspendCancellableCoroutine { reply ->
                val activeCall = AtomicReference<Call>()
                reply.invokeOnCancellation { activeCall.get()?.cancel() }
                try {
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                        val result = runCatching {
                            inFlightCount.incrementAndGet()
                            try {
                                if (!reply.isActive) throw CancellationException()
                                val call = prepare(endpoint, account, method, payload, contentType, requestHeaders, timeoutMs, readTimeoutMs,
                                    writes = beforeDispatch != null)
                                activeCall.set(call)
                                if (!reply.isActive) throw CancellationException()
                                owner?.ensureCurrent()
                                if (beforeDispatch != null) {
                                    beforeDispatch()
                                    // Writing a durable receipt may outlast the current client owner.
                                    if (!reply.isActive) throw CancellationException()
                                    owner?.ensureCurrent()
                                }
                                send(call, read) { next ->
                                    activeCall.set(next)
                                    if (!reply.isActive) throw CancellationException()
                                    owner?.ensureCurrent()
                                }
                            } finally {
                                inFlightCount.decrementAndGet()
                                retired.complete(Unit)
                            }
                        }
                        reply.resumeWith(result)
                    }
                } catch (failure: RejectedExecutionException) {
                    retired.complete(Unit)
                    reply.resumeWithException(failure)
                }
            }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { retired.await() }
            throw cancel
        }
    }

    private fun prepare(
        endpoint: URI, account: String, method: String, payload: ByteArray?, contentType: MediaType?,
        headers: Map<String, String?>, timeoutMs: Long?, readTimeoutMs: Long?, writes: Boolean
    ): Call {
        val url = URI(endpoint.toASCIIString()).toURL()
        val client = base.newBuilder()
            .readTimeout(readTimeoutMs ?: timeoutMs ?: clientReplyTimeoutMs(payload?.size ?: 0).toLong(), TimeUnit.MILLISECONDS)
            .apply {
                if (timeoutMs != null) {
                    connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                }
                // A server can still end a kept connection just as it is used. A GET may safely go again on a new one;
                // anything that could write is sent once.
                if (method == "GET" && payload == null && !writes) retryOnConnectionFailure(true)
                ClientTrusts.configure(this, url, account)
            }
            .build()
        val body = if (payload == null) null else object : RequestBody() {
            override fun contentType() = contentType
            override fun contentLength() = payload.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                sink.write(payload)
            }
        }
        val requestHeaders = Headers.Builder()
        headers.forEach { (name, value) ->
            if (value != null) {
                if (name.equals("Authorization", true) && value.startsWith("Digest ") && value.any { it > '~' }) {
                    // RFC 7616 allows UTF-8 in quoted challenge credentials.
                    // Keep control characters out of the raw HTTP header.
                    require(value.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
                        tr("rpc.client_rpc_http.invalid_rpc_authorization_header", "Invalid RPC authorization header")
                    }
                    requestHeaders.addUnsafeNonAscii(name, value)
                } else {
                    requestHeaders.add(name, value)
                }
            }
        }
        val request = okhttp3.Request.Builder().url(url).method(method, body)
            .headers(requestHeaders.build())
            .tag(EndsConnection::class.java, EndsConnection())
            .build()
        if (request.url.encodedPath != url.path || request.url.encodedQuery != url.query)
            throw IOException(tr("rpc.client_rpc_http.rpc_request_target_changed", "RPC request target changed"))
        return client.newCall(request)
    }
}
