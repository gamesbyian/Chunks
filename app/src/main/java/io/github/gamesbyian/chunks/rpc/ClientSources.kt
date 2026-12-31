package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONArray
import io.github.gamesbyian.chunks.l10n.tr

/** O219/O220: the addresses one remote transfer asks for peers (trackers) or file data (BEP 19 web seeds). */
enum class ClientSourceKind { TRACKER, WEB_SEED }

/**
 * One address exactly as the client reports it. It can hold a passkey, so it stays in memory: show it only by scheme
 * and host. [nativeId] is the client's own id for this entry, valid only within the read it came from.
 */
class ClientSource(val address: String, val tier: Int? = null, internal val nativeId: Long? = null,
                   /** False when the client keeps this address but does not use it; null when it does not say. */
                   val enabled: Boolean? = null) {
    override fun toString() = "ClientSource(tier=$tier)"
}

/** One complete read, with the changes this exact client version accepts. */
class ClientSources(
    val entries: List<ClientSource>, val adds: Boolean, val removes: Boolean,
    /** Whether this client takes a new tier order for the same trackers. */
    val orders: Boolean = false,
    /** Whether this client can stop using a listed address and use it again. */
    val switches: Boolean = false
) {
    /** The same addresses with the tier of [tier] trackers exchanged with the one before it, or null when there is none. */
    fun promoted(tier: Int): List<List<ClientSource>>? {
        if (entries.any { it.tier == null }) return null
        val tiers = entries.groupBy { requireNotNull(it.tier) }.toSortedMap()
        val at = tiers.keys.indexOf(tier)
        if (at < 1) return null
        return tiers.values.toMutableList().also { it.add(at - 1, it.removeAt(at)) }
    }
    /** Equal when both reads list the same addresses in the same tiers. */
    fun same(other: ClientSources) = keys() == other.keys()
    internal fun keys() = entries.map { Triple(ClientSourceText.canonical(it.address), it.tier, it.enabled) }.sortedBy { it.toString() }
    override fun toString() = "ClientSources(${entries.size})"
}

internal object ClientSourceText {
    const val MAX = 200

    /** Clients respell percent-encoded characters. The path keeps its case; scheme and host do not have one. */
    fun canonical(address: String): String {
        val text = address.trim()
        val authority = text.indexOf("://").takeIf { it > 0 }?.let { start ->
            text.indexOfAny(charArrayOf('/', '?', '#'), start + 3).takeIf { it >= 0 } ?: text.length
        } ?: return text
        return text.substring(0, authority).lowercase(java.util.Locale.ROOT) + decode(text.substring(authority)).ifEmpty { "/" }
    }

    private fun decode(text: String): String {
        if ('%' !in text) return text
        val out = java.io.ByteArrayOutputStream()
        var at = 0
        while (at < text.length) {
            val value = if (text[at] == '%' && at + 2 < text.length) text.substring(at + 1, at + 3).toIntOrNull(16) else null
            if (value != null) { out.write(value); at += 3 } else {
                val end = if (text[at].isHighSurrogate() && at + 1 < text.length) at + 2 else at + 1
                out.write(text.substring(at, end).toByteArray(Charsets.UTF_8)); at = end
            }
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    fun list(rows: List<ClientSource>, adds: Boolean, removes: Boolean, orders: Boolean = false,
             switches: Boolean = false): ClientSources {
        if (rows.size > MAX) throw IOException(tr("common.too_many_sources", "Too many sources"))
        if (rows.any { it.address.isBlank() || it.address.length > 8_192 }) throw IOException(tr("rpc.client_sources.invalid_source_address",
            "Invalid source address"))
        return ClientSources(rows, adds, removes, orders, switches)
    }

    fun <T> rows(array: JSONArray, map: (Any) -> T?): List<T> =
        (0 until array.length().also { if (it > MAX + 8) throw IOException(tr("common.too_many_sources", "Too many sources")) }).mapNotNull { map(array.get(it)) }
}
