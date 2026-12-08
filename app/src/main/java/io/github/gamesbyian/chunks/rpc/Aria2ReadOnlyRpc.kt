package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** The staged aria2 1.37.0 inventory reader. It exposes no JSON-RPC mutation method. */
internal class Aria2ReadOnlyRpc(
    endpoint: String,
    private val token: String,
    private val wire: Wire = HttpWire
) {
    private val endpoint = validateEndpoint(endpoint)

    init {
        require(token.length in 1..512 && token.none { it.isISOControl() }) { "Invalid aria2 RPC secret" }
    }

    internal class Reply(val status: Int, val body: String) {
        override fun toString() = "aria2 response (redacted)"
    }

    internal fun interface Wire {
        suspend fun exchange(endpoint: URI, body: ByteArray): Reply
    }

    enum class State(val wire: String) {
        ACTIVE("active"), WAITING("waiting"), PAUSED("paused"),
        ERROR("error"), COMPLETE("complete"), REMOVED("removed")
    }

    data class Torrent(
        val gid: String,
        val infoHash: String,
        val name: String,
        val reportedDirectory: String,
        val state: State,
        val seeder: Boolean?,
        val totalBytes: Long?,
        val completedBytes: Long,
        val uploadedBytes: Long,
        val downloadBytesPerSecond: Long,
        val uploadBytesPerSecond: Long,
        /** One-based in the full native waiting list, including paused non-BitTorrent jobs. */
        val waitingPosition: Int? = null
    ) {
        override fun toString() = "aria2 torrent (redacted)"
    }

    data class Snapshot(val version: String, val torrents: List<Torrent>, val nonTorrentCount: Int, val waitingCount: Int) {
        override fun toString() = "aria2 snapshot (redacted)"
    }

    data class FileFact(val path: String, val sizeBytes: Long, val completedBytes: Long, val wanted: Boolean) {
        override fun toString() = "aria2 file (redacted)"
    }

    private data class Counts(val active: Int, val waiting: Int, val stopped: Int)
    private data class Job(val gid: String, val state: State, val torrent: Torrent?) {
        override fun toString() = "aria2 job (redacted)"
    }

    private enum class Method(val wire: String) {
        VERSION("getVersion"), COUNTS("getGlobalStat"),
        ACTIVE("tellActive"), WAITING("tellWaiting"), STOPPED("tellStopped"),
        STATUS("tellStatus"), FILES("getFiles")
    }

    suspend fun inspect(): Snapshot = withTimeout(40_000) {
        verifyEndpoint()
        val before = counts()
        val active = jobs(Method.ACTIVE, setOf(State.ACTIVE), keys)
        val waitingStates = setOf(State.WAITING, State.PAUSED)
        val waiting = jobs(Method.WAITING, waitingStates, 0, MAX_JOBS + 1, keys)
        val stopped = jobs(Method.STOPPED, setOf(State.ERROR, State.COMPLETE, State.REMOVED), 0, MAX_JOBS + 1, keys)
        val rows = active + waiting + stopped
        if (counts() != before || Counts(active.size, waiting.size, stopped.size) != before ||
            rows.map(Job::gid).toSet().size != rows.size) throw IOException("The aria2 inventory changed during the read")
        // A count cannot detect a reorder or a same-count replacement. Confirm the native order
        // and each GID's exact BitTorrent identity before attaching any position to a row.
        if (waiting.isNotEmpty()) {
            val confirmed = jobs(Method.WAITING, waitingStates, 0, MAX_JOBS + 1, keys)
            if (waiting.map { Triple(it.gid, it.state, it.torrent?.infoHash) } !=
                confirmed.map { Triple(it.gid, it.state, it.torrent?.infoHash) }) {
                throw IOException("The aria2 waiting list changed during the read")
            }
        }
        val torrents = active.mapNotNull(Job::torrent) + waiting.mapIndexedNotNull { index, job ->
            job.torrent?.copy(waitingPosition = index + 1)
        } + stopped.mapNotNull(Job::torrent)
        if (torrents.map(Torrent::infoHash).toSet().size != torrents.size)
            throw IOException("The aria2 inventory contains ambiguous BitTorrent identities")
        Snapshot(VERSION, torrents, rows.count { it.torrent == null && it.state != State.REMOVED }, waiting.size)
    }

    fun canInspectFiles(torrent: Torrent): Boolean = torrent.state != State.REMOVED &&
        (torrent.reportedDirectory == "/" || posixPath(torrent.reportedDirectory.removeSuffix("/")))

    suspend fun inspectFiles(reviewed: Torrent): List<FileFact> = withTimeout(40_000) {
        if (!canInspectFiles(reviewed)) throw IOException("Select an identified aria2 torrent with a POSIX path")
        verifyReviewedTorrent(reviewed)
        verifyEndpoint()
        val prefix = reviewed.reportedDirectory.trimEnd('/') + "/"
        suspend fun observe(): Pair<State, List<FileFact>> {
            val (state, status) = selectedStatus(reviewed, fileStatusKeys)
            return state to fileFacts(status.optJSONArray("files"), prefix)
        }
        val before = observe()
        val files = fileFacts(result(Method.FILES, reviewed.gid) as? JSONArray, prefix)
        val after = observe()
        if (before != after || files != before.second) throw IOException("The aria2 file report changed during the read")
        files
    }

    fun canInspectPieces(torrent: Torrent): Boolean = torrent.state != State.REMOVED

    suspend fun inspectPieces(reviewed: Torrent): ReportedPieceLayout = withTimeout(40_000) {
        if (!canInspectPieces(reviewed)) throw IOException("Select a current aria2 torrent")
        verifyReviewedTorrent(reviewed)
        verifyEndpoint()
        val first = pieceFacts(selectedStatus(reviewed, pieceStatusKeys).second)
        val latest = pieceFacts(selectedStatus(reviewed, pieceStatusKeys).second)
        if (first.total != latest.total || first.nominalPieceBytes != latest.nominalPieceBytes)
            throw IOException("The aria2 piece layout changed during the read")
        latest
    }

    private fun pieceFacts(row: JSONObject): ReportedPieceLayout {
        val count = row.exactCounter("numPieces").takeIf { it in 1..MAX_PIECES }
            ?: throw IOException("The aria2 piece count is unavailable or exceeds its read limit")
        val size = row.exactCounter("pieceLength").takeIf { it > 0 }
            ?: throw IOException("The aria2 nominal piece length is unavailable")
        val field = row.opt("bitfield")
        if (field == null || field == "") return ReportedPieceLayout(count.toInt(), size, null, 0, emptyList())
        val hex = (field as? String)?.takeIf { it.length.toLong() == 2 * ((count + 7) / 8) && HEX.matches(it) }
            ?: throw IOException("Invalid aria2 piece field encoding")
        val tail = (count % 8).toInt()
        if (tail != 0 && (hex.takeLast(2).toInt(16) and ((1 shl (8 - tail)) - 1)) != 0)
            throw IOException("Invalid aria2 piece field padding")
        val index = RemoteVerifiedChunkIndex(hex, count)
        val shown = minOf(count.toInt(), 64)
        val positions = (0 until shown).mapNotNull { piece ->
            (piece + 1).takeIf { index.completedIn(piece.toLong(), piece + 1L) != 0L }
        }
        return ReportedPieceLayout(count.toInt(), size, index.completedIn(0, count).toInt(), shown, positions)
    }

    private fun verifyReviewedTorrent(reviewed: Torrent) {
        if (!GID.matches(reviewed.gid) || reviewed.gid == "0000000000000000" || !INFOHASH.matches(reviewed.infoHash))
            throw IOException("Select an exact aria2 torrent")
    }

    private suspend fun selectedStatus(reviewed: Torrent, statusKeys: JSONArray): Pair<State, JSONObject> {
        val status = result(Method.STATUS, reviewed.gid, statusKeys) as? JSONObject
            ?: throw IOException("The selected aria2 status is unavailable")
        val state = State.entries.firstOrNull { it.wire == status.opt("status") && it != State.REMOVED }
            ?: throw IOException("Invalid aria2 selected job state")
        val current = torrent(status, reviewed.gid, state)
        if (status.opt("gid") != reviewed.gid || current.infoHash != reviewed.infoHash ||
            current.name != reviewed.name || current.reportedDirectory != reviewed.reportedDirectory) {
            throw IOException("The selected aria2 torrent changed")
        }
        return state to status
    }

    private fun fileFacts(rows: JSONArray?, prefix: String): List<FileFact> {
        if (rows == null || rows.length() !in 1..MAX_FILES) throw IOException("The aria2 file list exceeds its read limit or is unavailable")
        val paths = HashSet<String>(rows.length())
        return List(rows.length()) { position ->
            val row = rows.optJSONObject(position) ?: throw IOException("Invalid aria2 file")
            val path = row.exactFilePath("path")
            val size = row.exactCounter("length")
            val completed = row.exactCounter("completedLength")
            val wanted = when (row.opt("selected")) {
                "true" -> true
                "false" -> false
                else -> throw IOException("Invalid aria2 file selection state")
            }
            if (row.exactCounter("index") != position + 1L || completed > size || !posixPath(path) ||
                !path.startsWith(prefix) || !paths.add(path)) throw IOException("Invalid or ambiguous aria2 file facts")
            FileFact(path, size, completed, wanted)
        }
    }

    private suspend fun verifyEndpoint() {
        // An HTTP success alone could be a proxy or a daemon that ignored the review secret.
        val anonymous = response(Method.VERSION, authenticated = false)
        val denial = anonymous.optJSONObject("error")
        if (anonymous.has("result") || exactWireInteger(denial?.opt("code")) != 1L ||
            denial?.opt("message") != "Unauthorized") throw IOException("aria2 did not require its RPC secret")
        val version = result(Method.VERSION) as? JSONObject ?: throw IOException("Invalid aria2 version")
        val features = version.optJSONArray("enabledFeatures")
        if (version.opt("version") != VERSION || features == null ||
            !(0 until features.length()).any { features.opt(it) == "BitTorrent" })
            throw IOException("Verified aria2 1.37.0 with BitTorrent is required")
    }

    private suspend fun counts(): Counts {
        val observed = result(Method.COUNTS) as? JSONObject ?: throw IOException("Invalid aria2 inventory count")
        val active = observed.exactCount("numActive")
        val waiting = observed.exactCount("numWaiting")
        val stopped = observed.exactCount("numStopped")
        if (active + waiting + stopped > MAX_JOBS) throw IOException("The aria2 inventory exceeds its read limit")
        return Counts(active, waiting, stopped)
    }

    private suspend fun jobs(method: Method, states: Set<State>, vararg args: Any): List<Job> {
        val rows = result(method, *args) as? JSONArray ?: throw IOException("Invalid aria2 inventory")
        if (rows.length() > MAX_JOBS) throw IOException("The aria2 inventory exceeds its read limit")
        return List(rows.length()) { position ->
            val row = rows.optJSONObject(position) ?: throw IOException("Invalid aria2 job")
            val gid = (row.opt("gid") as? String)?.takeIf { GID.matches(it) && it != "0000000000000000" }
                ?: throw IOException("Invalid aria2 GID")
            val state = states.firstOrNull { it.wire == row.opt("status") } ?: throw IOException("Invalid aria2 job state")
            val hasTorrentIdentity = row.has("bittorrent") || row.has("infoHash")
            val torrent = if (hasTorrentIdentity && state != State.REMOVED) torrent(row, gid, state) else null
            Job(gid, state, torrent)
        }
    }

    private fun torrent(row: JSONObject, gid: String, state: State): Torrent {
        val info = row.optJSONObject("bittorrent")?.optJSONObject("info")
            ?: throw IOException("aria2 BitTorrent metadata is incomplete")
        val hash = (row.opt("infoHash") as? String)?.takeIf(INFOHASH::matches)
            ?: throw IOException("Invalid aria2 BitTorrent identity")
        val name = (info.opt("name") as? String)?.takeIf { it.length in 1..1024 && it.none(Char::isISOControl) }
            ?: throw IOException("Invalid aria2 torrent name")
        val directory = row.exactFilePath("dir").takeIf { it.length <= 4096 && it.none(Char::isISOControl) }
            ?: throw IOException("Invalid aria2 reported directory")
        val seeder = when (row.opt("seeder")) {
            null -> null
            "true" -> true
            "false" -> false
            else -> throw IOException("Invalid aria2 seeding state")
        }
        // A paused, unallocated Add can advertise zero before the daemon resolves its length.
        val total = row.exactCounter("totalLength").takeIf { it > 0 }
        val completed = row.exactCounter("completedLength")
        if (completed > 0 && (total == null || completed > total)) throw IOException("Invalid aria2 completed bytes")
        return Torrent(gid, hash, name, directory, state, seeder, total, completed, row.exactCounter("uploadLength"),
            row.exactCounter("downloadSpeed"), row.exactCounter("uploadSpeed"))
    }

    private fun JSONObject.exactCounter(field: String): Long =
        (opt(field) as? String)?.takeIf(DECIMAL::matches)?.toLongOrNull()
            ?: throw IOException("Invalid aria2 counter")

    private fun JSONObject.exactCount(field: String): Int = exactCounter(field).takeIf { it <= MAX_JOBS }?.toInt()
        ?: throw IOException("The aria2 inventory exceeds its read limit")

    private suspend fun result(method: Method, vararg args: Any): Any {
        val reply = response(method, authenticated = true, *args)
        if (reply.has("error") || reply.isNull("result")) throw IOException("aria2 refused an authenticated read")
        return reply.get("result")
    }

    private suspend fun response(method: Method, authenticated: Boolean, vararg args: Any): JSONObject {
        val id = UUID.randomUUID().toString()
        val params = JSONArray()
        if (authenticated) params.put("token:$token")
        args.forEach { params.put(it) }
        val message = JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("method", "aria2.${method.wire}").put("params", params)
        val reply = wire.exchange(endpoint, message.toString().encodeToByteArray())
        if (reply.status !in setOf(200, 400, 401) || reply.body.length > MAX_BODY)
            throw IOException("Unexpected aria2 HTTP reply")
        val json = ExactRpcJson.objectBody(reply.body)
        if (json.opt("jsonrpc") != "2.0" || json.opt("id") != id ||
            json.has("result") == json.has("error") || (json.has("result") && reply.status != 200))
            throw IOException("Unexpected aria2 reply identity")
        return json
    }

    private object HttpWire : Wire {
        override suspend fun exchange(endpoint: URI, body: ByteArray): Reply = withContext(Dispatchers.IO) {
            val connection = endpoint.toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.instanceFollowRedirects = false
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                currentCoroutineContext().ensureActive()
                connection.outputStream.use { it.write(body) }
                val status = connection.responseCode
                val stream = if (status == 200) connection.inputStream else connection.errorStream
                val bytes = stream?.use { it.readAtMost(MAX_BODY + 1) } ?: ByteArray(0)
                if (bytes.size > MAX_BODY) throw IOException("aria2 response exceeded its byte limit")
                Reply(status, bytes.decodeToString(throwOnInvalidSequence = true))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                throw TransportFailure.wrap("aria2 connection or response could not be verified", failure)
            } finally {
                connection.disconnect()
            }
        }
    }

    private companion object {
        const val VERSION = "1.37.0"
        const val MAX_JOBS = 512
        const val MAX_FILES = 96
        const val MAX_PIECES = 65_536L
        val HEX = Regex("[0-9A-Fa-f]+")
        const val MAX_BODY = 1_048_576
        val GID = Regex("[0-9a-f]{16}")
        val INFOHASH = Regex("[0-9a-f]{40}")
        val DECIMAL = Regex("0|[1-9][0-9]{0,18}")
        val keys = JSONArray(listOf("gid", "status", "bittorrent", "infoHash", "dir", "seeder", "totalLength",
            "completedLength", "uploadLength", "downloadSpeed", "uploadSpeed"))
        val fileStatusKeys = JSONArray(keys.toString()).put("files")
        val pieceStatusKeys = JSONArray(keys.toString()).put("numPieces").put("pieceLength").put("bitfield")

        fun posixPath(path: String): Boolean = path.length in 2..4096 && path.startsWith('/') &&
            path.none { it.isISOControl() || it == '\\' } &&
            path.substring(1).split('/').none { it.isEmpty() || it == "." || it == ".." }

        fun validateEndpoint(value: String): URI {
            require(value.length in 1..2048 && value.none(Char::isISOControl)) { "Invalid aria2 RPC address" }
            val endpoint = try { URI(value) }
            catch (_: java.net.URISyntaxException) { throw IllegalArgumentException("Invalid aria2 RPC address") }
            require(endpoint.rawPath == "/jsonrpc" && endpoint.userInfo == null && endpoint.rawQuery == null &&
                endpoint.rawFragment == null && !endpoint.host.isNullOrEmpty() &&
                (endpoint.port == -1 || endpoint.port in 1..65535)) { "Use the exact aria2 RPC address" }
            require(endpoint.scheme.equals("https", true) || (endpoint.scheme.equals("http", true) &&
                endpoint.host in setOf("127.0.0.1", "[::1]"))) { "aria2 requires HTTPS except literal loopback" }
            return endpoint
        }
    }
}
