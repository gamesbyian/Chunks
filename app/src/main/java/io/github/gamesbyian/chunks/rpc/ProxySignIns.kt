package io.github.gamesbyian.chunks.rpc

import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.util.Collections
import java.util.LinkedHashMap

/** The name and password one exact proxy asks for. Never part of a proxy's address, a log or a message. */
internal class ProxySignIn private constructor(val user: String, val password: String) {
    val basic: String get() = "Basic " + java.util.Base64.getEncoder().encodeToString("$user:$password".toByteArray())
    override fun toString() = "ProxySignIn"
    override fun equals(other: Any?) = other is ProxySignIn && other.user == user && other.password == password
    override fun hashCode() = 31 * user.hashCode() + password.hashCode()

    companion object {
        /** RFC 7617 and RFC 1929 both have to be able to carry it. Null when they cannot. */
        fun of(user: String, password: String): ProxySignIn? = ProxySignIn(user, password).takeIf {
            ':' !in user && listOf(user, password).all { part ->
                part.none(Char::isISOControl) && part.toByteArray().size in 1..255
            }
        }
    }
}

internal sealed interface ProxySignInLookup {
    object None : ProxySignInLookup
    class Saved(val signIn: ProxySignIn) : ProxySignInLookup
    /** One was saved but cannot be read. The proxy is not used without it. */
    object Unreadable : ProxySignInLookup
}

/** [endpoint] is always an exact `http://host:port` or `socks5://host:port`. */
internal fun interface ProxySignInSource {
    fun lookup(endpoint: String): ProxySignInLookup
}

/**
 * O072/O073: gives a proxy its own sign-in and nothing else. Android's HTTP stack can only ask the process-wide
 * [Authenticator] when a tunnel needs one, so [authenticator] answers solely for a proxy a client connection was just
 * opened through. It holds no password, and a server's own login prompt always gets no answer here.
 */
internal object ProxySignIns {
    @Volatile var source: ProxySignInSource = ProxySignInSource { ProxySignInLookup.None }

    /** Android asks again for as long as a proxy refuses the same password, so each connection gets a few answers only. */
    private const val ANSWERS = 4
    private class Expected(val socks: Boolean, val host: String, val address: InetSocketAddress)
    private val expected = Collections.synchronizedMap(object : LinkedHashMap<String, Expected>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Expected>) = size > 64
    })
    private val answered = ThreadLocal<Int>()

    /** A connection through [route] is about to be made on this thread. */
    fun expect(route: ClientRoute, address: InetSocketAddress) {
        expected.remove(route.text)
        expected[route.text] = Expected(route.socks, route.host, address)
        answered.set(0)
    }

    val authenticator: Authenticator = object : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? = answer(
            socks = requestingProtocol.equals("SOCKS5", true),
            proxy = requestorType == RequestorType.PROXY && requestingScheme.equals("basic", true),
            host = requestingHost, site = requestingSite, port = requestingPort)
            ?.let { PasswordAuthentication(utf8(it.user), utf8(it.password).toCharArray()) }
    }

    /** The platform writes these as Latin-1. One character per UTF-8 byte sends the same bytes as Chunks' own tunnels. */
    private fun utf8(text: String) = String(text.toByteArray(), Charsets.ISO_8859_1)

    fun answer(socks: Boolean, proxy: Boolean, host: String?, site: InetAddress?, port: Int): ProxySignIn? {
        if (!socks && !proxy) return null
        val endpoint = synchronized(expected) {
            expected.entries.lastOrNull { (_, one) -> one.socks == socks && one.address.port == port &&
                (site != null && one.address.address == site || host != null && one.host.equals(host, true)) }?.key
        } ?: return null
        val given = answered.get() ?: 0
        if (given >= ANSWERS) return null
        answered.set(given + 1)
        return (source.lookup(endpoint) as? ProxySignInLookup.Saved)?.signIn
    }
}
