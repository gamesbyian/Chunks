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
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only torrent inventory on an explicitly selected Deluge daemon.
 *
 * Deluge's authenticated Web UI may have multiple registered daemons. Web
 * login is insufficient to grant any torrent operation: inspect() confirms a
 * known host ID and its status before connecting this isolated web session
 * to that exact daemon. web.connect changes only this WebUI session's daemon,
 * never the torrent inventory. No Add/Start/Stop/Remove methods are exposed.
 */
internal class DelugeReadOnlyRpc(
    credentials: RemoteCredentials,
    private val daemonHostId: String,
    private val wire: Wire = HttpWire,
    private val routing: DelugeRoutingOwner = DelugeRoutingOwner.forEndpoint(
        validateEndpoint(credentials.endpoint))
) {
    private val auth = credentials
    private val endpoint = validateEndpoint(credentials.endpoint)

    init {
        require(daemonHostId.matches(Regex("[A-Za-z0-9._:-]{1,128}"))) {
            "A valid explicit Deluge daemon ID is required"
        }
    }

    internal class Request(val endpoint: URI, val body: ByteArray, val sessionCookie: String?,
                           val searchBounded: Boolean = false) {
        override fun toString(): String = "Deluge RPC request (<redacted>)"
    }

    internal data class Response(
        val status: Int, val body: String,
        val headers: Map<String, List<String>> = emptyMap()
    ) {
        fun header(name: String): List<String> =
            headers.entries.filter { it.key.equals(name, true) }.flatMap { it.value }
    }

    internal fun interface Wire {
        suspend fun exchange(request: Request): Response
    }

    internal data class Torrent(
        val hash: String, val name: String, val state: String,
        val totalSizeBytes: Long?, val completedBytes: Long?,
        val downloadBytesPerSecond: Long?, val uploadBytesPerSecond: Long?,
        /** Daemon-reported only, never a verified client-side Place. */
        val reportedSavePath: String?,
        /** F08.11, optional: an odd or missing value is unknown, never an inventory failure. */
        val swarm: io.github.gamesbyian.chunks.model.SwarmHealthFacts? = null,
        /** Optional display facts. Unknown when absent or odd, never an inventory failure. */
        val ratioThousandths: Long? = null,
        val addedAtEpochMillis: Long? = null,
        val finishedAtEpochMillis: Long? = null,
        /** Deluge's own count for wanted files. */
        val remainingWantedBytes: Long? = null,
        /** The Label plugin's label. Null while that plugin is off. */
        val labels: List<String>? = null,
        val uploadedBytes: Long? = null, val lastActiveAtEpochMillis: Long? = null,
        /** One-based. */
        val queuePlace: Int? = null
    )

    internal data class Snapshot(
        val selectedDaemonId: String, val daemonVersion: String,
        val torrents: List<Torrent>
    )

    /**
     * One bind/read/post-check bracket, serialized with every other Chunks caller of the same Web UI
     * through [DelugeRoutingOwner] (#2072). The owner is local serialization, not server atomicity.
     */
    suspend fun inspect(): Snapshot = routing.bracket(daemonHostId) { inspectBracketed() }

    private suspend fun inspectBracketed(): Snapshot = withContext(Dispatchers.IO) {
        require(auth.password.isNotEmpty()) { "Deluge web password is required" }
        val (authenticated, cookie) = login()
        if (!authenticated) throw IOException("Deluge Web UI login refused")
        val hostList = rpc("web.get_hosts", JSONArray(), 2, cookie) as? JSONArray
            ?: throw IOException("Deluge did not return a host list")
        if (hostList.length() > 1000) throw IOException("Deluge host list exceeds safety limit")
        val matches = (0 until hostList.length()).count { index ->
            val host = hostList.opt(index) as? JSONArray
                ?: throw IOException("Malformed Deluge host list")
            host.length() >= 4 && host.opt(0) == daemonHostId
        }
        if (matches != 1) throw IOException("Deluge daemon ID is missing or ambiguous")
        val status = rpc("web.get_host_status", JSONArray().put(daemonHostId), 3, cookie)
            as? JSONArray ?: throw IOException("Deluge daemon status unavailable")
        if (status.length() < 3 || status.opt(0) != daemonHostId ||
            status.opt(1) !is String || (status.opt(1) as String).lowercase() !in
            setOf("online", "connected")) throw IOException("Selected Deluge daemon is unavailable")
        val version = status.opt(2) as? String
            ?: throw IOException("Deluge daemon version unavailable")
        if (version.length !in 1..128 || version.any { it.isISOControl() }) {
            throw IOException("Invalid Deluge daemon version")
        }

        // The only non-accessor selects a verified daemon in the Web UI's
        // shared slot. The cookie authenticates the request, not the slot.
        // When the slot is ALREADY bound to this exact daemon, never reconnect:
        // web.connect re-establishes the daemon connection, so every periodic
        // inventory read would break another Chunks session's read or write
        // that is mid-bracket on the same Web UI (#2109). DelugeClient already
        // follows this rule; the daemon's own method list proves capability.
        val alreadyBound = (status.opt(1) as String).equals("connected", ignoreCase = true)
        val supported = (if (alreadyBound) rpc("daemon.get_method_list", JSONArray(), 4, cookie)
            else rpc("web.connect", JSONArray().put(daemonHostId), 4, cookie)) as? JSONArray
            ?: throw IOException("Selected Deluge daemon refused connection")
        // Both return *daemon* methods (get_method_list may omit the "core."
        // prefix); web.update_ui itself is a WebUI-side aggregator and never
        // proves the selected daemon supports full-inventory reads. No
        // arbitrary nonempty method list is enough.
        if (supported.length() > 5000 || !(0 until supported.length()).any {
                val method = supported.opt(it) as? String
                // Only the daemon's own method list may omit the prefix.
                method == "core.get_torrents_status" || (alreadyBound && method == "get_torrents_status")
            }) {
            throw IOException("Selected Deluge daemon lacks inventory capability")
        }
        val bound = rpc("web.get_host_status", JSONArray().put(daemonHostId), 5, cookie) as? JSONArray
            ?: throw IOException("Deluge active daemon status unavailable")
        if (bound.opt(0) != daemonHostId ||
            !(bound.opt(1) as? String).equals("connected", ignoreCase = true)) {
            throw IOException("Deluge Web UI is not connected to the selected daemon")
        }
        // Only Chunks' own web.connect counts as where Chunks left the slot; an observation does not.
        if (!alreadyBound) routing.noteBound(daemonHostId)
        val keys = JSONArray(listOf(
            "name", "state", "total_size", "total_done",
            "download_payload_rate", "upload_payload_rate", "save_path",
            // F08.11, optional. total_seeds/total_peers are not read: Deluge falls back from
            // the tracker scrape to its own known-address list, so their meaning is ambiguous.
            // distributed_copies is not read either: real Deluge 2 reports 0 for a job it seeds,
            // where libtorrent itself reports "not computed".
            "num_seeds", "num_peers", "ratio", "time_added", "completed_time", "total_remaining",
            "total_uploaded", "time_since_transfer", "queue",
            // Absent, without an error, while the Label plugin is off.
            "label"
        ))
        val update = rpc("web.update_ui", JSONArray().put(keys).put(JSONObject()), 6, cookie)
            as? JSONObject ?: throw IOException("Deluge inventory unavailable")
        val transfers = update.opt("torrents") as? JSONObject
            ?: throw IOException("Deluge inventory is not complete")
        val names = transfers.keys().asSequence().toList()
        if (names.size > 50_000) throw IOException("Deluge inventory exceeds safety limit")
        val seen = HashSet<String>()
        val torrents = names.map { rawHash ->
            val hash = rawHash.lowercase()
            if (!HASH.matches(hash) || !seen.add(hash)) {
                throw IOException("Ambiguous Deluge torrent identity")
            }
            val entry = transfers.opt(rawHash) as? JSONObject
                ?: throw IOException("Invalid Deluge inventory entry")
            Torrent(
                hash = hash,
                name = requiredText(entry, "name", 2048),
                state = requiredText(entry, "state", 128),
                totalSizeBytes = number(entry, "total_size"),
                completedBytes = number(entry, "total_done"),
                downloadBytesPerSecond = number(entry, "download_payload_rate"),
                uploadBytesPerSecond = number(entry, "upload_payload_rate"),
                reportedSavePath = optionalText(entry, "save_path", 4096),
                swarm = swarm(entry),
                ratioThousandths = io.github.gamesbyian.chunks.model.ReportedTransferFacts.ratioThousandths(entry.opt("ratio")),
                addedAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(entry.opt("time_added")),
                finishedAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(entry.opt("completed_time")),
                uploadedBytes = io.github.gamesbyian.chunks.model.ReportedTransferFacts.counter(entry.opt("total_uploaded")),
                lastActiveAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.momentsAgo(entry.opt("time_since_transfer"), System.currentTimeMillis()),
                queuePlace = io.github.gamesbyian.chunks.model.ReportedTransferFacts.queuePlace(entry.opt("queue"), first = 0),
                remainingWantedBytes = (entry.opt("total_remaining") as? Number)?.toString()?.toLongOrNull()?.takeIf { it >= 0 },
                labels = io.github.gamesbyian.chunks.model.ReportedTransferFacts.labels(entry.opt("label"))
            )
        }
        // The Web UI's daemon slot is shared and the JSON call carries no host ID. Confirm the
        // selected daemon was still the bound one after the read, or the rows may belong to another.
        val after = rpc("web.get_host_status", JSONArray().put(daemonHostId), 7, cookie) as? JSONArray
            ?: throw IOException("Deluge active daemon status unavailable")
        if (after.opt(0) != daemonHostId || !(after.opt(1) as? String).equals("connected", ignoreCase = true)) {
            throw IOException("Deluge Web UI stopped being connected to the selected daemon during the read")
        }
        Snapshot(daemonHostId, version, torrents)
    }

    /**
     * Read-only discovery of the daemon host IDs registered in this Web UI.
     * Selection remains explicit: callers may adopt an ID automatically only
     * when exactly one daemon is registered, never by picking among several.
     */
    suspend fun registeredDaemonIds(): List<String> = withContext(Dispatchers.IO) {
        require(auth.password.isNotEmpty()) { "Deluge web password is required" }
        val (authenticated, cookie) = login()
        if (!authenticated) throw IOException("Deluge Web UI login refused")
        val hostList = rpc("web.get_hosts", JSONArray(), 2, cookie) as? JSONArray
            ?: throw IOException("Deluge did not return a host list")
        if (hostList.length() > 1000) throw IOException("Deluge host list exceeds safety limit")
        (0 until hostList.length()).map { index ->
            val host = hostList.opt(index) as? JSONArray
                ?: throw IOException("Malformed Deluge host list")
            (host.opt(0) as? String)?.takeIf { DAEMON_ID.matches(it) }
                ?: throw IOException("Malformed Deluge host identity")
        }
    }

    /** Authenticated web session cookie is scoped to this endpoint, never global. */
    private suspend fun login(): Pair<Boolean, String> {
        val result = call("auth.login", JSONArray().put(auth.password), 1, null)
        if (result.status != 200) throw IOException("Deluge Web UI login refused (HTTP ${result.status})")
        val json = decode(result.body, 1)
        if (json.opt("result") != true) throw IOException("Deluge Web UI login refused (password rejected)")
        val sid = result.header("Set-Cookie").mapNotNull { value ->
            value.substringBefore(';').trim().takeIf { it.startsWith("_session_id=") }
                ?.removePrefix("_session_id=")
        }
        if (sid.size != 1 || !SESSION.matches(sid.single())) {
            throw IOException("Deluge Web UI session cookie unavailable")
        }
        return true to "_session_id=" + sid.single()
    }

    private suspend fun rpc(name: String, args: JSONArray, id: Int, cookie: String): Any? {
        val response = call(name, args, id, cookie)
        if (response.status != 200) {
            throw if (response.status in 100..599) RpcHttpStatusException(response.status)
            else IOException("Invalid Deluge HTTP response")
        }
        return decode(response.body, id, inventory = name == "web.update_ui").opt("result")
    }

    private fun decode(text: String, id: Int, inventory: Boolean = false): JSONObject {
        val obj = try {
            if (inventory) JSONObject(text) else ExactRpcJson.objectBody(text)
        } catch (_: Exception) {
            throw IOException("Malformed Deluge JSON-RPC reply")
        }
        if (exactWireInteger(obj.opt("id")) != id.toLong() ||
            obj.opt("error") != null && !obj.isNull("error") ||
            !obj.has("result")) throw IOException("Deluge RPC result failed validation")
        return obj
    }

    private suspend fun call(name: String, args: JSONArray, id: Int, cookie: String?): Response {
        val body = JSONObject().put("method", name).put("params", args)
            .put("id", id).toString().toByteArray(Charsets.UTF_8)
        val response = wire.exchange(Request(endpoint, body, cookie))
        if (response.body.length > CLIENT_REPLY_MAX) throw IOException("Deluge reply too large")
        return response
    }

    private fun requiredText(row: JSONObject, key: String, max: Int): String =
        optionalText(row, key, max)?.takeIf { it.isNotBlank() }
            ?: throw IOException("Missing Deluge inventory text")

    private fun optionalText(row: JSONObject, key: String, max: Int): String? {
        if (!row.has(key) || row.isNull(key)) return null
        val value = row.opt(key) as? String
            ?: throw IOException("Invalid Deluge inventory text")
        if (value.length > max || value.any { it.isISOControl() })
            throw IOException("Invalid Deluge inventory text")
        return value
    }

    private fun swarm(entry: JSONObject): io.github.gamesbyian.chunks.model.SwarmHealthFacts? {
        val facts = io.github.gamesbyian.chunks.model.SwarmHealthFacts
        // Deluge's num_peers excludes the connected seeds counted in num_seeds.
        val seeds = facts.count(entry.opt("num_seeds"))
        val others = facts.count(entry.opt("num_peers"))
        return facts.remote("Deluge", if (seeds != null && others != null) seeds + others else null, seeds, null, null, null)
    }

    private fun number(row: JSONObject, key: String): Long? {
        if (!row.has(key) || row.isNull(key)) return null
        val value = row.opt(key) as? Number
            ?: throw IOException("Invalid Deluge inventory counter")
        return value.toString().toLongOrNull()?.takeIf { it >= 0 }
            ?: throw IOException("Invalid Deluge inventory counter")
    }

    internal companion object {
        const val MAX_BODY = 4_194_304
        val HASH = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
        val DAEMON_ID = Regex("[A-Za-z0-9._:-]{1,128}")
        val SESSION = Regex("[A-Za-z0-9._~%-]{8,256}")
        val ESCAPED = Regex("(?i)%(?:25)*(?:2f|5c|0[0-9a-f]|1[0-9a-f]|7f)")
        val DOT = Regex("(?i)(?:^|/)(?:\\.|%(?:25)*2e){1,2}(?:/|$)")

        fun validateEndpoint(raw: String): URI {
            val uri = try { URI(raw) } catch (_: Exception) {
                throw IllegalArgumentException("Invalid Deluge JSON endpoint")
            }
            val loopback = uri.host in setOf("localhost", "127.0.0.1", "::1", "[::1]")
            require(uri.scheme.equals("https", true) ||
                (uri.scheme.equals("http", true) && loopback)) {
                "Deluge requires HTTPS except on loopback"
            }
            val path = uri.rawPath.orEmpty()
            require(!uri.host.isNullOrBlank() && uri.userInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null &&
                path.endsWith("/json") && path.length in 5..2048 &&
                !ESCAPED.containsMatchIn(path) && !DOT.containsMatchIn(path)) {
                "Invalid or ambiguous Deluge JSON endpoint"
            }
            return uri
        }
    }

    /**
     * One POST to the reviewed endpoint. On cancellation, close the OkHttp socket and keep
     * the daemon owner's bracket until the worker has stopped sending or reading. A body
     * already delivered to the server may still execute. This call is never replayed.
     */
    internal object HttpWire : Wire {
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

        override suspend fun exchange(request: Request): Response {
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
                                    val call = prepare(request)
                                    activeCall.set(call)
                                    if (!reply.isActive) call.cancel()
                                    readReply(call, request.searchBounded)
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

        private fun prepare(request: Request): Call {
            val url = URI(request.endpoint.toASCIIString()).toURL()
            val client = base.newBuilder()
                .readTimeout(clientReplyTimeoutMs(request.body.size).toLong(), TimeUnit.MILLISECONDS)
                .apply { ClientTrusts.configure(this, url, "") }
                .build()
            val body = object : RequestBody() {
                override fun contentType() = mediaType
                override fun contentLength() = request.body.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    sink.write(request.body)
                }
            }
            val post = okhttp3.Request.Builder().url(url).post(body)
                .header("Accept", "application/json")
                // Every request uses the currently saved TLS and proxy choices.
                .header("Connection", "close")
                .apply { request.sessionCookie?.let { header("Cookie", it) } }
                .build()
            if (post.url.encodedPath != url.path) throw IOException("Deluge RPC path changed")
            return client.newCall(post)
        }

        private fun readReply(call: Call, searchBounded: Boolean): Response {
            try {
                call.execute().use { response ->
                    val text = when {
                        !response.isSuccessful -> ""
                        searchBounded -> {
                            val bytes = response.body.byteStream().readAtMost(MAX_BODY + 1)
                            if (bytes.size > MAX_BODY) throw FileSearchLimitReached()
                            String(bytes, Charsets.UTF_8)
                        }
                        else -> response.body.byteStream().bufferedReader(Charsets.UTF_8).use { reader ->
                            val builder = StringBuilder()
                            val buffer = CharArray(4096)
                            while (true) {
                                val count = reader.read(buffer)
                                if (count < 0) break
                                builder.append(buffer, 0, count)
                                if (builder.length > CLIENT_REPLY_MAX) throw IOException("Deluge reply too large")
                            }
                            builder.toString()
                        }
                    }
                    val cookies = response.headers("Set-Cookie")
                    return Response(response.code, text, if (cookies.isEmpty()) emptyMap() else mapOf("Set-Cookie" to cookies))
                }
            } catch (limit: FileSearchLimitReached) {
                throw limit
            } catch (failure: IOException) {
                throw TransportFailure.wrap("Deluge RPC transport failed", failure)
            }
        }
    }
}
