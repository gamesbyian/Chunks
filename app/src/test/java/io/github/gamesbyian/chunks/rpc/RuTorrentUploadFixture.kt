package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType

/** Optional hosted-form interoperability retained for explicit diagnostics and loopback tests. */
internal class RuTorrentUploadFixture(
    private val auth: RemoteCredentials,
    private val remote: RTorrentRemote = RTorrentRemote(auth)
) {
    private val endpoint = URI(RemoteEndpointHints.rpcAddress(auth.endpoint))

    /**
     * ruTorrent's own upload endpoint, derived only when the RPC address is
     * ruTorrent's HTTP-RPC plugin on the same host. Null for plain RPC gateways.
     */
    fun address(): URI? {
        val suffix = "/plugins/httprpc/action.php"
        val path = endpoint.rawPath ?: return null
        if (!path.endsWith(suffix)) return null
        // endpoint.rawPath is already percent encoded; the multi-argument URI
        // constructor would encode '%' again and break hosted account roots.
        val rawUploadPath = path.removeSuffix(suffix) + "/php/addtorrent.php"
        return URI.create("${endpoint.scheme}://${endpoint.rawAuthority}$rawUploadPath")
    }

    /**
     * Stopped Add through ruTorrent's upload form, for hosts that acknowledge
     * but drop XML-RPC `load.*` requests. Same contract as [RTorrentRemote.loadStoppedTorrentBytes]:
     * explicit parent folder (`d.directory.set` semantics), duplicate preflight,
     * no retry, and success only after exact-hash readback of hash, folder and
     * stopped state. A transport failure after sending is Uncertain.
     */
    suspend fun loadStopped(torrentBytes: ByteArray, destination: String): RemoteAddOutcome {
        val hash = TorrentMetainfoReader.preview(torrentBytes).infoHashV1
        val plan = StoppedRemoteAddPlan.fromMagnet("magnet:?xt=urn:btih:" + hash, destination)
        val upload = address() ?: throw IllegalStateException("This client has no ruTorrent upload endpoint")
        if (remote.listTransfers("main").any { it.hash.equals(hash, ignoreCase = true) }) {
            return RemoteAddOutcome.AlreadyPresent(hash)
        }
        if (remote.lookupName(hash) != null) return RemoteAddOutcome.AlreadyPresent(hash)
        try {
            postRuTorrentUpload(upload, plan.destination, torrentBytes)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Upload may have been applied despite a broken gateway response.
            return RemoteAddOutcome.Uncertain(hash)
        }
        // ruTorrent's reply text is not proof; only the server's own state is.
        for (attempt in 1..10) {
            val outcome = remote.reconcileStoppedAdd(plan)
            if (outcome !is RemoteAddOutcome.PendingVerification) return outcome
            kotlinx.coroutines.delay(500)
        }
        return RemoteAddOutcome.PendingVerification(hash)
    }

    private suspend fun postRuTorrentUpload(upload: URI, destination: String, torrentBytes: ByteArray) =
        withContext(Dispatchers.IO) {
            val boundary = "----chunks" + java.util.UUID.randomUUID().toString().replace("-", "")
            val head = buildString {
                fun field(name: String, value: String) {
                    append("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
                }
                field("dir_edit", destination)
                field("torrents_start_stopped", "1")
                append("--$boundary\r\nContent-Disposition: form-data; name=\"torrent_file\"; ")
                append("filename=\"chunks.torrent\"\r\nContent-Type: application/x-bittorrent\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)
            val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.US_ASCII)
            val target = (upload.rawPath ?: "/") + (upload.rawQuery?.let { "?" + it } ?: "")
            // Preauthorize at the upload resource, then send the reviewed form once.
            val authorization = RTorrentWriteAuthorization.auxiliary(upload, auth, target)
            val body = ByteArray(head.size + torrentBytes.size + tail.size)
            head.copyInto(body)
            torrentBytes.copyInto(body, head.size)
            tail.copyInto(body, head.size + torrentBytes.size)
            ClientRpcHttp.exchange(upload, auth.username, "POST", body,
                "multipart/form-data; boundary=$boundary".toMediaType(),
                mapOf("Authorization" to authorization), readTimeoutMs = 30_000) { response ->
                if (response.code !in 200..399) throw IOException("ruTorrent upload returned HTTP ${response.code}")
                // Only independent registration readback supplies result evidence.
            }
        }
}
