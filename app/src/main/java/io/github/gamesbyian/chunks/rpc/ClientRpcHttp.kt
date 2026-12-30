package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URI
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
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/** A one-shot exact client request. Cancellation closes the socket and joins the worker before returning. */
internal object ClientRpcHttp {
    private val base = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp otherwise follows a 503 carrying Retry-After: 0.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()
    private val inFlightCount = AtomicInteger()
    val inFlight: Int get() = inFlightCount.get()

    suspend fun <T> exchange(
        endpoint: URI, account: String, method: String, payload: ByteArray?, contentType: MediaType?,
        requestHeaders: Map<String, String?>, timeoutMs: Long? = null, read: (Response) -> T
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
                                val call = prepare(endpoint, account, method, payload, contentType, requestHeaders, timeoutMs)
                                activeCall.set(call)
                                if (!reply.isActive) call.cancel()
                                owner?.ensureCurrent()
                                call.execute().use(read)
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
        headers: Map<String, String?>, timeoutMs: Long?
    ): Call {
        val url = URI(endpoint.toASCIIString()).toURL()
        val client = base.newBuilder()
            .readTimeout(timeoutMs ?: clientReplyTimeoutMs(payload?.size ?: 0).toLong(), TimeUnit.MILLISECONDS)
            .apply {
                if (timeoutMs != null) {
                    connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                }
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
        val request = okhttp3.Request.Builder().url(url).method(method, body)
            .apply { headers.forEach { (name, value) -> if (value != null) header(name, value) } }
            .build()
        if (request.url.encodedPath != url.path || request.url.encodedQuery != url.query)
            throw IOException("RPC request target changed")
        return client.newCall(request)
    }
}
