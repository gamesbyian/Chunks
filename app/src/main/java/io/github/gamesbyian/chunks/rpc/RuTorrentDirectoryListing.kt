package io.github.gamesbyian.chunks.rpc

import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException

/** A read-only view of the actual directories returned by this exact ruTorrent tenant. */
internal data class RemoteDirectoryPage(val path: String, val folders: List<String>)

internal sealed interface RemoteDirectoryLookup {
    data class Ready(val page: RemoteDirectoryPage) : RemoteDirectoryLookup
    data class Unavailable(val reason: Reason) : RemoteDirectoryLookup

    enum class Reason {
        UNSUPPORTED, AUTHENTICATION, INVALID_RESPONSE, OUTSIDE_SCOPE, CONNECTION
    }
}

/**
 * ruTorrent _getdir is a separately authenticated PHP service, not an rTorrent RPC.
 * Only the authenticated, numbered, same-origin httprpc mount may be probed.
 * There is intentionally no mkdir, shell or arbitrary filesystem operation.
 */
internal object RuTorrentDirectoryListing {
    fun endpoint(rpc: URI): URI? {
        val existing = RuTorrentDeleteData.endpoint(rpc) ?: return null
        return URI.create(existing.toString().removeSuffix("erasedata/action.php") +
            "_getdir/listdir.php")
    }

    /** Older _getdir plugin path; never leave this tenant's mounted ruTorrent instance. */
    fun legacyEndpoint(rpc: URI): URI? = endpoint(rpc)?.let {
        URI.create(it.toString().removeSuffix("listdir.php") + "info.php")
    }

    /** A single canonical absolute directory; no path rewriting or traversal. */
    fun canonical(path: String): String? {
        if (path == "/") return "/"
        if (path.length !in 2..4096 || !path.startsWith("/") ||
            path.endsWith("/") && path.trimEnd('/').isEmpty()) return null
        val trimmed = path.trimEnd('/')
        // _getdir decodes paths twice; refuse percent-encoded octets that could
        // turn into separators/traversal after an extra decoding pass.
        if (Regex("%[0-9A-Fa-f]{2}").containsMatchIn(trimmed) ||
            trimmed.contains('\\') || trimmed.any { it.code < 32 || it.code == 127 }) return null
        if (trimmed.substring(1).split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return trimmed
    }

    fun contains(root: String, candidate: String): Boolean =
        canonical(root) == root && canonical(candidate) == candidate &&
            (candidate == root || root == "/" || candidate.startsWith(root + "/"))

    private fun childName(name: String): Boolean =
        name.length in 1..255 && name != "." && name != ".." &&
            '/' !in name && '\\' !in name &&
            name.none { it.code < 32 || it.code == 127 }

    /** Strict JSON contract from upstream _getdir/listdir.php, never fabricated data. */
    fun parse(body: String, requestedPath: String, legacy: Boolean = false): RemoteDirectoryLookup {
        if (body.length !in 2..150_000) return RemoteDirectoryLookup.Unavailable(
            RemoteDirectoryLookup.Reason.INVALID_RESPONSE)
        return try {
            val json = ExactRpcJson.objectBody(body)
            val path = (json.opt(if (legacy) "basedir" else "path") as? String)?.let(::canonical)
                ?: return RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.INVALID_RESPONSE)
            if (requestedPath.isNotBlank() && canonical(requestedPath) != path)
                return RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.OUTSIDE_SCOPE)
            val directories = json.getJSONArray(if (legacy) "dirlist" else "directories")
            if (directories.length() > 512)
                return RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.INVALID_RESPONSE)
            val names = mutableListOf<String>()
            val seen = HashSet<String>()
            for (i in 0 until directories.length()) {
                val name = directories.opt(i) as? String
                    ?: return RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.INVALID_RESPONSE)
                // Older ruTorrent may include ".."; navigation is instead limited
                // to the server-observed root, never trusted from a child name.
                if (name == ".." || (legacy && name == ".")) continue
                if (!childName(name) || !seen.add(name))
                    return RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.INVALID_RESPONSE)
                names.add(name)
            }
            RemoteDirectoryLookup.Ready(RemoteDirectoryPage(path, names.sortedWith(
                String.CASE_INSENSITIVE_ORDER)))
        } catch (_: Exception) {
            RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.INVALID_RESPONSE)
        }
    }

    suspend fun read(
        rpc: URI, credentials: RemoteCredentials, requested: String
    ): RemoteDirectoryLookup {
        val modern = endpoint(rpc) ?: return RemoteDirectoryLookup.Unavailable(
            RemoteDirectoryLookup.Reason.UNSUPPORTED)
        val path = if (requested.isEmpty()) "" else canonical(requested)
            ?: return RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.OUTSIDE_SCOPE)
        val first = readEndpoint(modern, credentials, path, legacy = false)
        if (first !is RemoteDirectoryLookup.Unavailable ||
            first.reason != RemoteDirectoryLookup.Reason.UNSUPPORTED) return first
        val older = legacyEndpoint(rpc) ?: return first
        return readEndpoint(older, credentials, path, legacy = true)
    }

    private sealed interface Reply {
        data class Listing(val value: RemoteDirectoryLookup) : Reply
        data class Challenge(val values: List<String>) : Reply
    }

    private suspend fun readEndpoint(
        endpoint: URI, credentials: RemoteCredentials, path: String, legacy: Boolean
    ): RemoteDirectoryLookup {
        val encoded = URLEncoder.encode(path, Charsets.UTF_8.name())
        val query = if (legacy) {
            "mode=dirlist" + (if (path.isEmpty()) "" else "&basedir=$encoded")
        } else "dir=$encoded"
        val uri = URI.create("$endpoint?$query")
        suspend fun request(authorization: String?): Reply =
            ClientRpcHttp.exchange(uri, credentials.username, "GET", null, null,
                mapOf("Accept" to "application/json", "Authorization" to authorization), timeoutMs = 7_000) { response ->
                when (response.code) {
                    200 -> {
                        val bytes = response.body.byteStream().readAtMost(150_001)
                        Reply.Listing(if (bytes.size > 150_000) RemoteDirectoryLookup.Unavailable(
                            RemoteDirectoryLookup.Reason.INVALID_RESPONSE) else parse(bytes.toString(Charsets.UTF_8), path, legacy))
                    }
                    401 -> Reply.Challenge(response.headers("WWW-Authenticate"))
                    403, 407 -> Reply.Listing(RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.AUTHENTICATION))
                    404, 405 -> Reply.Listing(RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.UNSUPPORTED))
                    else -> Reply.Listing(RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.CONNECTION))
                }
            }
        return try {
            when (val first = request(null)) {
                is Reply.Listing -> first.value
                is Reply.Challenge -> {
                    val refused = RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.AUTHENTICATION)
                    if (credentials.username.isBlank()) return refused
                    val authorization = try {
                        HttpRpcAuthorization.fromChallenge(first.values, credentials, "GET", uri.rawPath + "?" + uri.rawQuery)
                    } catch (cancel: CancellationException) { throw cancel }
                      catch (_: Exception) { return refused }
                    (request(authorization) as? Reply.Listing)?.value ?: refused
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            RemoteDirectoryLookup.Unavailable(RemoteDirectoryLookup.Reason.CONNECTION)
        }
    }
}
