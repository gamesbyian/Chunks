package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** The pinned HTTPS connection replaced by loopback to the disposable WebDAV server. */
internal class WebDavLoopback(private val port: Int = 20896) : TorrentLinkTransport {
    val verbs = mutableListOf<String>()
    /** Upload bytes sent in accepted or refused requests, not counting a deliberate cut. */
    var uploaded = 0L
    /** The next upload stops after this many bytes, leaving the server what it had received. */
    @Volatile var cutUploadAfter: Int? = null
    /** The next larger range loses its connection after this many bytes. */
    @Volatile var cutRangeAfter: Int? = null
    /** The next download body fails after this many bytes, as after a dropped connection. */
    @Volatile var cutDownloadAfter: Int? = null
    /** Answers every ranged upload with this status, as a proxy might; 0 drops the connection. */
    var rangeAnswer: Int? = null
    /** The upload of the piece with this name loses its connection halfway. */
    @Volatile var cutPiece: String? = null
    /** The next join of pieces happens, but its answer is lost. */
    @Volatile var loseJoin = false
    /** An earlier join finishes just before the next one is asked for. */
    @Volatile var joinedBefore = false
    /** Answers every request to join pieces, or to list them, with this. */
    var joinAnswer: Int? = null
    var listAnswer: Int? = null
    /** Sends the next piece, but loses the answer until after the folder was listed: it is refused as already there. */
    var pieceArrives = false
    /** Opens the next folder for pieces, but a gateway in front of the server gives up waiting. */
    var gatewayOnOpen = false
    /** Refuses the folder that would collect pieces, as a server without them does. */
    var refusePieces: Int? = null
    /** Answers this many uploads of a piece with [pieceAnswer]. */
    var failPieces = 0
    var pieceAnswer = 412
    val ranges = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    private fun local(uri: URI) = URI("http://127.0.0.1:$port" + uri.rawPath)

    private fun hop(connection: HttpURLConnection) = object : TorrentLinkHop {
        override val status = connection.responseCode
        override val contentLength = connection.contentLengthLong
        override fun header(name: String): String? = connection.getHeaderField(name)
        override fun body(): InputStream = if (status >= 400) connection.errorStream else connection.inputStream
        override fun close() = connection.disconnect()
    }

    private fun send(uri: URI, verb: String, headers: Map<String, String>, body: ByteArray?): TorrentLinkHop {
        verbs += verb
        val request = HttpRequest.newBuilder(local(uri))
        headers.forEach { (name, value) ->
            request.header(name, if (name == "Destination") local(URI(value)).toASCIIString() else value)
        }
        val response = http.send(request.method(verb, body?.let(HttpRequest.BodyPublishers::ofByteArray)
            ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray())
        return object : TorrentLinkHop {
            override val status = response.statusCode()
            override val contentLength = response.body().size.toLong()
            override fun header(name: String): String? = response.headers().firstValue(name).orElse(null)
            override fun body() = response.body().inputStream()
            override fun close() = Unit
        }
    }

    override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Missing authorization")

    override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>): TorrentLinkHop {
        verbs += "GET"
        val connection = local(uri).toURL().openConnection() as HttpURLConnection
        headers.forEach(connection::setRequestProperty)
        headers["Range"]?.let(ranges::add)
        val answer = hop(connection)
        val cut = cutDownloadAfter?.also { cutDownloadAfter = null } ?: return answer
        return object : TorrentLinkHop by answer {
            override fun body(): InputStream = object : java.io.FilterInputStream(answer.body()) {
                private var left = cut
                override fun read(into: ByteArray, at: Int, length: Int): Int {
                    if (left == 0) throw java.io.IOException("Connection dropped")
                    val count = super.read(into, at, minOf(length, left))
                    if (count > 0) left -= count
                    return count
                }
            }
        }
    }

    override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                      current: () -> Boolean) =
        send(uri, "PROPFIND", mapOf("Authorization" to authorization, "Depth" to "0"), PROPERTIES)

    override fun davCommand(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                            method: String, headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop {
        check(current())
        refusePieces?.let { if ("/uploads/" in uri.rawPath) return answer(it) }
        if (gatewayOnOpen && method == "MKCOL" && "/uploads/" in uri.rawPath) {
            gatewayOnOpen = false
            check(send(uri, method, mapOf("Authorization" to authorization) + headers, null).status == 201)
            return answer(504)
        }
        if (method == "MOVE" && uri.rawPath.endsWith("/.file")) joinAnswer?.let { return answer(it) }
        if (method == "PROPFIND" && "/uploads/" in uri.rawPath && headers["Depth"] == "1") listAnswer?.let { return answer(it) }
        if (joinedBefore && method == "MOVE" && uri.rawPath.endsWith("/.file")) {
            joinedBefore = false
            check(send(uri, method, mapOf("Authorization" to authorization) + headers, null).status == 201)
        }
        if (loseJoin && method == "MOVE" && uri.rawPath.endsWith("/.file")) {
            loseJoin = false
            check(send(uri, method, mapOf("Authorization" to authorization) + headers, null).status == 201)
            throw IOException("Connection lost")
        }
        return send(uri, method, mapOf("Authorization" to authorization) + headers,
            PROPERTIES.takeIf { method == "PROPFIND" })
    }

    private fun answer(code: Int) = object : TorrentLinkHop {
        override val status = code
        override val contentLength = 0L
        override fun header(name: String): String? = null
        override fun body() = InputStream.nullInputStream()
        override fun close() = Unit
    }

    override fun createDavStream(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                 size: Long, source: InputStream, progress: (Long) -> Unit,
                                 range: io.github.gamesbyian.chunks.DavRange?, headers: Map<String, String>,
                                 current: () -> Boolean): TorrentLinkHop {
        check(current())
        if (failPieces > 0 && "/uploads/" in uri.rawPath) {
            failPieces--
            return answer(pieceAnswer)
        }
        if (pieceArrives && "/uploads/" in uri.rawPath) {
            pieceArrives = false
            createDavStream(uri, addresses, timeoutMs, authorization, size, source, {}, range, headers, current).close()
            return answer(412)
        }
        if (cutPiece != null && uri.rawPath.endsWith("/$cutPiece")) {
            cutPiece = null
            source.readNBytes((size / 2).toInt())
            throw IOException("Connection lost")
        }
        verbs += if (range == null) "PUT" else "PUT-RANGE"
        if (range != null) rangeAnswer?.let { answer ->
            if (answer == 0) throw IOException("Connection reset")
            return answer(answer)
        }
        val connection = local(uri).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "PUT"
        connection.setRequestProperty("Authorization", authorization)
        headers.forEach { (name, value) ->
            connection.setRequestProperty(name, if (name == "Destination") local(URI(value)).toASCIIString() else value)
        }
        if (range == null) connection.setRequestProperty("If-None-Match", "*")
        else connection.setRequestProperty("Content-Range", "bytes ${range.start}-${range.start + size - 1}/${range.total}")
        connection.doOutput = true
        val cut = (if (range == null) cutUploadAfter?.also { cutUploadAfter = null } else cutRangeAfter?.takeIf { it < size }
            ?.also { cutRangeAfter = null })
        if (cut != null && range != null) {
            // The connection drops inside a range the server is already writing.
            java.net.Socket("127.0.0.1", port).use { socket ->
                socket.getOutputStream().apply {
                    write(("PUT ${uri.rawPath} HTTP/1.1\r\nHost: localhost\r\nAuthorization: $authorization\r\n" +
                        "Content-Length: $size\r\nContent-Range: bytes ${range.start}-${range.start + size - 1}/${range.total}\r\n\r\n").encodeToByteArray())
                    write(source.readNBytes(cut))
                    flush()
                }
            }
            throw IOException("Connection lost")
        }
        if (cut != null) {
            // Declare only what will arrive, so the server keeps a short file as after a dropped connection.
            connection.setFixedLengthStreamingMode(cut)
            connection.outputStream.use { it.write(source.readNBytes(cut)) }
            connection.responseCode
            throw IOException("Connection lost")
        }
        connection.setFixedLengthStreamingMode(size)
        // Exactly the declared bytes: a range is only part of its source.
        connection.outputStream.use { out ->
            val block = ByteArray(64 * 1024)
            var left = size
            while (left > 0) {
                val count = source.read(block, 0, minOf(left, block.size.toLong()).toInt())
                if (count <= 0) throw IOException("The source ended early")
                out.write(block, 0, count)
                uploaded += count
                left -= count
            }
        }
        progress(size)
        return hop(connection)
    }

    private companion object {
        val PROPERTIES = """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/></D:prop></D:propfind>""".encodeToByteArray()
    }
}
