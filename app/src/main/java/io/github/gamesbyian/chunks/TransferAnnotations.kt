package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class AnnotationType(private val labelMessage: Message) {
    TEXT(message("transfer_annotations.text", "Text")), INTEGER(message("transfer_annotations.whole_number", "Whole number")), DATE(message("transfer_annotations.date", "Date")), FLAG(message("transfer_annotations.yes_or_no", "Yes or no"));
    val label: String get() = labelMessage.text
}

internal data class TransferAnnotation(val name: String, val type: AnnotationType, val value: String) {
    companion object {
        const val MAX_ROWS = 8
        const val MAX_NAME = 48
        const val MAX_VALUE = 160
        private val isoDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

        fun draft(name: String, type: AnnotationType, value: String): TransferAnnotation? {
            if (name.isBlank() || name.length > MAX_NAME || name.any { it.isISOControl() || it == '\u2028' || it == '\u2029' } ||
                !Charsets.UTF_8.newEncoder().canEncode(name)) return null
            val canonical = when (type) {
                AnnotationType.TEXT -> value.takeIf {
                    it.isNotBlank() && it.length <= MAX_VALUE && it.none { c -> c.isISOControl() || c == '\u2028' || c == '\u2029' } &&
                        Charsets.UTF_8.newEncoder().canEncode(it)
                }
                AnnotationType.INTEGER -> value.toLongOrNull()?.toString()
                AnnotationType.DATE -> if (!isoDate.matches(value)) null else try {
                    LocalDate.parse(value).toString()
                } catch (_: DateTimeParseException) { null }
                AnnotationType.FLAG -> value.takeIf { it == "true" || it == "false" }
            } ?: return null
            return TransferAnnotation(name, type, canonical)
        }

        fun accepts(rows: List<TransferAnnotation>): Boolean = rows.size <= MAX_ROWS &&
            rows.map { it.name.lowercase(Locale.ROOT) }.toSet().size == rows.size &&
            rows.all { draft(it.name, it.type, it.value) == it }

        private fun document(rows: List<TransferAnnotation>): JSONObject {
            require(accepts(rows)) { tr("transfer_annotations.invalid_typed_annotations", "Invalid typed annotations") }
            val values = JSONArray()
            rows.forEach { row ->
                val scalar = when (row.type) {
                    AnnotationType.INTEGER -> row.value.toLong()
                    AnnotationType.FLAG -> row.value.toBooleanStrict()
                    else -> row.value
                }
                values.put(JSONObject().put("name", row.name).put("type", row.type.name).put("value", scalar))
            }
            return JSONObject().put("version", 1).put("annotations", values)
        }

        fun encode(rows: List<TransferAnnotation>): String =
            if (rows.isEmpty()) "" else document(rows).toString()

        fun export(rows: List<TransferAnnotation>): String = document(rows).toString(2)

        fun decode(raw: String): List<TransferAnnotation> {
            if (raw.isEmpty()) return emptyList()
            require(raw.length <= TransferNotesStore.MAX_LENGTH)
            val json = ExactRpcJson.objectBody(raw)
            require(json.keys().asSequence().toSet() == setOf("version", "annotations") && json.opt("version") == 1L)
            val values = json.getJSONArray("annotations")
            require(values.length() <= MAX_ROWS)
            val rows = List(values.length()) { index ->
                val entry = values.getJSONObject(index)
                require(entry.keys().asSequence().toSet() == setOf("name", "type", "value"))
                val name = entry.opt("name") as? String ?: error(tr("transfer_annotations.invalid_annotation_name",
                    "Invalid annotation name"))
                val type = AnnotationType.valueOf(entry.opt("type") as? String ?: error(tr("transfer_annotations.invalid_annotation_type",
                    "Invalid annotation type")))
                val value = entry.opt("value")
                val scalar = when (type) {
                    AnnotationType.INTEGER -> if (value is Int || value is Long) value.toString() else null
                    AnnotationType.FLAG -> (value as? Boolean)?.toString()
                    else -> value as? String
                } ?: error(tr("transfer_annotations.invalid_annotation_value", "Invalid annotation value"))
                TransferAnnotation(name, type, scalar)
            }
            check(accepts(rows)) { tr("transfer_annotations.invalid_saved_annotations", "Invalid saved annotations") }
            return rows
        }
    }

    val displayValue: String get() = when (type) {
        AnnotationType.FLAG -> if (value == "true") tr("common.yes", "Yes") else tr("common.no", "No")
        else -> value
    }
}
