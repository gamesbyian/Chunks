package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A deliberately read-only first Transmission adapter. It does not register a
 * profile, authorize an Add, or map an unverified server integer to a Chunks job.
 * A caller must still prove the configured account and destination separately.
 */
internal class TransmissionReadOnlyRpc(
    credentials: RemoteCredentials,
    private val wire: Wire = HttpWire(credentials.username, credentials.transmissionHeaders)
) {
    private val auth = credentials
    private val endpoint: URI = validateEndpoint(credentials.endpoint)
    private val requestTarget = endpoint.rawPath
    private var csrfSession: String? = null
    private var challengedRead = false

    internal data class Request(
        val endpoint: URI,
        val body: ByteArray,
        val authorization: String?,
        val csrfSession: String?,
        val searchBounded: Boolean = false
    ) {
        override fun toString(): String = "Transmission request (<redacted>)"
    }

    internal data class Response(
        val status: Int,
        val headers: Map<String, List<String>>,
        val body: String
    ) {
        fun header(name: String): List<String> =
            headers.entries.filter { it.key.equals(name, ignoreCase = true) }.flatMap { it.value }
    }

    internal fun interface Wire {
        suspend fun exchange(request: Request): Response
    }

    internal enum class Dialect { LEGACY, JSON_RPC_2 }

    internal data class Torrent(
        val hash: String,
        /** Native numeric ID is ephemeral and never a portable JobKey. */
        val nativeId: Long,
        val name: String,
        val totalBytes: Long,
        val completedBytes: Long,
        /** Server-reported path is NOT an independently verified Place. */
        val reportedDirectory: String,
        /** Numeric status is left uninterpreted until versioned capabilities exist. */
        val nativeStatus: Int,
        val downloadBytesPerSecond: Long,
        val uploadBytesPerSecond: Long,
        /** F08.11, optional: an odd or missing value is unknown, never an inventory failure. */
        val swarm: io.github.gamesbyian.chunks.model.SwarmHealthFacts? = null,
        /** Optional display facts. Unknown when absent or odd, never an inventory failure. */
        val ratioThousandths: Long? = null,
        val addedAtEpochMillis: Long? = null,
        val finishedAtEpochMillis: Long? = null,
        /** The client's own labels. Private text, never logged. */
        val labels: List<String>? = null,
        val uploadedBytes: Long? = null, val lastActiveAtEpochMillis: Long? = null,
        /** One-based. */
        val queuePlace: Int? = null
    )

    internal data class Snapshot(
        val version: String,
        val rpcVersion: Int,
        val dialect: Dialect,
        val torrents: List<Torrent>,
        /** Challenge evidence only; never proof of account ownership by itself. */
        val challengedAuthentication: Boolean
    )

    /**
     * Legacy session-get first for safe version
     * negotiation, then the version-appropriate torrent-get. Transmission 4.1+
     * deliberately keeps the legacy request scheme for compatibility.
     */
    suspend fun inspect(): Snapshot = withContext(Dispatchers.IO) {
        val session = read("session-get", "session_get", JSONObject(), Dialect.LEGACY, 1)
        val rpcVersion = integer(session, "rpc-version").toInt()
        if (rpcVersion !in 1..1000) throw IOException(tr("rpc.transmission_read_only_rpc.unsupported_transmission_rpc_version",
            "Unsupported Transmission RPC version"))
        val version = string(session, "version", 128)
        var dialect = if (rpcVersion >= 18) Dialect.JSON_RPC_2 else Dialect.LEGACY
        suspend fun inventoryFor(requested: Dialect): JSONObject {
            val fields = if (requested == Dialect.JSON_RPC_2) listOf(
                "id", "hash_string", "name", "total_size", "left_until_done",
                "download_dir", "status", "rate_download", "rate_upload", "peers_connected",
                "upload_ratio", "added_date", "done_date", "labels", "uploaded_ever", "activity_date", "queue_position"
            ) else listOf(
                "id", "hashString", "name", "totalSize", "leftUntilDone",
                "downloadDir", "status", "rateDownload", "rateUpload", "peersConnected",
                "uploadRatio", "addedDate", "doneDate", "labels", "uploadedEver", "activityDate", "queuePosition"
            )
            val params = JSONObject().put("fields", JSONArray(fields))
            return read("torrent-get", "torrent_get", params, requested, 2)
        }
        val inventory = try {
            inventoryFor(dialect)
        } catch (_: LegacyInventoryRequired) {
            dialect = Dialect.LEGACY
            inventoryFor(dialect)
        }
        val raw = inventory.opt("torrents") as? JSONArray
            ?: throw IOException(tr("common.transmission_inventory_was_incomplete", "Transmission inventory was incomplete"))
        if (raw.length() > 50_000) throw IOException(tr("common.transmission_inventory_exceeded_safety_limit",
            "Transmission inventory exceeded safety limit"))
        val hashes = HashSet<String>()
        val ids = HashSet<Long>()
        val torrents = (0 until raw.length()).map { index ->
            val item = raw.opt(index) as? JSONObject
                ?: throw IOException(tr("common.invalid_transmission_inventory_row", "Invalid Transmission inventory row"))
            val hashKey = if (dialect == Dialect.JSON_RPC_2) "hash_string" else "hashString"
            val sizeKey = if (dialect == Dialect.JSON_RPC_2) "total_size" else "totalSize"
            val leftKey = if (dialect == Dialect.JSON_RPC_2) "left_until_done" else "leftUntilDone"
            val dirKey = if (dialect == Dialect.JSON_RPC_2) "download_dir" else "downloadDir"
            val downKey = if (dialect == Dialect.JSON_RPC_2) "rate_download" else "rateDownload"
            val upKey = if (dialect == Dialect.JSON_RPC_2) "rate_upload" else "rateUpload"
            val hash = string(item, hashKey, 64).lowercase()
            if (!HASH.matches(hash) || !hashes.add(hash)) {
                throw IOException(tr("rpc.transmission_read_only_rpc.transmission_inventory_contains_ambiguous_torrent_identi",
                    "Transmission inventory contains ambiguous torrent identities"))
            }
            val id = integer(item, "id")
            if (!ids.add(id)) throw IOException(tr("rpc.transmission_read_only_rpc.transmission_inventory_contains_duplicate_native_ids",
                "Transmission inventory contains duplicate native IDs"))
            val total = integer(item, sizeKey)
            val remaining = integer(item, leftKey)
            if (remaining > total) throw IOException(tr("rpc.transmission_read_only_rpc.transmission_inventory_has_inconsistent_byte_counts",
                "Transmission inventory has inconsistent byte counts"))
            Torrent(
                hash = hash, nativeId = id, name = string(item, "name", 2048),
                totalBytes = total, completedBytes = total - remaining,
                reportedDirectory = string(item, dirKey, 4096),
                nativeStatus = integer(item, "status").toIntExact(),
                downloadBytesPerSecond = integer(item, downKey),
                uploadBytesPerSecond = integer(item, upKey),
                // F08.11, optional: only the connected count; trackerStats is not read because
                // its rows carry announce URLs that can embed private passkeys.
                swarm = io.github.gamesbyian.chunks.model.SwarmHealthFacts.remote("Transmission",
                    io.github.gamesbyian.chunks.model.SwarmHealthFacts.count(item.opt(
                        if (dialect == Dialect.JSON_RPC_2) "peers_connected" else "peersConnected")), null, null, null, null),
                ratioThousandths = io.github.gamesbyian.chunks.model.ReportedTransferFacts.ratioThousandths(
                    item.opt(if (dialect == Dialect.JSON_RPC_2) "upload_ratio" else "uploadRatio")),
                addedAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(
                    item.opt(if (dialect == Dialect.JSON_RPC_2) "added_date" else "addedDate")),
                uploadedBytes = io.github.gamesbyian.chunks.model.ReportedTransferFacts.counter(item.opt(if (dialect == Dialect.JSON_RPC_2) "uploaded_ever" else "uploadedEver")),
                lastActiveAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(
                    item.opt(if (dialect == Dialect.JSON_RPC_2) "activity_date" else "activityDate")),
                queuePlace = io.github.gamesbyian.chunks.model.ReportedTransferFacts.queuePlace(
                    item.opt(if (dialect == Dialect.JSON_RPC_2) "queue_position" else "queuePosition"), first = 0),
                // 0 when it only checked data that was already there.
                finishedAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(
                    item.opt(if (dialect == Dialect.JSON_RPC_2) "done_date" else "doneDate")),
                labels = io.github.gamesbyian.chunks.model.ReportedTransferFacts.labels(item.opt("labels"))
            )
        }
        Snapshot(version, rpcVersion, dialect, torrents, challengedRead)
    }

    private class LegacyInventoryRequired : IOException(tr("rpc.transmission_read_only_rpc.transmission_expects_a_legacy_inventory_request",
        "Transmission expects a legacy inventory request"))

    /**
     * Only HTTP 409 is a documented pre-execution session rejection. Retry
     * exactly once with its validated token and only on this same URL. All
     * requests here are accessors; this retry policy must not be reused for
     * Add/Remove, where an unknown write outcome must be reconciled read-only.
     */
    private suspend fun read(
        legacy: String, modern: String, params: JSONObject, dialect: Dialect, id: Int
    ): JSONObject {
        val request = if (dialect == Dialect.LEGACY) JSONObject()
            .put("method", legacy).put("arguments", params)
        else JSONObject().put("jsonrpc", "2.0").put("method", modern)
            .put("params", params).put("id", id)
        val body = request.toString().toByteArray(Charsets.UTF_8)
        var authorization: String? = null
        var retriedAuth = false
        var retriedSession = false
        for (attempt in 0..2) {
            val response = wire.exchange(Request(endpoint, body, authorization, csrfSession))
            when (response.status) {
                409 -> {
                    if (retriedSession) throw IOException(tr("common.transmission_session_negotiation_failed",
                        "Transmission session negotiation failed"))
                    val values = response.header("X-Transmission-Session-Id")
                    if (values.size != 1 || !validToken(values.single())) {
                        throw IOException(tr("common.invalid_transmission_session_challenge", "Invalid Transmission session challenge"))
                    }
                    csrfSession = values.single()
                    retriedSession = true
                    continue
                }
                401 -> {
                    if (retriedAuth || auth.username.isEmpty())
                        throw RpcHttpStatusException(401)
                    val challenge = try {
                        HttpRpcAuthorization.fromChallenge(
                            response.header("WWW-Authenticate"), auth, "POST", requestTarget
                        )
                    } catch (_: IOException) {
                        throw RpcHttpStatusException(401)
                    }
                    authorization = challenge
                    retriedAuth = true
                    continue
                }
                in 200..299 -> {
                    if (response.body.length > CLIENT_REPLY_MAX) throw IOException(tr("rpc.transmission_read_only_rpc.transmission_reply_too_large",
                        "Transmission reply too large"))
                    val root = try { JSONObject(response.body) } catch (_: Exception) {
                        throw IOException(tr("common.invalid_transmission_rpc_response", "Invalid Transmission RPC response"))
                    }
                    val values = if (dialect == Dialect.LEGACY) {
                        if (root.opt("result") != "success") {
                            throw IOException(tr("rpc.transmission_read_only_rpc.transmission_accessor_returned_a_protocol_refusal",
                                "Transmission accessor returned a protocol refusal"))
                        }
                        root.opt("arguments") as? JSONObject
                    } else {
                        // 4.1 betas may report RPC 18 before recognizing JSON-RPC 2.
                        // Only the authenticated legacy refusal to parse this read allows fallback.
                        if ((retriedAuth || challengedRead) && root.opt("result") == "no method name") {
                            val exact = ExactRpcJson.objectBody(response.body)
                            if (exact.length() == 2 && exact.opt("result") == "no method name" &&
                                exactWireInteger(exact.opt("arguments")) == 0L)
                                throw LegacyInventoryRequired()
                        }
                        if (root.opt("jsonrpc") != "2.0" || root.opt("id") !is Number ||
                            root.opt("id").toString() != id.toString() ||
                            root.has("error") && !root.isNull("error")) {
                            throw IOException(tr("rpc.transmission_read_only_rpc.transmission_json_rpc_result_failed_validation",
                                "Transmission JSON-RPC result failed validation"))
                        }
                        root.opt("result") as? JSONObject
                    } ?: throw IOException(tr("rpc.transmission_read_only_rpc.transmission_accessor_returned_no_result",
                        "Transmission accessor returned no result"))
                    if (retriedAuth) challengedRead = true
                    return values
                }
                else -> throw if (response.status in 100..599)
                    RpcHttpStatusException(response.status)
                else IOException(tr("rpc.transmission_read_only_rpc.invalid_transmission_http_response",
                    "Invalid Transmission HTTP response"))
            }
        }
        throw IOException(tr("rpc.transmission_read_only_rpc.transmission_rpc_challenge_budget_exhausted",
            "Transmission RPC challenge budget exhausted"))
    }

    private fun Long.toIntExact(): Int {
        if (this !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
            throw IOException(tr("rpc.transmission_read_only_rpc.invalid_transmission_integer", "Invalid Transmission integer"))
        return toInt()
    }

    private fun integer(obj: JSONObject, key: String): Long {
        val raw = obj.opt(key)
        if (raw !is Number) throw IOException(tr("rpc.transmission_read_only_rpc.invalid_transmission_numeric_field",
            "Invalid Transmission numeric field"))
        val parsed = raw.toString().toLongOrNull()
            ?: throw IOException(tr("rpc.transmission_read_only_rpc.invalid_transmission_numeric_field",
                "Invalid Transmission numeric field"))
        if (parsed < 0) throw IOException(tr("rpc.transmission_read_only_rpc.invalid_transmission_numeric_field",
            "Invalid Transmission numeric field"))
        return parsed
    }

    private fun string(obj: JSONObject, key: String, limit: Int): String {
        val value = obj.opt(key) as? String
            ?: throw IOException(tr("rpc.transmission_read_only_rpc.invalid_transmission_text_field", "Invalid Transmission text field"))
        if (value.length !in 1..limit || value.any { it.isISOControl() }) {
            throw IOException(tr("rpc.transmission_read_only_rpc.invalid_transmission_text_field", "Invalid Transmission text field"))
        }
        return value
    }

    private fun validToken(value: String): Boolean = value.length in 1..256 &&
        value.all { it.code in 33..126 } && !value.contains(':') &&
        !value.contains('\\')

    internal companion object {
        const val MAX_BODY = ClientJsonPost.FILE_SEARCH_REPLY_MAX
        val HASH = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")

        fun validateEndpoint(raw: String): URI {
            val uri = try { URI(raw) } catch (_: Exception) {
                throw IllegalArgumentException(tr("rpc.transmission_read_only_rpc.invalid_transmission_rpc_endpoint",
                    "Invalid Transmission RPC endpoint"))
            }
            val loopback = uri.host?.removePrefix("[")?.removeSuffix("]") in
                setOf("localhost", "127.0.0.1", "::1")
            require(uri.scheme.equals("https", true) ||
                (uri.scheme.equals("http", true) && loopback)) {
                tr("rpc.transmission_read_only_rpc.transmission_requires_https_except_for_device_local",
                    "Transmission requires HTTPS except for device-local testing")
            }
            val path = uri.rawPath.orEmpty()
            require(!uri.host.isNullOrEmpty() && uri.userInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null &&
                path.startsWith("/") && path.length in 2..2048 &&
                stableRemoteMountPath(path)) {
                tr("rpc.transmission_read_only_rpc.invalid_or_ambiguous_transmission_rpc_endpoint",
                    "Invalid or ambiguous Transmission RPC endpoint")
            }
            return uri
        }
    }

    internal open class HttpWire(
        private val account: String, private val proxySignIn: ScopedTransmissionHeaders? = null
    ) : Wire {
        companion object : HttpWire("")

        override suspend fun exchange(request: Request): Response {
            val headers = proxySignIn?.forRequest(request.endpoint, account).orEmpty() +
                mapOf("Authorization" to request.authorization, "X-Transmission-Session-Id" to request.csrfSession)
            val reply = ClientJsonPost.exchange(request.endpoint, account, request.body, request.searchBounded, headers,
                listOf("WWW-Authenticate", "X-Transmission-Session-Id"), "Transmission")
            return Response(reply.status, reply.headers, reply.body)
        }
    }
}
