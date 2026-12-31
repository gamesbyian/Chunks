package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URI
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import io.github.gamesbyian.chunks.l10n.tr

/** JSON POST response policy for the clients using a JSON command envelope. */
internal object ClientJsonPost {
    const val FILE_SEARCH_REPLY_MAX = 4_194_304

    data class Reply(val status: Int, val body: String, val headers: Map<String, List<String>>)
    private val mediaType = "application/json".toMediaType()

    suspend fun exchange(
        endpoint: URI, account: String, payload: ByteArray, searchBounded: Boolean,
        requestHeaders: Map<String, String?>, replyHeaders: List<String>, label: String,
    ): Reply = try {
        ClientRpcHttp.exchange(endpoint, account, "POST", payload, mediaType,
            mapOf("Accept" to "application/json", "Connection" to "close") + requestHeaders) { response ->
            readReply(response, searchBounded, replyHeaders, label)
        }
    } catch (limit: FileSearchLimitReached) {
        throw limit
    } catch (failure: IOException) {
        throw TransportFailure.wrap(tr("rpc.client_json_post.rpc_transport_failed", "{label} RPC transport failed", label), failure)
    }

    private fun readReply(response: Response, searchBounded: Boolean, replyHeaders: List<String>, label: String): Reply {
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
                    if (builder.length > CLIENT_REPLY_MAX) throw IOException(tr("rpc.client_json_post.reply_too_large",
                        "{label} reply too large",
                        label))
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
}
