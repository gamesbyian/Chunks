package io.github.gamesbyian.chunks.rpc

import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import okhttp3.MediaType.Companion.toMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Optional read-only ruTorrent Source-plugin adapter. Unlike rTorrent XML-RPC,
 * this plugin may return a full original v1 .torrent from the exact mounted
 * session. POST is the plugin's *read* protocol; no load, move, delete,
 * arbitrary command or automatic retry is possible here.
 *
 * A missing/disabled plugin, unsupported metainfo, wrong hash, redirect,
 * malformed response or failed authorization yields no definition. Never
 * invent a recoverable magnet from a bare infohash. The caller must obtain
 * separate user consent before exporting potentially private announce URLs.
 */
internal object RuTorrentSourceMetainfo {
    private val formType = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
    private val hashPattern = Regex("[0-9a-fA-F]{40}")

    fun endpoint(rpc: URI): URI? = RuTorrentDeleteData.endpoint(rpc)?.let {
        URI.create(it.toString().removeSuffix("erasedata/action.php") +
            "source/action.php")
    }

    /** Null means unavailable, not proof that this transfer lacks metainfo. */
    suspend fun read(
        rpc: URI, credentials: RemoteCredentials, expectedInfoHash: String
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (!hashPattern.matches(expectedInfoHash)) return@withContext null
        val url = endpoint(rpc) ?: return@withContext null
        val hash = expectedInfoHash.lowercase(Locale.ROOT)
        try {
            val first = request(url, credentials.username, hash, authorization = null)
            if (first.status != 401) return@withContext null
            val requestPath = url.rawPath.orEmpty()
            val authorization = HttpRpcAuthorization.fromChallenge(
                first.challenges, credentials, "POST", requestPath)
            currentCoroutineContext().ensureActive()
            val response = request(url, credentials.username, hash, authorization)
            currentCoroutineContext().ensureActive()
            if (response.status != 200) return@withContext null
            val bytes = response.body ?: return@withContext null
            // PHP can return a login page, noty() JavaScript, a missing-source
            // redirect, or an unrelated session's bytes. Independent bencode,
            // v1 identity and size validation is the only positive witness.
            val preview = TorrentMetainfoReader.preview(bytes)
            if (preview.infoHashV1 != hash) null else bytes
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private data class Reply(
        val status: Int, val body: ByteArray?, val challenges: List<String>
    )

    private suspend fun request(url: URI, account: String, hash: String, authorization: String?): Reply {
        // ruTorrent uses the posted hash verbatim as the session filename.
        // rTorrent persists that filename in uppercase even though its RPC
        // accepts either case. Use the wire spelling the Source plugin expects.
        val form = ("hash=" + URLEncoder.encode(hash.uppercase(Locale.ROOT), Charsets.US_ASCII.name()))
            .toByteArray(Charsets.US_ASCII)
        val headers = mapOf("Accept" to "application/x-bittorrent, application/octet-stream",
            "Authorization" to authorization)
        return ClientRpcHttp.exchange(url, account, "POST", form, formType, headers, timeoutMs = 7_000) { response ->
            val challenges = if (response.code == 401) response.headers("WWW-Authenticate")
                .take(8).filter { it.length <= 8192 } else emptyList()
            // The .torrent parser has the same 10 MiB cap. Only the authorized
            // reply can supply a definition.
            val body = if (response.code == 200 && authorization != null &&
                response.body.contentLength() <= TorrentMetainfoReader.MAX_BYTES)
                response.body.byteStream().readTorrentDefinition() else null
            Reply(response.code, body, challenges)
        }
    }
}
