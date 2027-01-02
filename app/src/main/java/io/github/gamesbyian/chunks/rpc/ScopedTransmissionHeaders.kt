package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URI
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/** Reverse-proxy authentication for one Transmission RPC mount and principal. Never used by other HTTP services. */
class ScopedTransmissionHeaders private constructor(
    private val account: ClientAccount, private val path: String, private val headers: Map<String, String>
) {
    internal fun forRequest(endpoint: URI, user: String): Map<String, String> {
        if (endpoint.rawPath != path || endpoint.rawQuery != null || endpoint.rawFragment != null ||
            ClientAccount.of(endpoint.toString(), user) != account) {
            throw IOException(tr("rpc.transmission_headers.scope_changed",
                "The address or account changed. Review proxy sign-in before connecting."))
        }
        return headers.toMap()
    }

    override fun toString(): String = "Transmission proxy sign-in (<redacted>)"
    override fun equals(other: Any?): Boolean =
        other is ScopedTransmissionHeaders && account == other.account && path == other.path && headers == other.headers
    override fun hashCode(): Int = 31 * (31 * account.hashCode() + path.hashCode()) + headers.hashCode()

    companion object {
        private val supported = listOf("CF-Access-Client-Id", "CF-Access-Client-Secret", "X-API-Key", "X-Auth-Token")
            .associateBy { it.lowercase(Locale.ROOT) }
        internal const val MAX_VALUE = 512

        internal fun of(endpoint: String, user: String, values: List<Pair<String, String>>): ScopedTransmissionHeaders? {
            if (values.size !in 1..supported.size) return null
            val exact = try { TransmissionReadOnlyRpc.validateEndpoint(endpoint) } catch (_: IllegalArgumentException) { return null }
            val account = ClientAccount.of(exact.toString(), user) ?: return null
            val checked = LinkedHashMap<String, String>()
            for ((field, value) in values) {
                val name = supported[field.lowercase(Locale.ROOT)] ?: return null
                if (value.length !in 1..MAX_VALUE || value.any { it.code !in 33..126 } ||
                    checked.put(name, value) != null) return null
            }
            if (checked.containsKey("CF-Access-Client-Id") != checked.containsKey("CF-Access-Client-Secret")) return null
            return ScopedTransmissionHeaders(account, exact.rawPath, checked)
        }
    }
}
