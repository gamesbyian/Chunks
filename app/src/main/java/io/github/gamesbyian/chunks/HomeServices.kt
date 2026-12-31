package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/**
 * The person's own HTTPS services on a private network, allowed one exact host and port and one [Use]
 * at a time, so a link from a feed can never reach an address allowed for a media server. Every other request
 * keeps [TorrentLinkAddressPolicy]. An allowed address still needs HTTPS and a certificate Android trusts, and each
 * request still pins the answers it checked. This device, link-local, multicast and special ranges are never allowed.
 * Only digests of the allowed addresses are stored.
 */
internal object HomeServices {
    enum class Use { SOURCES, MEDIA, WEBHOOK, WEBDAV }

    private const val FILE = "chunks-home-services-v1"
    private const val KEY = "allowed"
    private const val MAX = 64
    @Volatile private var app: Context? = null
    private var allowed by mutableStateOf<Set<String>>(emptySet())
    /** Addresses that were refused in this process only because they are at home, so a form can offer them. */
    private var seen by mutableStateOf<Set<String>>(emptySet())

    @Synchronized fun initialize(context: Context) {
        app = context.applicationContext
        allowed = try {
            context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).getStringSet(KEY, null).orEmpty().toSet()
        } catch (_: ClassCastException) { emptySet() }
    }

    /** `https://host:port` or `ftps://host:port`, or null for anything else. */
    fun origin(address: String): String? = try { origin(URI(address.trim())) } catch (_: Exception) { null }

    fun origin(uri: URI): String? {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "ftps" || uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        return "$scheme://$host:${if (uri.port != -1) uri.port else if (scheme == "ftps") 21 else 443}"
    }

    private fun digest(origin: String, use: Use) = MessageDigest.getInstance("SHA-256").digest("$use $origin".toByteArray(Charsets.UTF_8)).toHexString()

    fun isAllowed(origin: String, use: Use) = digest(origin, use) in allowed
    fun wasRefused(origin: String) = origin in seen
    val count get() = allowed.size

    /** Whether the address itself names a home network, so a form can offer it before any attempt. Never looks a name up. */
    fun namesHome(origin: String): Boolean {
        val host = URI(origin).host.removePrefix("[").removeSuffix("]")
        if (':' in host) return host.length > 4 && host[4] == ':' && (host.startsWith("fc") || host.startsWith("fd"))
        if (IPV4.matches(host)) return home(InetAddress.getByAddress(host.split('.').map { it.toInt().toByte() }.toByteArray()))
        val name = host.trimEnd('.')
        return '.' !in name || HOME_NAMES.any(name::endsWith)
    }

    private val IPV4 = Regex("(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])([.](25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])){3}")
    private val HOME_NAMES = listOf(".local", ".lan", ".home", ".internal", ".home.arpa", ".localdomain")

    /** False when the choice could not be saved; nothing changes then. */
    @Synchronized fun allow(origin: String, use: Use): Boolean = allowed.size < MAX && save(allowed + digest(origin, use))
    @Synchronized fun forget(origin: String, use: Use): Boolean = save(allowed - digest(origin, use))
    @Synchronized fun forgetAll(): Boolean = save(emptySet())

    private fun save(next: Set<String>): Boolean {
        val preferences = app?.getSharedPreferences(FILE, Context.MODE_PRIVATE) ?: return false
        // Taking an address back applies at once, whatever the disk says.
        if (allowed.containsAll(next)) allowed = next
        if (!preferences.edit().putStringSet(KEY, next).commit()) return false
        allowed = next
        return true
    }

    /** RFC 1918, shared address space (used by mesh VPNs) and IPv6 unique local addresses. */
    fun home(address: InetAddress): Boolean {
        val bytes = address.address
        return when (address) {
            is Inet4Address -> {
                val first = bytes[0].toInt() and 0xFF
                val second = bytes[1].toInt() and 0xFF
                first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168) ||
                    (first == 100 && second in 64..127)
            }
            is Inet6Address -> (bytes[0].toInt() and 0xFE) == 0xFC
            else -> false
        }
    }

    /** Bind the requested purpose once, then consult current consent for every transport check. */
    fun peerPermission(uri: URI, use: Use?): (InetAddress) -> Boolean {
        val grant = use?.let { purpose -> origin(uri)?.let { digest(it, purpose) } }
        return { address ->
            TorrentLinkAddressPolicy.allowed(address) || (grant != null && grant in allowed && home(address))
        }
    }

    /** Whether every answer for [uri] may be used. Remembers an address that only needs the person's approval. */
    fun admits(uri: URI, addresses: Collection<InetAddress>, use: Use): Boolean {
        var needsGrant = false
        for (address in addresses) {
            if (TorrentLinkAddressPolicy.allowed(address)) continue
            if (!home(address)) return false
            needsGrant = true
        }
        if (!needsGrant) return true
        val origin = origin(uri) ?: return false
        if (isAllowed(origin, use)) return true
        synchronized(this) {
            if (seen.lastOrNull() != origin) seen = (seen - origin).toList().takeLast(15).toSet() + origin
        }
        return false
    }
}
