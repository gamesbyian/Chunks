package io.github.gamesbyian.chunks.rpc

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient
import io.github.gamesbyian.chunks.l10n.tr

/** One saved account at one exact server address. A certificate choice never applies to any other. */
internal data class ClientAccount(val origin: String, val name: String) {
    override fun toString() = "ClientAccount(<redacted>)"

    companion object {
        /** [address] as typed; an address without a scheme is https. Null when it is not one https server. */
        fun of(address: String, name: String): ClientAccount? {
            val text = address.trim().let { if ("://" in it) it else "https://$it" }
            val uri = try { URI(text) } catch (_: Exception) { return null }
            val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
            if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port != -1 && uri.port !in 1..65535) return null
            return ClientAccount("https://$host:${if (uri.port == -1) 443 else uri.port}", name)
        }
    }
}

/** The server showed a certificate other than the one the person chose. Its own type, so it is never "not trusted yet". */
internal class SavedCertificateMismatch : CertificateException(tr("rpc.client_trust.the_servers_certificate_is_not_the_one",
    "The server's certificate is not the one saved for this client"))

/**
 * What the person accepts for one [ClientAccount], instead of the device's authorities: either one imported certificate
 * authority, or up to two exact certificate or public-key fingerprints (two only while a renewal is under way).
 * Host names are still checked by the platform in both cases.
 */
internal class ClientTrust private constructor(val pins: List<String>, val authority: X509Certificate?) {
    override fun toString() = "ClientTrust(<redacted>)"
    override fun equals(other: Any?) = other is ClientTrust && pins == other.pins && authority == other.authority
    override fun hashCode() = 31 * pins.hashCode() + authority.hashCode()

    private val manager: X509TrustManager by lazy {
        if (authority == null) Pinned() else {
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("authority", authority) }
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }.trustManagers
                .filterIsInstance<X509TrustManager>().single()
        }
    }

    /** Kept for the life of this choice: a pooled connection made under another choice has another factory. */
    private val factory: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(manager), null) }.socketFactory
    }

    private fun checkAuthority() {
        try { authority?.checkValidity() } catch (expired: CertificateException) {
            throw SSLException(tr("rpc.client_trust.the_saved_certificate_authority_is_not_valid",
                "The saved certificate authority is not valid now"), expired)
        }
    }

    fun apply(connection: HttpsURLConnection) {
        checkAuthority()
        connection.sslSocketFactory = factory
    }

    fun apply(builder: OkHttpClient.Builder) {
        checkAuthority()
        builder.sslSocketFactory(factory, manager)
    }

    /** The saved fingerprint [certificate] matches, by certificate or by key. */
    fun matched(certificate: X509Certificate): String? {
        val first = pins.firstOrNull() ?: return null
        val certificatePin = certificateDigest(certificate)
        if (first == certificatePin) return first
        val keyPin = keyDigest(certificate)
        return pins.firstOrNull { it == certificatePin || it == keyPin }
    }

    private inner class Pinned : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
            val shown = chain?.firstOrNull() ?: throw CertificateException(tr("rpc.client_trust.no_certificate", "No certificate"))
            if (matched(shown) == null) throw SavedCertificateMismatch()
            shown.checkValidity()
        }
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?): Unit = throw CertificateException(tr("rpc.client_trust.not_a_server",
            "Not a server"))
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        const val MAX_FILE = 64 * 1024
        private val HEX = Regex("[0-9a-f]{64}")

        fun pinned(pins: List<String>): ClientTrust {
            require(pins.size in 1..2 && pins.distinct() == pins && pins.all(HEX::matches))
            return ClientTrust(pins.toList(), null)
        }

        /** Refuses anything that is not one current certificate authority. */
        fun authority(certificate: X509Certificate): ClientTrust {
            require(certificate.basicConstraints >= 0) { NOT_AUTHORITY }
            try { certificate.checkValidity() } catch (_: CertificateException) { throw IllegalArgumentException(tr("rpc.client_trust.this_certificate_authority_is_not_valid_now",
                "This certificate authority is not valid now.")) }
            return ClientTrust(emptyList(), certificate)
        }

        fun authorityFile(bytes: ByteArray): ClientTrust {
            require(bytes.size in 1..MAX_FILE) { NOT_CERTIFICATE }
            require("PRIVATE KEY" !in String(bytes, Charsets.ISO_8859_1)) { tr("rpc.client_trust.this_file_contains_a_private_key_choose",
                "This file contains a private key. Choose the certificate alone; the key belongs only on the server.") }
            val found = try { io.github.gamesbyian.chunks.CertificateFile.read(bytes) }
                catch (_: CertificateException) { throw IllegalArgumentException(NOT_CERTIFICATE) }
            return authority(found.singleOrNull() ?: throw IllegalArgumentException(NOT_CERTIFICATE))
        }

        /** A choice already accepted. Its dates are judged when it is used, so an expired one still reads and can be removed. */
        fun savedAuthority(encoded: ByteArray): ClientTrust {
            val found = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
            require(found.basicConstraints >= 0)
            return ClientTrust(emptyList(), found)
        }

        /** Hex with or without colons, an openssl "…Fingerprint=" line, or curl's sha256/BASE64. Null when it is none of these. */
        fun fingerprint(text: String): String? {
            val value = text.trim()
            if (value.startsWith("sha256/"))
                return try {
                    Base64.getDecoder().decode(value.substringAfter('/').removePrefix("/"))
                        .takeIf { it.size == 32 }?.toHexString()
                }
                    catch (_: IllegalArgumentException) { null }
            val digits = value.replace(Regex("(?i)^sha-?256(?: fingerprint)?\\s*[=:]\\s*"), "").replace(Regex("[: ]"), "").lowercase(Locale.ROOT)
            return digits.takeIf(HEX::matches)
        }

        fun certificateDigest(certificate: X509Certificate) =
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded).toHexString()

        fun keyDigest(certificate: X509Certificate) =
            MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded).toHexString()

        private val NOT_CERTIFICATE: String get() = tr("rpc.client_trust.this_is_not_one_x_509_certificate",
            "This is not one X.509 certificate file.")
        private val NOT_AUTHORITY: String get() = tr("rpc.client_trust.this_certificate_is_for_a_single_server",
            "This certificate is for a single server, not a certificate authority. Use its fingerprint instead.")
    }
}

internal sealed interface ClientTrustLookup {
    object None : ClientTrustLookup
    data class Saved(val trust: ClientTrust) : ClientTrustLookup
    /** A choice was saved but cannot be read. The connection stops: ordinary checks could accept what the person ruled out. */
    object Unreadable : ClientTrustLookup
}

internal fun interface ClientTrustSource {
    fun lookup(account: ClientAccount): ClientTrustLookup
}

/**
 * The proxy one server is reached through: an HTTP proxy that allows CONNECT, or SOCKS5. The proxy sees the server's
 * address and encrypted traffic. The server's certificate is still checked, so the proxy cannot stand in for it.
 */
internal data class ClientRoute(val socks: Boolean, val host: String, val port: Int) {
    val text get() = (if (socks) "socks5://" else "http://") + "$host:$port"

    fun proxy(): Proxy {
        val address = InetSocketAddress(host, port)
        if (address.isUnresolved) throw UnknownHostException(tr("rpc.client_trust.the_proxys_name_could_not_be_found",
            "The proxy's name could not be found"))
        ProxySignIns.expect(this, address)
        return Proxy(if (socks) Proxy.Type.SOCKS else Proxy.Type.HTTP, address)
    }

    companion object {
        /** Exactly http://host:port or socks5://host:port. Null for anything else, including a sign-in. */
        fun parse(text: String): ClientRoute? {
            val uri = try { URI(text.trim()) } catch (_: Exception) { return null }
            val socks = when (uri.scheme?.lowercase(Locale.ROOT)) { "socks5" -> true; "http" -> false; else -> return null }
            val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
            if (uri.rawUserInfo != null || uri.port !in 1..65535 || uri.rawPath !in listOf(null, "", "/") ||
                uri.rawQuery != null || uri.rawFragment != null) return null
            return ClientRoute(socks, host, uri.port)
        }
    }
}

internal sealed interface ClientRouteLookup {
    object None : ClientRouteLookup
    data class Saved(val route: ClientRoute) : ClientRouteLookup
    /** A proxy was required but cannot be read. The connection stops instead of going out directly. */
    object Unreadable : ClientRouteLookup
}

internal fun interface ClientRouteSource {
    fun lookup(origin: String): ClientRouteLookup

    /** Whether any address of [host] has a saved proxy, readable or not. */
    fun covers(host: String): Boolean = false
}

/** The one place a client connection takes its route and certificate rules from, read again for every request. */
internal object ClientTrusts {
    @Volatile var source: ClientTrustSource = ClientTrustSource { ClientTrustLookup.None }
    @Volatile var routes: ClientRouteSource = ClientRouteSource { ClientRouteLookup.None }

    /** Configure the exact account and saved route for the cancellable client request. */
    fun configure(builder: OkHttpClient.Builder, url: URL, name: String) {
        if (!url.protocol.equals("https", true)) return
        val account = account(url, name)
        savedTrust(account)?.apply(builder)
        savedRoute(account.origin)?.let { route ->
            builder.proxy(route.proxy())
            if (!route.socks) builder.proxyAuthenticator { _, response ->
                val request = response.request
                val basicChallenge = response.challenges().any { it.scheme.equals("basic", true) }
                if (!basicChallenge || request.header("Proxy-Authorization") != null) null
                else (ProxySignIns.source.lookup(route.text) as? ProxySignInLookup.Saved)?.let {
                    request.newBuilder().header("Proxy-Authorization", it.signIn.basic).build()
                }
            }
        }
    }

    private fun savedRoute(origin: String): ClientRoute? =
        when (val found = routes.lookup(origin)) {
            ClientRouteLookup.None -> null
            ClientRouteLookup.Unreadable -> throw IOException(tr("rpc.client_trust.the_saved_proxy_for_this_client_cannot",
                "The saved proxy for this client cannot be read"))
            is ClientRouteLookup.Saved -> found.route
        }

    private fun account(url: URL, name: String): ClientAccount =
        ClientAccount.of("https://${url.host}:${if (url.port == -1) url.defaultPort else url.port}", name)
            ?: throw SSLException(tr("rpc.client_trust.this_clients_address_is_not_one_server", "This client's address is not one server"))

    private fun savedTrust(account: ClientAccount): ClientTrust? =
        when (val found = source.lookup(account)) {
            ClientTrustLookup.None -> null
            ClientTrustLookup.Unreadable -> throw SSLException(tr("rpc.client_trust.the_saved_certificate_choice_cannot_be_read",
                "The saved certificate choice cannot be read"))
            is ClientTrustLookup.Saved -> found.trust
        }

    data class Seen(val subject: String, val until: Long, val matched: String?)

    /** TLS only, over the same path a real request takes: no login, no request. Throws when [trust] would refuse. */
    fun check(account: ClientAccount, trust: ClientTrust): Seen {
        val shown = shown(account, savedRoute(account.origin), trust)
        return Seen(subject(shown), shown.notAfter.time, trust.matched(shown))
    }

    /** TLS only, under exactly the saved proxy and certificate rules a request to [account] has now. */
    fun greet(account: ClientAccount): Seen {
        val shown = shown(account, savedRoute(account.origin))
        return Seen(subject(shown), shown.notAfter.time, null)
    }

    /** The same through [route] under this account's certificate rules: proves the proxy reaches the real server. */
    fun check(account: ClientAccount, route: ClientRoute): String =
        subject(shown(account, route))

    private fun subject(certificate: X509Certificate) = certificate.subjectX500Principal.name.filterNot(Char::isISOControl).take(200)

    private fun shown(account: ClientAccount, route: ClientRoute?, trust: ClientTrust? = null): X509Certificate {
        val url = URI(account.origin + "/").toURL()
        val connection = (if (route == null) url.openConnection() else url.openConnection(route.proxy())) as HttpsURLConnection
        try {
            savedTrust(account)?.apply(connection)
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.instanceFollowRedirects = false
            trust?.apply(connection)
            connection.connect()
            return connection.serverCertificates.first() as X509Certificate
        } finally { connection.disconnect() }
    }
}
