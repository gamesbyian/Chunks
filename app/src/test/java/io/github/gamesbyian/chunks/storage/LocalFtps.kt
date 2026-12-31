package io.github.gamesbyian.chunks.storage

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyStore
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/** A small FTP server over explicit TLS for one account, whose certificate is made for this test. */
internal class LocalFtps(private val work: File, private val root: File, private val mlst: Boolean = false, private val offersTls: Boolean = true) : Closeable {
    val user = "ftps-user"
    val password = "disposable pass"
    /** Every command as received, with anything read before encryption marked. */
    val commands: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Ends the connections once this many bytes of an upload have arrived. */
    @Volatile var cutAfter = Long.MAX_VALUE
    @Volatile var beforeRead: (File) -> Unit = {}
    private val store = certificate(work)
    private val tls = SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        .apply { init(store, PASSWORD) }.keyManagers, null, null) }
    private val server = ServerSocket(0, 50, LOOPBACK)
    val port get() = server.localPort

    init {
        thread(isDaemon = true) {
            while (true) { val client = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) { client.use { try { serve(it) } catch (_: Exception) { } } } }
        }
    }

    private fun line(input: InputStream): String? {
        val text = StringBuilder()
        while (true) { val next = input.read(); if (next < 0) return null; if (next == '\n'.code) return text.toString().trimEnd('\r'); text.append(next.toChar()) }
    }

    private fun serve(raw: Socket) {
        var socket = raw
        fun say(text: String) { socket.getOutputStream().apply { write((text + "\r\n").toByteArray()); flush() } }
        var data: ServerSocket? = null
        var renaming: File? = null
        say("220-Welcome\r\n220 ready")
        while (true) {
            val command = line(socket.getInputStream())?.toByteArray(Charsets.ISO_8859_1)?.toString(Charsets.UTF_8) ?: return
            commands += if (socket === raw) "PLAIN $command" else command
            val argument = command.substringAfter(' ', "")
            val file = File(root, argument.removePrefix("/"))
            fun send(use: (SSLSocket) -> Unit) {
                say("150 go")
                requireNotNull(data).use { listening -> listening.accept().use { (tls.socketFactory.createSocket(it, NAME, 0, false) as SSLSocket)
                    .apply { useClientMode = false }.use(use) } }
                say("226 done")
            }
            fun store(append: Boolean) = send { from ->
                java.io.FileOutputStream(file, append).use { to ->
                    val block = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = from.inputStream.read(block)
                        if (count < 0) break
                        to.write(block, 0, count)
                        total += count
                        if (total > cutAfter) { raw.close(); throw IOException("cut") }
                    }
                }
            }
            when (command.substringBefore(' ')) {
                "AUTH" -> if (!offersTls) say("502 no") else {
                    say("234 go")
                    socket = (tls.socketFactory.createSocket(raw, NAME, 0, true) as SSLSocket).apply { useClientMode = false }
                }
                "USER" -> say("331 password")
                "PASS" -> say(if (argument == password) "230 in" else "530 no")
                "FEAT" -> say("211-Features\r\n UTF8\r\n SIZE\r\n" + (if (mlst) " MLST type*;size*;\r\n" else "") + "211 End")
                "OPTS", "PBSZ", "PROT", "TYPE" -> say("200 ok")
                "EPSV" -> { data = ServerSocket(0, 1, LOOPBACK); say("229 Extended (|||${data!!.localPort}|)") }
                "MLST" -> say(if (!file.exists()) "550 none" else "250-Listing\r\n type=${if (file.isDirectory) "dir" else "file"};size=${file.length()}; $argument\r\n250 End")
                "CWD" -> say(if (file.isDirectory) "250 ok" else "550 none")
                "SIZE" -> say(if (file.isFile) "213 ${file.length()}" else "550 none")
                "MKD" -> say(if (file.mkdir()) "257 \"$argument\"" else "550 no")
                "DELE" -> say(if (file.delete()) "250 ok" else "550 no")
                "RNFR" -> { renaming = file; say("350 to") }
                "RNTO" -> say(if (requireNotNull(renaming).renameTo(file)) "250 ok" else "550 no")
                "RETR" -> if (!file.isFile) say("550 none") else try {
                    beforeRead(file)
                    send { to -> file.inputStream().use { it.copyTo(to.outputStream) } }
                }
                    catch (_: IOException) { say("426 ended early") }
                "STOR" -> store(false)
                "APPE" -> store(true)
                else -> say("502 no")
            }
        }
    }

    fun client(password: String = this.password, trusted: Boolean = true, owner: () -> Boolean = { true }) =
        client(port, user, password, "/disk/", store.takeIf { trusted }, owner = owner)

    override fun close() = server.close()

    companion object {
        private val LOOPBACK = InetAddress.getByName("127.0.0.1")
        private val PASSWORD = "changeit".toCharArray()
        const val NAME = "ftps.test"

        /** A certificate for [NAME], and only for it. */
        private fun certificate(work: File): KeyStore {
            val file = File(work, "ftps-${System.nanoTime()}.p12")
            val made = ProcessBuilder(File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "s", "-keyalg", "RSA",
                "-dname", "CN=$NAME", "-ext", "san=dns:$NAME", "-storetype", "PKCS12", "-storepass", "changeit", "-keystore", file.path)
                .redirectErrorStream(true).start()
            made.inputStream.readBytes()
            check(made.waitFor() == 0)
            return store(file)
        }

        fun store(file: File): KeyStore = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD) } }

        /** The production client, except that the name leads to this machine and only [trust] is trusted. */
        fun client(
            port: Int, user: String, password: String, folder: String, trust: KeyStore?, name: String = NAME,
            owner: () -> Boolean = { true }
        ): FtpsClient {
            val factory = trust?.let { from -> SSLContext.getInstance("TLS").apply { init(null, TrustManagerFactory
                .getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null); setCertificateEntry("s", from.getCertificate("s")) }) }.trustManagers, null) } }
            val place = requireNotNull(FtpsPlace.review("ftps://$name:$port$folder", user, password))
            val public = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
            val sockets = { _: InetAddress, _: Int -> object : Socket() {
                // As the app's own sockets do.
                override fun getPort() = if (isConnected) port else super.getPort()
                override fun connect(endpoint: SocketAddress, timeout: Int) = super.connect(InetSocketAddress(LOOPBACK, (endpoint as InetSocketAddress).port), timeout)
            } }
            // One factory for all connections of a client, as in the app, so TLS sessions can be resumed.
            val shared = factory?.socketFactory
            return if (shared != null) FtpsClient(place, { listOf(public) }, sockets, owner) { shared }
            else FtpsClient(place, { listOf(public) }, sockets, owner)
        }
    }
}
