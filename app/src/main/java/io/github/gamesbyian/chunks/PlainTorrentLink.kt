package io.github.gamesbyian.chunks

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.SocketFactory

/**
 * O022: one http:// torrent link the person typed, pasted or shared. The whole address is readable on the way, so
 * anything that could be a login or private key is refused before a request exists. This errs towards refusal.
 */
internal object PlainTorrentLink {
    const val PRIVATE = "This http:// link may contain a private key or sign-in, which anyone on the way could read. Chunks did " +
        "not use it. Use the site's https:// link, or open the link in your browser and share the downloaded .torrent."

    fun isPlain(uri: URI) = uri.scheme.equals("http", ignoreCase = true)

    fun mayCarrySecret(uri: URI): Boolean {
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null || uri.host == null) return true
        val path = uri.path.orEmpty()
        if (path.any { it.isISOControl() || it == '%' || it == ';' || it == '=' || it == '@' || it == '\\' }) return true
        val runs = (uri.host.orEmpty() + "/" + path).split(SEPARATOR).filter { it.isNotEmpty() }
        return runs.any(::looksRandom) || runs.any { it.lowercase(java.util.Locale.ROOT) in SECRET_WORDS }
    }

    /** Names such as debian12netinst pass. Hashes, keys, UUIDs and long unbroken text do not. */
    private fun looksRandom(run: String): Boolean {
        if (run.length >= 20) return true
        val digits = run.count(Char::isDigit)
        if (digits == run.length) return run.length >= 12
        if (run.length < 8 || digits == 0) return false
        val hex = run.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        val switches = run.zipWithNext().count { (a, b) -> a.isDigit() != b.isDigit() }
        return hex || switches >= 3
    }

    private val SEPARATOR = Regex("[^\\p{L}\\p{N}]+")
    private val SECRET_WORDS = setOf("passkey", "authkey", "torrentpass", "token", "apikey", "rsskey", "secret", "auth", "login", "password")

    /**
     * One GET on a socket whose address was checked. Written by hand because Android rightly blocks unencrypted
     * requests for the rest of the app. Version 1.0 and a refused transfer coding keep the reply a plain byte stream.
     */
    fun get(uri: URI, address: InetAddress, sockets: SocketFactory, timeoutMs: Int, current: () -> Unit): TorrentLinkHop {
        require(isPlain(uri) && !mayCarrySecret(uri))
        val port = if (uri.port == -1) 80 else uri.port
        val deadline = System.nanoTime() + timeoutMs * 2_000_000L
        val socket = sockets.createSocket()
        try {
            socket.connect(InetSocketAddress(address, port), timeoutMs)
            socket.soTimeout = timeoutMs
            current()
            val host = uri.host + if (uri.port == -1 || uri.port == 80) "" else ":${uri.port}"
            val path = uri.toASCIIString().let { text -> URI(text).rawPath }.orEmpty().ifEmpty { "/" }
            socket.getOutputStream().apply {
                write(("GET $path HTTP/1.0\r\nHost: $host\r\nAccept: application/x-bittorrent, application/octet-stream;q=0.9, */*;q=0.1\r\n" +
                    "Accept-Encoding: identity\r\nUser-Agent: Chunks\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                flush()
            }
            return Reply(socket, Bounded(BufferedInputStream(socket.getInputStream()), socket, deadline, timeoutMs))
        } catch (failure: Exception) {
            socket.close()
            throw failure
        }
    }

    /** Each read is bounded by the time left, so a slow drip cannot hold the request open. */
    private class Bounded(private val input: InputStream, private val socket: Socket, private val deadline: Long,
                          private val timeoutMs: Int) : InputStream() {
        private fun arm() {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) throw java.net.SocketTimeoutException("Reply took too long")
            socket.soTimeout = minOf(left, timeoutMs.toLong()).toInt()
        }
        override fun read(): Int { arm(); return input.read() }
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int { arm(); return input.read(bytes, offset, count) }
    }

    private class Reply(private val socket: Socket, private val input: InputStream) : TorrentLinkHop {
        private val headers = HashMap<String, String>()
        override val status: Int
        override val contentLength: Long
        private var budget = 32 * 1024

        init {
            status = STATUS.matchEntire(line())?.groupValues?.get(1)?.toInt() ?: throw unexpected()
            while (true) {
                val text = line()
                if (text.isEmpty()) break
                val name = text.substringBefore(':', "").lowercase(java.util.Locale.ROOT)
                if (name.isEmpty() || name.any { it.isWhitespace() }) throw unexpected()
                val value = text.substringAfter(':').trim()
                if (headers.put(name, value).let { it != null && it != value } && name in SINGLE) throw unexpected()
            }
            if (headers["transfer-encoding"] != null || (headers["content-encoding"] ?: "identity") != "identity") throw unexpected()
            contentLength = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw unexpected() } ?: -1L
        }

        private fun line(): String {
            val out = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0 || --budget < 0) throw unexpected()
                if (c == '\n'.code) return out.removeSuffix("\r").toString()
                out.append(c.toChar())
            }
        }

        override fun header(name: String) = headers[name.lowercase(java.util.Locale.ROOT)]

        /** A reply that ends early is an error, never a shorter file. */
        override fun body(): InputStream = object : InputStream() {
            private var left = contentLength
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                if (left == 0L) return -1
                val n = input.read(bytes, offset, if (left < 0) count else minOf(left, count.toLong()).toInt())
                if (n < 0 && left > 0) throw IOException("Reply ended early")
                if (left > 0) left -= n
                return n
            }
        }

        override fun close() = socket.close()
        private fun unexpected() = TorrentLinkTransportRefusal(TorrentLinkResult.UNEXPECTED)
    }

    private val STATUS = Regex("HTTP/1\\.[01] ([1-5][0-9]{2})(?: .*)?")
    private val SINGLE = setOf("content-length", "location", "transfer-encoding", "content-encoding")
}
