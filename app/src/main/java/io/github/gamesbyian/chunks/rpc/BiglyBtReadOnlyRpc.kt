package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A separate XMWebUI adapter. Its Transmission-shaped envelope does not authorize Transmission actions. */
internal class BiglyBtReadOnlyRpc(
    private val credentials: RemoteCredentials,
    private val wire: TransmissionReadOnlyRpc.Wire = TransmissionReadOnlyRpc.HttpWire
) {
    private val endpoint = TransmissionReadOnlyRpc.validateEndpoint(credentials.endpoint)

    data class Snapshot(val engineVersion: String, val webUiVersion: String, val jobs: List<Job>) {
        override fun toString() = "BiglyBT snapshot (redacted)"
    }

    data class Job(
        /** Exact displayed WebUI value. XMWebUI does not identify this as a complete v1 or v2 identity. */
        val reportedHash: String,
        /** An ephemeral inventory identifier, never a portable job key. */
        val nativeId: Long,
        val name: String,
        val reportedDirectory: String?,
        val reportedStatus: Int,
        val metadataKnown: Boolean,
        val totalBytes: Long?,
        val selectedBytes: Long?,
        val selectedCompletedBytes: Long?,
        val downloadBytesPerSecond: Long?,
        val uploadBytesPerSecond: Long?,
        /** Present only when the projected native list has one contiguous rank per job. */
        val queuePosition: Int? = null
    ) {
        override fun toString() = "BiglyBT job (redacted)"
    }

    suspend fun inspect(): Snapshot = withContext(Dispatchers.IO) {
        if (credentials.password.isEmpty()) throw IOException("BiglyBT needs an authenticated WebUI account")
        val sessionRequest = accessor("session-get", SESSION_FIELDS, tag = SESSION_TAG)
        val anonymous = exchange(sessionRequest)
        if (anonymous.status != 401) throw IOException("BiglyBT WebUI did not require authentication")
        val authorization = HttpRpcAuthorization.fromChallenge(
            anonymous.header("WWW-Authenticate"), credentials, "POST", endpoint.rawPath
        )
        val challenge = exchange(sessionRequest, authorization)
        if (challenge.status == 401) throw RpcHttpStatusException(401)
        if (challenge.status != 409) throw IOException("BiglyBT WebUI did not issue a session challenge")
        val csrf = challenge.header("X-Transmission-Session-Id").singleOrNull()
            ?.takeIf { token -> token.length in 1..256 && token.all { it.code in 33..126 && it !in ":\\" } }
            ?: throw IOException("Invalid BiglyBT WebUI session challenge")

        val session = arguments(exchange(sessionRequest, authorization, csrf), SESSION_TAG)
        val engineVersion = session.opt("biglybt-version")
        val webUiVersion = session.opt("version")
        if (engineVersion != ENGINE_VERSION || webUiVersion != WEBUI_VERSION ||
            session.exactFileInteger("rpc-version") != 17L || session.exactFileInteger("az-rpc-version") != 8L) {
            throw IOException("Unqualified BiglyBT or XMWebUI version")
        }

        val inventory = arguments(exchange(accessor("torrent-get", INVENTORY_FIELDS, tag = INVENTORY_TAG),
            authorization, csrf), INVENTORY_TAG)
        val rows = inventory.opt("torrents") as? JSONArray ?: throw IOException("Incomplete BiglyBT inventory")
        if (rows.length() > MAX_ROWS) throw IOException("BiglyBT inventory exceeds the inspection limit")
        val hashes = HashSet<String>()
        val ids = HashSet<Long>()
        val jobs = List(rows.length()) { index ->
            val row = rows.optJSONObject(index) ?: throw IOException("Invalid BiglyBT inventory row")
            val hash = (row.opt("hashString") as? String)?.takeIf(REPORTED_HASH::matches)
                ?: throw IOException("Invalid BiglyBT reported hash")
            val id = row.exactFileInteger("id")?.takeIf { it > 0 }
                ?: throw IOException("Invalid BiglyBT inventory identifier")
            if (!hashes.add(hash.lowercase()) || !ids.add(id))
                throw IOException("Ambiguous BiglyBT inventory identity")
            val metadata = exactWireDecimal(row.opt("metadataPercentComplete"))
                ?: throw IOException("BiglyBT metadata status was unavailable")
            if (metadata.signum() < 0 || metadata > java.math.BigDecimal.ONE)
                throw IOException("Invalid BiglyBT metadata state")
            val known = metadata.compareTo(java.math.BigDecimal.ONE) == 0
            val total = row.nonnegative("totalSize").takeIf { known }
            val selected = row.nonnegative("sizeWhenDone").takeIf { known }
            val remaining = row.nonnegative("leftUntilDone").takeIf { known }
            if (known && (total == null || selected == null || remaining == null ||
                    selected > total || remaining > selected))
                throw IOException("Inconsistent BiglyBT byte counts")
            Job(
                reportedHash = hash,
                nativeId = id,
                name = row.text("name", 2048) ?: throw IOException("Missing BiglyBT job name"),
                reportedDirectory = if (known) row.text("downloadDir", 4096) else null,
                reportedStatus = row.exactFileInteger("status")?.takeIf { it in 0..6 }?.toInt()
                    ?: throw IOException("Unrecognized BiglyBT status"),
                metadataKnown = known,
                totalBytes = total,
                selectedBytes = selected,
                selectedCompletedBytes = if (selected != null && remaining != null) selected - remaining else null,
                downloadBytesPerSecond = row.nonnegative("rateDownload"),
                uploadBytesPerSecond = row.nonnegative("rateUpload"),
                queuePosition = row.exactFileInteger("queuePosition")?.takeIf { it in 1..rows.length().toLong() }?.toInt()
            )
        }
        val completeQueue = jobs.mapNotNull(Job::queuePosition).sorted() == (1..jobs.size).toList()
        Snapshot(ENGINE_VERSION, WEBUI_VERSION, if (completeQueue) jobs else jobs.map { it.copy(queuePosition = null) })
    }

    private suspend fun exchange(
        body: ByteArray, authorization: String? = null, csrf: String? = null
    ) = wire.exchange(TransmissionReadOnlyRpc.Request(endpoint, body, authorization, csrf, searchBounded = true))

    private fun arguments(response: TransmissionReadOnlyRpc.Response, tag: Long): JSONObject {
        if (response.status == 401) throw RpcHttpStatusException(401)
        if (response.status != 200) throw IOException("BiglyBT accessor did not return a result")
        val envelope = ExactRpcJson.objectBody(response.body, preserveDecimals = true)
        if (envelope.exactFileInteger("tag") != tag || envelope.opt("result") != "success")
            throw IOException("Invalid BiglyBT accessor receipt")
        return envelope.optJSONObject("arguments") ?: throw IOException("BiglyBT accessor returned no arguments")
    }

    private fun accessor(method: String, fields: List<String>, tag: Long): ByteArray =
        JSONObject().put("method", method).put("tag", tag)
            .put("arguments", JSONObject().put("fields", JSONArray(fields))).toString().toByteArray(Charsets.UTF_8)

    private fun JSONObject.text(field: String, max: Int) =
        (opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= max && '\u0000' !in it }

    private fun JSONObject.nonnegative(field: String) = exactFileInteger(field)?.takeIf { it >= 0 }

    private companion object {
        const val ENGINE_VERSION = "4.2.0.0"
        const val WEBUI_VERSION = "1.3.3"
        const val SESSION_TAG = 1L
        const val INVENTORY_TAG = 2L
        const val MAX_ROWS = 2048
        val REPORTED_HASH = Regex("[A-Fa-f0-9]{40}")
        val SESSION_FIELDS = listOf("biglybt-version", "version", "rpc-version", "az-rpc-version")
        val INVENTORY_FIELDS = listOf("id", "hashString", "name", "downloadDir", "status", "metadataPercentComplete",
            "totalSize", "sizeWhenDone", "leftUntilDone", "rateDownload", "rateUpload", "queuePosition")
    }
}
