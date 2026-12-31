package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.media.Json
import io.github.gamesbyian.chunks.media.MediaJsonException
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * How long a client may take to answer one request. A .torrent of several MB keeps a small server busy before it
 * replies, and giving up early would leave an accepted Add unconfirmed.
 */
internal fun clientReplyTimeoutMs(sentBytes: Int): Int = 15_000 + (sentBytes / (1024 * 1024) * 5_000).coerceAtMost(45_000)

/**
 * A successful exact-filter reply can be empty or contain the requested
 * identity exactly once. Any other reply is inconclusive, never absence.
 * Validate the entire reply before selecting its row.
 */
internal fun <T> exactProtocolRow(rows: List<T>, expectedHash: String, hashOf: (T) -> String): T? {
    if (rows.isEmpty()) return null
    if (rows.size != 1 || !hashOf(rows[0]).equals(expectedHash, ignoreCase = true)) {
        throw IOException(tr("rpc.exact_protocol_read.unexpected_or_ambiguous_exact_client_identity",
            "Unexpected or ambiguous exact client identity"))
    }
    return rows[0]
}

/** Use documented positional order only when the entire roster omits explicit indices. */
internal fun exactIndexedFiles(rows: JSONArray): List<Pair<Int, JSONObject>> {
    val seen = BooleanArray(rows.length())
    val explicit = rows.optJSONObject(0)?.has("index") == true
    return List(rows.length()) { position ->
        val row = rows.optJSONObject(position) ?: throw IOException(tr("rpc.exact_protocol_read.malformed_client_file_row",
            "Malformed client file row"))
        if (row.has("index") != explicit) throw IOException(tr("rpc.exact_protocol_read.mixed_client_file_index_modes",
            "Mixed client file index modes"))
        val index = if (explicit) row.exactFileInteger("index")
            ?.takeIf { it in 0L until rows.length().toLong() }?.toInt()
            ?: throw IOException(tr("rpc.exact_protocol_read.invalid_client_file_index", "Invalid client file index")) else position
        if (seen[index]) throw IOException(tr("rpc.exact_protocol_read.duplicate_client_file_index", "Duplicate client file index"))
        seen[index] = true
        index to row
    }
}

internal fun JSONObject.exactFileInteger(field: String): Long? = exactWireInteger(opt(field))

internal fun exactWireInteger(value: Any?): Long? = when (value) {
    is Int -> value.toLong()
    is Long -> value
    else -> null
}

internal fun JSONObject.exactFilePath(field: String): String =
    (opt(field) as? String)?.takeIf { it.isNotEmpty() } ?: throw IOException(tr("rpc.exact_protocol_read.invalid_client_file_path",
        "Invalid client file path"))

/** An exact, finite, non-negative-or-minus-one wire decimal (a ratio), keeping integral spellings integral. */
internal fun exactWireDecimal(value: Any?): java.math.BigDecimal? = when (value) {
    is Int -> java.math.BigDecimal.valueOf(value.toLong())
    is Long -> java.math.BigDecimal.valueOf(value)
    is Double -> value.takeIf { it.isFinite() }?.let { java.math.BigDecimal.valueOf(it) }
    is java.math.BigDecimal -> value
    else -> null
}

internal fun exactProgressFraction(value: Any?): Double? =
    (value as? Number)?.toDouble()?.takeIf { it in 0.0..1.0 }

/**
 * Android's JSON object reader can discard earlier duplicate keys before
 * identity checks. Parse exact responses with unique decoded keys, including
 * escaped spellings of the same key. The wire already bounds response bytes.
 */
internal object ExactRpcJson {
    /** 12,000 transfers with about 65 fields each. */
    private const val MAX_MEMBERS = 800_000

    fun objectBody(body: String, preserveDecimals: Boolean = false): JSONObject =
        value(body, preserveDecimals) as? JSONObject
        ?: throw IOException(tr("rpc.exact_protocol_read.expected_an_exact_client_object", "Expected an exact client object"))

    fun arrayBody(body: String): JSONArray = value(body) as? JSONArray
        ?: throw IOException(tr("rpc.exact_protocol_read.expected_an_exact_client_array", "Expected an exact client array"))

    private fun value(body: String, preserveDecimals: Boolean = false): Any {
        val parsed = try {
            Json.parseUnique(body, maxChars = CLIENT_REPLY_MAX, maxMembers = MAX_MEMBERS)
        } catch (_: MediaJsonException) {
            throw IOException(tr("rpc.exact_protocol_read.malformed_or_ambiguous_exact_client_json",
                "Malformed or ambiguous exact client JSON"))
        }
        return convert(parsed, preserveDecimals)
    }

    private fun convert(value: Json, preserveDecimals: Boolean): Any = when (value) {
        Json.Null -> JSONObject.NULL
        is Json.Bool -> value.value
        // Preserve the original numeric lexeme only for explicitly opted-in
        // decimal observations. All other consumers retain the existing types.
        is Json.Num -> value.asLong ?: (if (preserveDecimals) value.raw.toBigDecimalOrNull()
            else value.asDouble?.takeIf { it.isFinite() })
            ?: throw IOException(tr("rpc.exact_protocol_read.invalid_exact_client_number", "Invalid exact client number"))
        is Json.Str -> value.value
        is Json.Arr -> JSONArray().apply { value.items.forEach { put(convert(it, preserveDecimals)) } }
        is Json.Obj -> JSONObject().apply { value.members.forEach { (key, row) -> put(key, convert(row, preserveDecimals)) } }
    }
}
