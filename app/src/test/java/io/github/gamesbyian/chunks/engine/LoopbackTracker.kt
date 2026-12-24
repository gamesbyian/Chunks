package io.github.gamesbyian.chunks.engine

import java.net.InetSocketAddress

/**
 * Minimal BEP 3/23 HTTP tracker bound to loopback for one test: records each
 * announcer's loopback address and port and returns the other peers in
 * compact form. Never reachable off the runner; holds no real swarm data.
 */
internal class LoopbackTracker : AutoCloseable {
    /** Only well-formed first announces. Repeat and stop events cannot satisfy a start witness. */
    val starts = java.util.concurrent.atomic.AtomicInteger()
    private val peers = java.util.concurrent.ConcurrentHashMap<String, MutableSet<InetSocketAddress>>()
    /** Clients are served apart: one that never finishes its request must not hold back every other announce. */
    private val workers = java.util.concurrent.Executors.newCachedThreadPool { Thread(it, "loopback-tracker").apply { isDaemon = true } }
    private val server = com.sun.net.httpserver.HttpServer.create(
        InetSocketAddress("127.0.0.1", 0), 8).apply {
        createContext("/announce") { exchange ->
            val query = exchange.requestURI.rawQuery.orEmpty().split('&')
                .mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 } }
                .associate { (key, value) -> key to value }
            val infoHash = query["info_hash"]?.let(::percentDecodedHex)
            val port = query["port"]?.toIntOrNull()
            val body = if (infoHash == null || port == null || port !in 1..65535) {
                bencodedFailure("bad announce")
            } else {
                val self = InetSocketAddress(exchange.remoteAddress.address, port)
                val swarm = peers.computeIfAbsent(infoHash) {
                    java.util.Collections.synchronizedSet(LinkedHashSet())
                }
                if (query["event"] == "stopped") swarm.remove(self) else swarm.add(self)
                if (query["event"] == "started") starts.incrementAndGet()
                announces.incrementAndGet()
                val compact = java.io.ByteArrayOutputStream()
                synchronized(swarm) {
                    swarm.filter { it != self }.forEach { peer ->
                        compact.write(peer.address.address)
                        compact.write(peer.port shr 8)
                        compact.write(peer.port and 0xff)
                    }
                }
                val bytes = compact.toByteArray()
                "d8:intervali5e12:min intervali1e5:peers${bytes.size}:".toByteArray(Charsets.ISO_8859_1) +
                    bytes + "e".toByteArray()
            }
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        executor = workers
        start()
    }

    /** Every well-formed announce received, from any client. */
    val announces = java.util.concurrent.atomic.AtomicInteger()

    private val front = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
    val announceUrl = "http://127.0.0.1:${front.localPort}/announce"

    private fun bencodedFailure(reason: String) =
        "d14:failure reason${reason.length}:${reason}e".toByteArray()

    private fun percentDecodedHex(raw: String): String? {
        val out = java.io.ByteArrayOutputStream()
        var index = 0
        while (index < raw.length) {
            val c = raw[index]
            if (c == '%' && index + 2 < raw.length) {
                out.write(raw.substring(index + 1, index + 3).toInt(16))
                index += 3
            } else {
                out.write(c.code)
                index++
            }
        }
        val bytes = out.toByteArray()
        return if (bytes.size == 20) bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) } else null
    }

    /** Every connection to this tracker: whether this process holds its other end, and the bytes still queued. */
    fun connections(): List<String> = runCatching {
        val port = "%04X".format(front.localPort)
        val own = java.io.File("/proc/self/fd").listFiles().orEmpty().mapNotNull {
            runCatching { java.nio.file.Files.readSymbolicLink(it.toPath()).toString() }.getOrNull()
        }.toSet()
        listOf("/proc/net/tcp", "/proc/net/tcp6").flatMap { java.io.File(it).readLines().drop(1) }
            .map { it.trim().split(Regex("\\s+")) }
            .filter { it[2].endsWith(":$port") }
            .map { "state=${it[3]} queued=${it[4]} uid=${it[7]} thisProcess=${"socket:[${it[9]}]" in own}" }
    }.getOrElse { listOf(it.javaClass.simpleName) }

    /** Each announcer's request exactly as it arrived, with its arrival times: evidence when one never finishes. */
    private val arrived = java.util.concurrent.ConcurrentLinkedQueue<StringBuffer>()
    fun received(): List<String> = arrived.map { it.toString() }

    private fun relay(client: java.net.Socket) {
        val log = StringBuffer().also(arrived::add)
        val began = System.nanoTime()
        java.net.Socket("127.0.0.1", server.address.port).use { inner ->
            workers.execute {
                runCatching {
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = client.getInputStream().read(buffer)
                        log.append("[${(System.nanoTime() - began) / 1_000_000} ms, $count] ")
                        if (count < 0) break
                        for (at in 0 until count) buffer[at].toInt().let {
                            log.append(when (it) { 13 -> "<CR>"; 10 -> "<LF>"; in 32..126 -> it.toChar(); else -> "<$it>" })
                        }
                        inner.getOutputStream().write(buffer, 0, count)
                    }
                    inner.shutdownOutput()
                }.onFailure { log.append("$it") }
            }
            client.use { runCatching { inner.getInputStream().copyTo(it.getOutputStream()) } }
        }
    }

    init {
        workers.execute {
            while (!front.isClosed) {
                val client = runCatching { front.accept() }.getOrNull() ?: continue
                workers.execute { runCatching { relay(client) } }
            }
        }
    }

    override fun close() { front.close(); server.stop(0); workers.shutdownNow() }
}
