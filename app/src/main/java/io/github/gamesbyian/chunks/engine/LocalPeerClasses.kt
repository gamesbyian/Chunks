package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.swig.address
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter

/** Peer class masks, independent of the peer ban filter. The packaged engine
 * creates global, TCP and local classes in that order. Read each address family. */
internal object LocalPeerClasses {
    private const val GLOBAL = 1L
    private const val LOCAL = 4L
    private val ordinary = listOf("0.0.0.0", "192.0.2.1", "255.255.255.255",
        "::", "2001:db8::1", "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff")
    private val local = listOf("127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.0.1",
        "169.254.0.1", "::1", "fc00::1", "fd00::1")

    fun installGlobal(install: (ip_filter) -> Unit) {
        val filter = ip_filter()
        try {
            fun range(first: String, last: String) {
                check(withNativePeerAddress(first) { begin ->
                    withNativePeerAddress(last) { end -> filter.add_rule(begin, end, GLOBAL) }
                } != null)
            }
            range("0.0.0.0", "255.255.255.255")
            range("::", "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff")
            install(filter)
        } finally { filter.delete() }
    }

    /** Caller retains the native snapshot. Refuse partial or mixed answers. */
    fun globalForLan(filter: ip_filter): Boolean? {
        fun mask(ip: String) = checkNotNull(withNativePeerAddress(ip) { filter.access(it) })
        if (ordinary.any { mask(it) != GLOBAL }) return null
        // The pinned Linux build already puts IPv6 link-local in the global class.
        val linkLocal = mask("fe80::1")
        return when (local.map(::mask).distinct().singleOrNull()) {
            GLOBAL -> true.takeIf { linkLocal == GLOBAL }
            LOCAL -> false.takeIf { linkLocal == LOCAL || linkLocal == GLOBAL }
            else -> null
        }
    }
}

/** A native address and its parse error are owned by one synchronous observation. */
internal inline fun <T : Any> withNativePeerAddress(literal: String, use: (address) -> T?): T? {
    val error = error_code()
    try {
        val value = address.from_string(literal, error)
        try {
            return if (error.value() == 0) use(value) else null
        } finally { value.delete() }
    } finally { error.delete() }
}
