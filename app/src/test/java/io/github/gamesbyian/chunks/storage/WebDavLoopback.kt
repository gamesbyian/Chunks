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
internal class WebDavLoopback : TorrentLinkTransport {
    val verbs = mutableListOf<String>()
    /** The next upload stops after this many bytes, leaving the server what it had received. */
    @Volatile var cutUploadAfter: Int? = null
    /** The next download body fails after this many bytes, as after a dropped connection. */
    @Volatile var cutDownloadAfter: Int? = null
    val ranges = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    private fun local(uri: URI) = URI("http://127.0.0.1:20896" + uri.rawPath)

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
        return send(uri, method, mapOf("Authorization" to authorization) + headers,
            PROPERTIES.takeIf { method == "PROPFIND" })
    }

    override fun createDavStream(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                 size: Long, source: InputStream, progress: (Long) -> Unit,
                                 current: () -> Boolean): TorrentLinkHop {
        check(current())
        verbs += "PUT"
        val connection = local(uri).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "PUT"
        connection.setRequestProperty("Authorization", authorization)
        connection.setRequestProperty("If-None-Match", "*")
        connection.doOutput = true
        val cut = cutUploadAfter?.also { cutUploadAfter = null }
        if (cut != null) {
            // Declare only what will arrive, so the server keeps a short file as after a dropped connection.
            connection.setFixedLengthStreamingMode(cut)
            connection.outputStream.use { it.write(source.readNBytes(cut)) }
            connection.responseCode
            throw IOException("Connection lost")
        }
        connection.setFixedLengthStreamingMode(size)
        connection.outputStream.use { source.copyTo(it) }
        progress(size)
        return hop(connection)
    }

    private companion object {
        val PROPERTIES = """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/></D:prop></D:propfind>""".encodeToByteArray()
    }
}
