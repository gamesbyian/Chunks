package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import org.json.JSONArray

/** One of the client's own ways to label a transfer: a [single] choice (a category) or a set (tags). */
internal data class ClientLabelField(
    /** The client's own word for one of these, in lower case. */
    val word: String,
    val single: Boolean,
    val values: List<String>,
    /** Labels that already exist on this client, to choose from. */
    val known: List<String>,
    /** Whether a new label has to be created on the client before a transfer can have it. */
    val createdFirst: Boolean = false,
    /** Whether a new name can only have lower-case letters, digits, _, - and a dot. */
    val plainNames: Boolean = false,
    /** Why this transfer's label cannot be changed here, although it can be read. */
    val locked: String? = null
) {
    /** The values once [label] is on or off; a single choice replaces the one before it. */
    fun with(label: String, on: Boolean): List<String> =
        if (single) listOfNotNull(label.takeIf { on }) else if (on) values + label else values - label

    /** Setting [label] would create it on the client first. */
    fun creates(label: String) = createdFirst && label !in known

    override fun toString() = "ClientLabelField($word, private values)"
}

/** A backend can prove the assigned values without listing its server-wide label choices. */
internal interface AssignedClientLabels {
    suspend fun assignedLabelValues(hash: String, word: String): List<String>?
}

/** Refused for a reason that Chunks worded itself, so it can be shown. */
internal class ClientLabelRefusedException(val reason: String) : ClientRefusedException(reason)

internal object ClientLabelText {
    const val MAX_LENGTH = 100
    private const val MAX_KNOWN = 2_000

    fun problem(field: ClientLabelField, label: String): String? = when {
        label.isBlank() || label != label.trim() -> "Enter a ${field.word}."
        label.length > MAX_LENGTH || label.any { it.isISOControl() } -> "Use up to $MAX_LENGTH letters and symbols on one line."
        !field.single && ',' in label -> "A comma would make this more than one ${field.word}."
        field.plainNames && label !in field.known && !label.all { it in 'a'..'z' || it in '0'..'9' || it in "_-." } ->
            "This client takes new names of lower-case letters, digits, _, - and dots only."
        else -> null
    }

    fun strings(rows: JSONArray): List<String> = List(rows.length()) { rows.opt(it) as? String ?: throw IOException("Invalid label row") }

    fun known(labels: Collection<String>): List<String> =
        labels.filter { it.isNotBlank() }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER).take(MAX_KNOWN)

    /** ruTorrent keeps its label percent-encoded in rTorrent's first custom field. Text that is not encoded is shown as it is. */
    fun ruTorrent(raw: String): String = if ('%' !in raw) raw else try {
        val text = URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        if ('\uFFFD' in text || text.any { it.isISOControl() }) raw else text
    } catch (_: IllegalArgumentException) { raw }

    fun toRuTorrent(label: String): String = URLEncoder.encode(label, "UTF-8").replace("+", "%20")
}
