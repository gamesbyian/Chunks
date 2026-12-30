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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okio.BufferedSink

/**
 * One POST to the reviewed endpoint. On cancellation, close the OkHttp socket and keep
 * the caller's routing bracket or write lease until the worker has stopped. A body
 * already delivered to the server may still execute. This call is never replayed.
 */
internal object ClientJsonPost {
    const val FILE_SEARCH_REPLY_MAX = 4_194_304

    data class Reply(val status: Int, val body: String, val headers: Map<String, List<String>>)
    private val mediaType = "application/json".toMediaType()
    private val base = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()
    private val inFlightCount = AtomicInteger()
    val inFlight: Int get() = inFlightCount.get()

    suspend fun exchange(
        endpoint: URI, account: String, payload: ByteArray, searchBounded: Boolean,
        requestHeaders: Map<String, String?>, replyHeaders: List<String>, label: String,
    ): Reply {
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
                                val call = prepare(endpoint, account, payload, requestHeaders)
                                activeCall.set(call)
                                if (!reply.isActive) call.cancel()
                                readReply(call, searchBounded, replyHeaders, label)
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

    private fun prepare(endpoint: URI, account: String, payload: ByteArray, headers: Map<String, String?>): Call {
        val url = URI(endpoint.toASCIIString()).toURL()
        val client = base.newBuilder()
            .readTimeout(clientReplyTimeoutMs(payload.size).toLong(), TimeUnit.MILLISECONDS)
            .apply { ClientTrusts.configure(this, url, account) }
            .build()
        val body = object : RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength() = payload.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                sink.write(payload)
            }
        }
        val post = okhttp3.Request.Builder().url(url).post(body)
            .header("Accept", "application/json")
            // Every request uses the currently saved TLS and proxy choices.
            .header("Connection", "close")
            .apply { headers.forEach { (name, value) -> if (value != null) header(name, value) } }
            .build()
        if (post.url.encodedPath != url.path) throw IOException("RPC path changed")
        return client.newCall(post)
    }

    private fun readReply(call: Call, searchBounded: Boolean, replyHeaders: List<String>, label: String): Reply {
        try {
            call.execute().use { response ->
                val text = when {
                    !response.isSuccessful -> ""
                    searchBounded -> {
                        val bytes = response.body.byteStream().readAtMost(FILE_SEARCH_REPLY_MAX + 1)
                        if (bytes.size > FILE_SEARCH_REPLY_MAX) throw FileSearchLimitReached()
                        String(bytes, Charsets.UTF_8)
                    }
                    else -> response.body.byteStream().bufferedReader(Charsets.UTF_8).use { reader ->
                        val builder = StringBuilder()
                        val buffer = CharArray(4096)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            builder.append(buffer, 0, count)
                            if (builder.length > CLIENT_REPLY_MAX) throw IOException("$label reply too large")
                        }
                        builder.toString()
                    }
                }
                val headers = buildMap {
                    for (name in replyHeaders) {
                        val values = response.headers(name)
                        if (values.isNotEmpty()) put(name, values)
                    }
                }
                return Reply(response.code, text, headers)
            }
        } catch (limit: FileSearchLimitReached) {
            throw limit
        } catch (failure: IOException) {
            throw TransportFailure.wrap("$label RPC transport failed", failure)
        }
    }
}
