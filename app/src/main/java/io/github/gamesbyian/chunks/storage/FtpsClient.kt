package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.HomeServices
import io.github.gamesbyian.chunks.PinnedTorrentSocketFactory
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.defaultTorrentLinkResolver
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.cert.CertificateException
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import io.github.gamesbyian.chunks.l10n.tr

/** One existing folder on a server, with the account and password that open it. */
internal sealed interface ServerPlace

/** An existing folder on an FTP server reached only over TLS. Port 990 is encrypted from the start, any other after AUTH TLS. */
internal class FtpsPlace private constructor(val uri: URI, val user: String, internal val password: String) : ServerPlace {
    override fun toString() = "FTPS place (private)"

    val host: String get() = uri.host
    val port: Int get() = if (uri.port == -1) 21 else uri.port
    /** The folder's path without a closing slash, so the top folder is empty. */
    val root: String get() = uri.path.trimEnd('/')

    companion object {
        fun review(address: String, user: String, password: String): FtpsPlace? = runCatching {
            val uri = URI(address.trim())
            val path = uri.rawPath.orEmpty()
            require(uri.scheme.equals("ftps", true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.port != 0 &&
                uri.port <= 65535 && uri.rawQuery == null && uri.rawFragment == null && path.length in 1..1024 &&
                path.startsWith('/') && path.endsWith('/') && !path.contains("//") &&
                uri.path.split('/').none { it == "." || it == ".." || '\\' in it || '\uFFFD' in it || it.any(Char::isISOControl) } &&
                !Regex("%2f|%5c", RegexOption.IGNORE_CASE).containsMatchIn(path))
            require(user.length in 1..128 && user.none(Char::isISOControl) && password.length in 1..512 && password.none(Char::isISOControl))
            FtpsPlace(uri, user, password)
        }.getOrNull()
    }
}

/**
 * The few FTP commands a folder delivery needs, on one connection. The sign-in, every command and every byte of a file
 * travel inside TLS with a certificate Android trusts for this exact host. Nothing is sent before that, and the
 * server cannot move a file's connection to another address.
 */
internal class FtpsClient(
    private val place: FtpsPlace,
    resolve: ((String) -> List<InetAddress>)? = null,
    private val sockets: ((InetAddress, Int) -> Socket)? = null,
    private val owner: () -> Boolean = { true },
    tls: () -> SSLSocketFactory = { SSLSocketFactory.getDefault() as SSLSocketFactory }
) : Closeable {
    enum class Kind { FILE, FOLDER }

    /** The server's own answer, without its text, which may name accounts and paths. */
    class Refused(val code: Int) : IOException(tr("storage.ftps_client.the_ftps_server_answered", "The FTPS server answered {code}", code))

    private class Reply(val code: Int, val text: String)
    private class ControlChannel(val socket: SSLSocket) {
        val input: InputStream = socket.inputStream.buffered()
    }

    private val lease = WebTraffic.DELIVERY.lease()
    private val resolve = resolve ?: lease.defaultTorrentLinkResolver()
    private val tlsFactory by lazy(LazyThreadSafetyMode.NONE, tls)
    private val permitted = HomeServices.peerPermission(place.uri, HomeServices.Use.WEBDAV)
    private var address: InetAddress? = null
    private var plain: Socket? = null
    private var control: ControlChannel? = null
    private var supportsMlst = false
    private var protocol = "TLSv1.2"
    private var replyLine = ByteArray(256)

    private fun requireCurrent() {
        if (!owner()) throw IOException(tr("common.delivery_paused", "Delivery paused"))
        if (!lease.current()) throw IOException(tr("common.route_changed", "Route changed"))
    }

    private fun socket(ip: InetAddress, port: Int): Socket {
        requireCurrent()
        val made = sockets?.invoke(ip, port) ?: PinnedTorrentSocketFactory(setOf(ip), port, lease.route()?.forHost(place.host),
            permitted, namedPort = place.port).createSocket()
        try {
            made.keepAlive = true
            requireCurrent()
            made.connect(InetSocketAddress(ip, port), CONNECT_MS)
            made.soTimeout = REPLY_MS
        } catch (failure: Exception) {
            made.close()
            throw failure
        }
        return made
    }

    /**
     * Every connection names the same host and port, its socket included, so a file's connection resumes the first
     * one's TLS session. Many servers require that, since it shows both belong to the same client. A TLS 1.3 session can
     * be resumed only once and an upload never receives another, so 1.3 is used only where the server refuses 1.2.
     */
    private fun secure(raw: Socket): SSLSocket {
        requireCurrent()
        val made = tlsFactory.createSocket(raw, place.host, place.port, true) as SSLSocket
        made.sslParameters = made.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        made.enabledProtocols = arrayOf(protocol)
        try { made.startHandshake() } catch (failure: SSLException) {
            made.close()
            if (generateSequence<Throwable>(failure) { it.cause }.take(8).any { it is CertificateException || it is javax.net.ssl.SSLPeerUnverifiedException })
                throw FolderDelivery.Conflict(tr("storage.ftps_client.android_does_not_trust_the_certificate_of",
                    "Android does not trust the certificate of {host}. Nothing was sent.",
                    place.host))
            throw failure
        }
        return made
    }

    /** Signs in once. Everything else needs it first. */
    fun open(): FtpsClient {
        requireCurrent()
        if (control != null) return this
        val pinned = resolve(place.host)
        requireCurrent()
        if (pinned.isEmpty() || !HomeServices.admits(place.uri, pinned, HomeServices.Use.WEBDAV)) throw IOException(tr("storage.ftps_client.the_ftps_server_is_unavailable",
            "The FTPS server is unavailable"))
        val ip = pinned.first().also { address = it }
        try {
            val socket = try { encrypted(ip) } catch (_: SSLException) {
                close()
                protocol = "TLSv1.3"
                encrypted(ip)
            }
            control = ControlChannel(socket)
            if (place.port == IMPLICIT) expect(reply(input()), 220)
            signIn()
            return this
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun encrypted(ip: InetAddress): SSLSocket {
        val raw = socket(ip, place.port).also { plain = it }
        if (place.port != IMPLICIT) {
            expect(reply(raw.getInputStream()), 220)
            requireCurrent()
            raw.getOutputStream().write("AUTH TLS\r\n".toByteArray())
            if (reply(raw.getInputStream()).code != 234)
                throw FolderDelivery.Conflict(tr("storage.ftps_client.does_not_offer_encryption_on_port_nothing",
                    "{host} does not offer encryption on port {port}. Nothing was sent.",
                    place.host, place.port))
            // Anything already here was not protected and must not be read as if it were.
            if (raw.getInputStream().available() != 0) throw IOException(tr("storage.ftps_client.unexpected_data_before_encryption",
                "Unexpected data before encryption"))
        }
        return secure(raw)
    }

    private fun signIn() {
        val user = ask("USER ${place.user}")
        val signedIn = if (user.code == 331) ask("PASS ${place.password}") else user
        if (signedIn.code == 530 || signedIn.code == 331 || signedIn.code == 332) throw WebDavDelivery.SignInRefused()
        expect(signedIn, 230, 202, 232)
        val features = ask("FEAT").takeIf { it.code == 211 }?.text.orEmpty().uppercase(Locale.ROOT)
        supportsMlst = MLST_FEATURE.containsMatchIn(features)
        if ("UTF8" in features) ask("OPTS UTF8 ON")
        expect(ask("PBSZ 0"), 200)
        if (ask("PROT P").code != 200) throw FolderDelivery.Conflict(tr("storage.ftps_client.does_not_encrypt_files_nothing_was_sent",
            "{host} does not encrypt files. Nothing was sent.",
            place.host))
        expect(ask("TYPE I"), 200)
    }

    private fun input() = (control ?: throw IOException(tr("common.not_connected", "Not connected"))).input

    /** Parse exactly one reply. Post-TLS input preserves buffered bytes for the next reply. */
    private fun reply(input: InputStream): Reply {
        val text = StringBuilder()
        var first: String? = null
        while (true) {
            var length = 0
            while (true) {
                val byte = input.read()
                if (byte < 0) throw IOException(tr("storage.ftps_client.the_ftps_server_ended_the_connection",
                    "The FTPS server ended the connection"))
                if (byte == '\n'.code) break
                if (length == replyLine.size) {
                    if (length == MAX_REPLY_LINE_BYTES) throw IOException(tr("storage.ftps_client.the_ftps_reply_is_too_long",
                        "The FTPS reply is too long"))
                    replyLine = replyLine.copyOf(minOf(length * 2, MAX_REPLY_LINE_BYTES))
                }
                replyLine[length++] = byte.toByte()
            }
            val value = replyLine.decodeToString(endIndex = length).trimEnd('\r')
            if (text.length + value.length > 65_536) throw IOException(tr("storage.ftps_client.the_ftps_reply_is_too_long",
                "The FTPS reply is too long"))
            text.append(value).append('\n')
            val code = value.take(3)
            if (first == null) {
                if (!REPLY_START.matches(value)) throw IOException(tr("storage.ftps_client.not_an_ftp_server", "Not an FTP server"))
                first = code
                if (value.getOrNull(3) != '-') return done(code, text)
            } else if (code == first && (value.length == 3 || value[3] == ' ')) return done(code, text)
        }
    }

    private fun done(code: String, text: StringBuilder): Reply {
        if (code == "421") throw IOException(tr("storage.ftps_client.the_ftps_server_ended_the_connection",
            "The FTPS server ended the connection"))
        return Reply(code.toInt(), text.toString())
    }

    private fun ask(command: String): Reply {
        require(command.none { it == '\r' || it == '\n' || it == '\u0000' })
        val output = (control ?: throw IOException(tr("common.not_connected", "Not connected"))).socket.outputStream
        // Replies already requested still settle on this channel after a route change.
        requireCurrent()
        output.write((command + "\r\n").toByteArray())
        output.flush()
        return reply(input())
    }

    private fun expect(reply: Reply, vararg codes: Int): Reply = if (reply.code in codes) reply else throw Refused(reply.code)

    /** What has this exact name, or null when the server knows nothing there. */
    fun kind(path: String): Kind? {
        open()
        if (path.isEmpty()) return Kind.FOLDER
        if (supportsMlst) {
            val found = ask("MLST $path")
            when (found.code) {
                250 -> when (found.text.lines().getOrNull(1).orEmpty().trimStart().substringBefore(' ').lowercase(Locale.ROOT)
                    .split(';').firstOrNull { it.startsWith("type=") }?.substringAfter('=')) {
                    "file" -> return Kind.FILE
                    "dir", "cdir", "pdir" -> return Kind.FOLDER
                    else -> throw FolderDelivery.Conflict(tr("storage.ftps_client.is_neither_a_file_nor_a_folder",
                        "{path} is neither a file nor a folder.",
                        path))
                }
                550 -> return null
            }
        }
        if (ask("CWD $path").code == 250) return Kind.FOLDER
        val size = ask("SIZE $path")
        return if (size.code == 213) Kind.FILE else if (size.code == 550) null else throw Refused(size.code)
    }

    fun size(path: String): Long {
        open()
        return expect(ask("SIZE $path"), 213).text.drop(4).trim().toLongOrNull()?.takeIf { it >= 0 } ?: throw IOException(tr("storage.ftps_client.the_ftps_server_gave_no_size",
            "The FTPS server gave no size"))
    }

    fun makeFolder(path: String) { open(); expect(ask("MKD $path"), 257, 250) }
    fun remove(path: String) { open(); expect(ask("DELE $path"), 250, 200) }

    /** Some servers replace a file that has the new name, so callers look there first. */
    fun rename(from: String, to: String) {
        open()
        expect(ask("RNFR $from"), 350)
        expect(ask("RNTO $to"), 250)
    }

    /** Lends the file's bytes. [use] tells whether it read them all; the server may object when it did not. */
    fun read(path: String, use: (InputStream) -> Boolean) = transfer("RETR $path") { use(it.inputStream) }

    /** Creates [path], or continues at the end of what is there. */
    fun write(path: String, append: Boolean, use: (OutputStream) -> Unit) =
        transfer((if (append) "APPE " else "STOR ") + path) { use(it.outputStream); it.outputStream.flush(); true }

    private fun transfer(command: String, use: (SSLSocket) -> Boolean) {
        open()
        val ip = requireNotNull(address)
        val raw = socket(ip, dataPort())
        var ended = false
        val whole: Boolean
        try {
            expect(ask(command), 150, 125)
            // Closing sends the end of the file inside TLS, so a cut connection is never taken for a complete one.
            whole = secure(raw).use { use(it) }
            ended = true
        } finally {
            raw.close()
            // Its reply can no longer be told apart from a later one.
            if (!ended) close()
        }
        val result = reply(input())
        if (!whole) { if (result.code !in setOf(226, 250, 426, 450, 451, 551)) throw Refused(result.code) }
        else expect(result, 226, 250)
    }

    /** Only the port is taken from the server. The address stays the one already checked. */
    private fun dataPort(): Int {
        val extended = ask("EPSV")
        val port = if (extended.code == 229) Regex("\\((.)\\1\\1([0-9]{1,5})\\1\\)").find(extended.text)?.groupValues?.get(2)?.toInt()
            else expect(ask("PASV"), 227).text.let { Regex("([0-9]{1,3}),([0-9]{1,3}),([0-9]{1,3}),([0-9]{1,3}),([0-9]{1,3}),([0-9]{1,3})").find(it) }
                ?.groupValues?.let { it[5].toInt() * 256 + it[6].toInt() }
        return port?.takeIf { it in 1024..65535 } ?: throw IOException(tr("storage.ftps_client.the_ftps_server_gave_no_usable_port",
            "The FTPS server gave no usable port"))
    }

    override fun close() {
        runCatching { control?.socket?.close() }
        runCatching { plain?.close() }
        control = null
        plain = null
    }

    private companion object {
        val REPLY_START = Regex("[1-5][0-9]{2}( .*|-.*|)")
        const val MAX_REPLY_LINE_BYTES = 8192
        val MLST_FEATURE = Regex("(?m)^ ?MLST\\b")
        const val IMPLICIT = 990
        const val CONNECT_MS = 15_000
        const val REPLY_MS = 60_000
    }
}
