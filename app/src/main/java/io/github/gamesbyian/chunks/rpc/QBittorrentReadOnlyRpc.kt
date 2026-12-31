package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import okhttp3.MediaType.Companion.toMediaType
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Isolated, read-only qBittorrent WebUI API v2 probe. It cannot perform
 * Add/Start/Stop/Delete, save a Chunks profile or authorize another client.
 *
 * An HTTP 200 from auth/login alone is NOT proof of login: qBittorrent also
 * reports failed logins with HTTP 200. Only "Ok." plus a bounded SID cookie
 * allows subsequent reads, always at this same explicit origin and mount.
 */
internal class QBittorrentReadOnlyRpc(
    credentials: RemoteCredentials,
    private val wire: Wire = HttpWire(credentials.username)
) {
    private val auth = credentials
    private val webRoot = validateRoot(credentials.endpoint)
    private val origin = URI(webRoot.scheme, null, webRoot.host, webRoot.port, "/", null, null)
        .toString().removeSuffix("/")

    internal class Request(
        val url: URI, val method: String, val body: ByteArray?,
        val origin: String, val cookie: String?,
        val contentType: String = "application/x-www-form-urlencoded",
        val searchBounded: Boolean = false,
        val maxResponseBytes: Int? = null
    ) {
        override fun toString(): String = "qBittorrent request (<redacted>)"
    }

    internal data class Response(
        val status: Int,
        val body: String,
        val headers: Map<String, List<String>> = emptyMap(),
        /** Exact reply bytes (binary endpoints such as torrents/export). */
        val raw: ByteArray? = null
    ) {
        fun header(name: String): List<String> =
            headers.entries.filter { it.key.equals(name, true) }.flatMap { it.value }
    }

    internal fun interface Wire {
        suspend fun exchange(request: Request): Response
    }

    /** Unknown counters stay unknown; no UI may mistake an absent field for zero. */
    internal data class Torrent(
        val hash: String,
        val name: String,
        val state: String,
        val selectedSizeBytes: Long,
        val totalSizeBytes: Long?,
        val completedBytes: Long?,
        val downloadBytesPerSecond: Long?,
        val uploadBytesPerSecond: Long?,
        /** RPC-reported only, not independent filesystem/Place proof. */
        val reportedSavePath: String?,
        /** F08.11, optional: an odd or missing value is unknown, never an inventory failure. */
        val swarm: io.github.gamesbyian.chunks.model.SwarmHealthFacts? = null,
        val reported: QBittorrentReportedIdentity? = null,
        val hasMetadata: Boolean? = null,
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
        val applicationVersion: String,
        val webApiVersion: String,
        val torrents: List<Torrent>
    )

    /** One login. Repeat inventory only for declared BEP 52 registrations, without exporting private definitions. */
    suspend fun inspect(): Snapshot = withContext(Dispatchers.IO) {
        val sessionCookie = loginOnce()
        val version = text(read("app/version", sessionCookie), tr("rpc.q_bittorrent_read_only_rpc.application_version",
            "application version"), 128)
        val webApiVersion = text(read("app/webapiVersion", sessionCookie), tr("rpc.q_bittorrent_read_only_rpc.webui_api_version",
            "WebUI API version"), 64)
        val body = read("torrents/info", sessionCookie)
        val rows = ExactRpcJson.arrayBody(body)
        if (rows.length() > 50_000) throw IOException(tr("common.qbittorrent_inventory_exceeds_safety_limit",
            "qBittorrent inventory exceeds safety limit"))
        val reported = QBittorrentReportedIdentity.roster(rows)
        if (reported.isNotEmpty()) {
            val after = ExactRpcJson.arrayBody(read("torrents/info", sessionCookie))
            if (after.length() > 50_000 || reported != QBittorrentReportedIdentity.roster(after))
                throw IOException(tr("rpc.q_bittorrent_read_only_rpc.qbittorrent_registrations_changed_during_inventory",
                    "qBittorrent registrations changed during inventory"))
        }
        val seen = HashSet<String>()
        val torrents = (0 until rows.length()).map { index ->
            val row = rows.opt(index) as? JSONObject
                ?: throw IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_inventory_row",
                    "Invalid qBittorrent inventory row"))
            val hash = requiredText(row, "hash", 64).lowercase()
            if (!HASH.matches(hash) || !seen.add(hash)) {
                throw IOException(tr("rpc.q_bittorrent_read_only_rpc.ambiguous_qbittorrent_torrent_identity",
                    "Ambiguous qBittorrent torrent identity"))
            }
            Torrent(
                hash = hash,
                name = requiredText(row, "name", 2048),
                state = requiredText(row, "state", 128),
                selectedSizeBytes = nonnegative(row, "size")
                    ?: throw IOException(tr("rpc.q_bittorrent_read_only_rpc.missing_qbittorrent_selected_size",
                        "Missing qBittorrent selected size")),
                // Real qBittorrent (4.6.3) reports total_size -1 while a magnet
                // has no metadata yet: that is "not known", not corruption.
                totalSizeBytes = nonnegativeOrUnknown(row, "total_size"),
                completedBytes = nonnegative(row, "completed"),
                downloadBytesPerSecond = nonnegative(row, "dlspeed"),
                uploadBytesPerSecond = nonnegative(row, "upspeed"),
                reportedSavePath = optionalText(row, "save_path", 4096),
                swarm = swarm(row), reported = reported[hash],
                hasMetadata = if (exactWireInteger(row.opt("total_size")) == -1L) false
                    else row.opt("has_metadata") as? Boolean,
                ratioThousandths = io.github.gamesbyian.chunks.model.ReportedTransferFacts.ratioThousandths(row.opt("ratio")),
                addedAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(row.opt("added_on")),
                finishedAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(row.opt("completion_on")),
                uploadedBytes = io.github.gamesbyian.chunks.model.ReportedTransferFacts.counter(row.opt("uploaded")),
                lastActiveAtEpochMillis = io.github.gamesbyian.chunks.model.ReportedTransferFacts.addedAtMillis(row.opt("last_activity")),
                queuePlace = io.github.gamesbyian.chunks.model.ReportedTransferFacts.queuePlace(row.opt("priority"), first = 1),
                // One category and any number of tags, in one comma-separated text that no tag can contain.
                labels = io.github.gamesbyian.chunks.model.ReportedTransferFacts.run {
                    val category = labels(row.opt("category"))
                    val tags = labels(row.opt("tags"))
                    if (category == null || tags == null) null
                    else (category + tags.flatMap { it.split(',') }.map(String::trim).filter(String::isNotEmpty)).distinct()
                }
            )
        }
        Snapshot(version, webApiVersion, torrents)
    }

    private suspend fun loginOnce(): String {
        if (auth.username.isBlank() || auth.username.length > 256 ||
            auth.username.any { it.isISOControl() } ||
            auth.password.isEmpty()) throw SignInProblem(tr("rpc.q_bittorrent_read_only_rpc.missing_or_invalid_qbittorrent_login",
                "Missing or invalid qBittorrent login"))
        val form = "username=" + URLEncoder.encode(auth.username, "UTF-8") +
            "&password=" + URLEncoder.encode(auth.password, "UTF-8")
        val response = wire.exchange(Request(
            endpoint("auth/login"), "POST", form.toByteArray(Charsets.UTF_8), origin, null
        ))
        // qBittorrent <= 5.0 answers 200 "Ok."; newer releases answer 204 No
        // Content. Either still needs exactly one valid SID cookie below.
        val accepted = (response.status == 200 && response.body.trim() == "Ok.") ||
            (response.status == 204 && response.body.isBlank())
        if (!accepted) {
            // Fixed, credential-free reasons; 5.x answers failed logins 401.
            throw SignInProblem(tr("common.qbittorrent_authentication_refused", "qBittorrent authentication refused ({detail})", when {
                response.status == 200 -> tr("common.credentials_rejected", "credentials rejected")
                response.status == 401 -> tr("common.401_unauthorized", "401 unauthorized")
                response.status == 403 -> tr("common.403_forbidden_possibly_too_many_failed_logins",
                    "403 forbidden, possibly too many failed logins")
                else -> tr("common.http", "HTTP {status}", response.status)
            }))
        }
        // Modern qBittorrent names the cookie QBT_SID_<WebUIPort> to
        // distinguish parallel WebUI daemons on one origin; older versions
        // use SID. The internal port may differ from an HTTPS proxy's port.
        // Take exactly one supported cookie from this exact login response,
        // never copy other Set-Cookie values or a browser's cookie jar.
        val sessionCookies = response.header("Set-Cookie").mapNotNull { header ->
            val pair = header.substringBefore(';').trim()
            val name = pair.substringBefore('=', "")
            val value = pair.substringAfter('=', "")
            if (name == "SID" || PORT_COOKIE.matches(name)) name to value else null
        }
        if (sessionCookies.size != 1 || !SID.matches(sessionCookies.single().second)) {
            throw IOException(tr("common.qbittorrent_session_cookie_missing_or_invalid", "qBittorrent session cookie missing or invalid"))
        }
        return sessionCookies.single().let { (name, value) -> name + "=" + value }
    }

    private suspend fun read(method: String, sessionCookie: String): String {
        val response = wire.exchange(Request(endpoint(method), "GET", null, origin, sessionCookie))
        if (response.status != 200) {
            throw if (response.status in 100..599) RpcHttpStatusException(response.status)
            else IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_http_response", "Invalid qBittorrent HTTP response"))
        }
        if (response.body.length > CLIENT_REPLY_MAX) throw IOException(tr("rpc.q_bittorrent_read_only_rpc.qbittorrent_reply_too_large",
            "qBittorrent reply too large"))
        return response.body
    }

    private fun endpoint(method: String): URI =
        URI(webRoot.toString() + "api/v2/" + method)

    private fun text(body: String, label: String, maxLength: Int): String {
        val value = body.trim()
        if (value.length !in 1..maxLength || value.any { it.isISOControl() }) {
            throw IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent", "Invalid qBittorrent {label}", label))
        }
        return value
    }

    private fun requiredText(row: JSONObject, name: String, maxLength: Int): String =
        optionalText(row, name, maxLength)?.takeIf { it.isNotBlank() }
            ?: throw IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_inventory_text",
                "Invalid qBittorrent inventory text"))

    private fun optionalText(row: JSONObject, name: String, maxLength: Int): String? {
        if (!row.has(name) || row.isNull(name)) return null
        val value = row.opt(name) as? String
            ?: throw IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_inventory_text",
                "Invalid qBittorrent inventory text"))
        if (value.length > maxLength || value.any { it.isISOControl() }) {
            throw IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_inventory_text", "Invalid qBittorrent inventory text"))
        }
        return value
    }

    /** qBittorrent's documented -1 means unknown; any other negative stays invalid. */
    private fun swarm(row: JSONObject): io.github.gamesbyian.chunks.model.SwarmHealthFacts? {
        val facts = io.github.gamesbyian.chunks.model.SwarmHealthFacts
        // num_seeds/num_leechs are connected peers; num_complete/num_incomplete are swarm totals.
        val seeds = facts.count(row.opt("num_seeds"))
        val leechers = facts.count(row.opt("num_leechs"))
        return facts.remote("qBittorrent", if (seeds != null && leechers != null) seeds + leechers else null, seeds,
            facts.count(row.opt("num_complete")), facts.count(row.opt("num_incomplete")), facts.copies(row.opt("availability")))
    }

    private fun nonnegativeOrUnknown(row: JSONObject, name: String): Long? {
        if (row.has(name) && (row.opt(name) as? Number)?.toString() == "-1") return null
        return nonnegative(row, name)
    }

    private fun nonnegative(row: JSONObject, name: String): Long? {
        if (!row.has(name) || row.isNull(name)) return null
        val value = row.opt(name) as? Number
            ?: throw IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_inventory_counter",
                "Invalid qBittorrent inventory counter"))
        return value.toString().toLongOrNull()?.takeIf { it >= 0 }
            ?: throw IOException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_inventory_counter",
                "Invalid qBittorrent inventory counter"))
    }

    internal companion object {
        const val MAX_BODY = 4_194_304
        val HASH = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
        val SID = Regex("[A-Za-z0-9._~+/=-]{8,256}")
        val PORT_COOKIE = Regex("QBT_SID_(?:[1-9][0-9]{0,4})")

        fun validateRoot(raw: String): URI {
            val uri = try { URI(raw) } catch (_: Exception) {
                throw IllegalArgumentException(tr("rpc.q_bittorrent_read_only_rpc.invalid_qbittorrent_web_root",
                    "Invalid qBittorrent web root"))
            }
            val loopback = uri.host in setOf("localhost", "127.0.0.1", "::1", "[::1]")
            val path = uri.rawPath.orEmpty()
            require(uri.scheme.equals("https", true) ||
                (uri.scheme.equals("http", true) && loopback)) {
                tr("rpc.q_bittorrent_read_only_rpc.qbittorrent_requires_https_except_for_loopback_testing",
                    "qBittorrent requires HTTPS except for loopback testing")
            }
            require(!uri.host.isNullOrBlank() && uri.userInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null &&
                path.startsWith("/") && path.endsWith("/") && path.length in 1..2048 &&
                stableRemoteMountPath(path)) {
                tr("rpc.q_bittorrent_read_only_rpc.invalid_or_ambiguous_qbittorrent_web_root", "Invalid or ambiguous qBittorrent web root")
            }
            return uri
        }
    }

    /** Only an explicit root is used; redirects never carry an SID or password. */
    internal open class HttpWire(private val account: String) : Wire {
        companion object : HttpWire("")

        override suspend fun exchange(request: Request): Response = try {
            // Keep the exact SID and omit Origin/Referer, including on login through a reverse proxy.
            ClientRpcHttp.exchange(request.url, account, request.method, request.body,
                request.body?.let { request.contentType.toMediaType() }, mapOf("Cookie" to request.cookie)) { response ->
                val bytes = if (response.isSuccessful) {
                    val limit = request.maxResponseBytes ?: if (request.searchBounded) MAX_BODY else CLIENT_REPLY_MAX
                    response.body.byteStream().readAtMost(limit + 1).also {
                        if (it.size > limit) when {
                            request.maxResponseBytes != null -> throw IOException(tr("common.qbittorrent_response_exceeded_its_expected_size",
                                "qBittorrent response exceeded its expected size"))
                            request.searchBounded -> throw FileSearchLimitReached()
                            else -> throw IOException(tr("rpc.q_bittorrent_read_only_rpc.qbittorrent_reply_too_large",
                                "qBittorrent reply too large"))
                        }
                    }
                } else ByteArray(0)
                val cookies = response.headers("Set-Cookie")
                val headers = if (cookies.isEmpty()) emptyMap() else mapOf("Set-Cookie" to cookies)
                Response(response.code, String(bytes, Charsets.UTF_8), headers, bytes)
            }
        } catch (limit: FileSearchLimitReached) {
            throw limit
        } catch (failure: IOException) {
            throw TransportFailure.wrap(tr("common.qbittorrent_connection_or_response_failed", "qBittorrent connection or response failed"), failure)
        }
    }
}
