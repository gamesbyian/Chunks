package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import okhttp3.MediaType.Companion.toMediaType
import io.github.gamesbyian.chunks.l10n.tr

internal val RTORRENT_XML_CONTENT_TYPE = "text/xml; charset=utf-8".toMediaType()

/** Each mutation obtains any required challenge on its exact resource before the one POST. */
internal object RTorrentWriteAuthorization {
    suspend fun rpc(
        endpoint: URI, auth: RemoteCredentials, requestTarget: String,
        acceptedReadAuthHeaders: () -> List<String>?
    ): String? {
        if (auth.username.isEmpty()) return null
        val probeBody = XmlRpcCodec.request("system.client_version").toByteArray(Charsets.UTF_8)
        val probe = writeAuthProbe(endpoint, auth, "POST", probeBody)
        return when (probe.status) {
            HttpURLConnection.HTTP_UNAUTHORIZED ->
                HttpRpcAuthorization.fromChallenge(probe.challenges, auth, "POST", requestTarget)
            in 200..299 -> {
                // A public version read may precede a protected write. Only an uninformative same-endpoint
                // HEAD permits fallback to a challenge already accepted on this exact RPC read resource.
                auxiliary(endpoint, auth, requestTarget)
                    ?: acceptedReadAuthHeaders()?.let {
                        HttpRpcAuthorization.fromChallenge(it, auth, "POST", requestTarget)
                    }
            }
            else -> throw SignInProblem(tr("rpc.r_torrent_write_authorization.rtorrent_authentication_preflight_returned_http",
                "rTorrent authentication preflight returned HTTP {status}",
                probe.status))
        }
    }

    private data class WriteAuthProbe(val status: Int, val challenges: List<String>)

    private suspend fun writeAuthProbe(
        uri: URI, auth: RemoteCredentials, method: String, body: ByteArray? = null
    ): WriteAuthProbe =
        ClientRpcHttp.exchange(uri, auth.username, method, body, RTORRENT_XML_CONTENT_TYPE,
            if (body != null) mapOf("Accept" to "text/xml") else emptyMap(), readTimeoutMs = 15_000) { response ->
            WriteAuthProbe(response.code,
                if (response.code == HttpURLConnection.HTTP_UNAUTHORIZED) response.headers("WWW-Authenticate")
                else emptyList())
        }

    suspend fun auxiliary(endpoint: URI, auth: RemoteCredentials, requestTarget: String): String? {
        if (auth.username.isEmpty()) return null
        val probe = writeAuthProbe(endpoint, auth, "HEAD")
        return when (val status = probe.status) {
            HttpURLConnection.HTTP_UNAUTHORIZED ->
                HttpRpcAuthorization.fromChallenge(probe.challenges, auth, "POST", requestTarget)
            // A public or method-specific HEAD does not establish that POST needs credentials.
            // Proxy refusal and rate limiting remain terminal.
            in 200..299, 501 -> null
            in 400..499 -> if (status == 407 || status == 429)
                throw SignInProblem(tr("rpc.r_torrent_write_authorization.rtorrent_write_authentication_preflight_returned_http",
                    "rTorrent write authentication preflight returned HTTP {status}",
                    status)) else null
            else -> throw SignInProblem(tr("rpc.r_torrent_write_authorization.rtorrent_write_authentication_preflight_returned_http",
                "rTorrent write authentication preflight returned HTTP {status}",
                status))
        }
    }
}
