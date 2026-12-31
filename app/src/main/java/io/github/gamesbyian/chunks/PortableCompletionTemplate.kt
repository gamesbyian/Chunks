package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** No template ID, rule name, active state, selection, delivery target or authorization. */
internal object PortableCompletionTemplate {
    const val FORMAT = "chunks-completion-template-v1"
    const val ERROR_FORMAT = "chunks-download-error-template-v1"
    const val LIMIT = 1024

    fun encode(rule: Rule): String = document(rule).toString(2)

    fun document(rule: Rule): JSONObject = JSONObject()
        .put("format", if (rule.onError) ERROR_FORMAT else FORMAT)
        .put("match", rule.match.name)
        .put("charging", rule.requireCharging)
        .put("wifi", rule.requireWifi)
        .put("unmetered", rule.requireUnmetered)
        .put("minimumBattery", rule.minimumBatteryPercent ?: 0)
        .put("utcHours", rule.hours?.toString())
        .put("maximumSelectedMiB", rule.maximumSelectedMiB)
        .put("minimumSelectedMiB", rule.minimumSelectedMiB)
        .put("offerDeliveryReview", rule.offerHandoff)

    fun decode(text: String): Rule? {
        if (text.length !in 1..LIMIT) return null
        return runCatching { read(ExactRpcJson.objectBody(text.trim())) }.getOrNull()
    }

    private fun read(data: JSONObject): Rule {
        val format = data.opt("format")
        fun bound(key: String) = if (data.has(key)) {
            val n = requireNotNull(exactWireInteger(data.opt(key)))
            require(n in 1L..Int.MAX_VALUE.toLong())
            n.toInt()
        } else null
        val size = bound("minimumSelectedMiB")
        val maximum = bound("maximumSelectedMiB")
        val hours = if (data.has("utcHours")) requireNotNull(CompletionHours.parse(data.get("utcHours") as String)) else null
        require(data.length() == 7 + listOfNotNull(size, maximum, hours).size && (format == FORMAT || format == ERROR_FORMAT))
        val level = requireNotNull(exactWireInteger(data.opt("minimumBattery")))
        require(level in 0..100)
        return Rule(Rule.SUGGESTED_NAME, data.get("charging") as Boolean, data.get("unmetered") as Boolean,
            data.get("wifi") as Boolean, Rule.Match.valueOf(data.get("match") as String),
            level.toInt().takeUnless { it == 0 }, data.get("offerDeliveryReview") as Boolean, onError = format == ERROR_FORMAT,
            minimumSelectedMiB = size, maximumSelectedMiB = maximum, hours = hours)
    }

    /** The enclosing settings document already rejects ambiguous JSON. Retain the nested limit. */
    fun decodeDocument(data: JSONObject): Rule? {
        if (data.toString().length !in 1..LIMIT) return null
        return runCatching { read(data) }.getOrNull()
    }

    // Preserve exact round-trip validation at the durable edit boundary without reparsing text.
    fun roundTrips(rule: Rule): Boolean {
        val data = document(rule)
        return data.toString(2).length <= LIMIT && runCatching { read(data) }.getOrNull() == rule
    }
}

@Composable
internal fun PasteCompletionTemplate(enabled: Boolean, review: (Rule) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(enabled = enabled, modifier = button, onClick = {
        open = !open
        input = ""
        invalid = false
    }) { Text(if (open) tr("portable_completion_template.cancel_template_import", "Cancel template import") else tr("portable_completion_template.import_download_template",
        "Import download template")) }
    if (!open) return
    Text(tr("portable_completion_template.paste_a_template_from_chunks_review_and",
        "Paste a template from Chunks. Review and test it before saving. Import never enables a rule."))
    OutlinedTextField(input, { input = it.take(PortableCompletionTemplate.LIMIT + 1); invalid = false },
        enabled = enabled, maxLines = 6, isError = invalid, label = { Text(tr("portable_completion_template.template_text", "Template text")) })
    if (invalid) Text(tr("portable_completion_template.invalid_or_unsupported_template_paste_the_complete",
        "Invalid or unsupported template. Paste the complete export without changes."))
    OutlinedButton(enabled = enabled && input.isNotBlank(), modifier = button, onClick = {
        val candidate = PortableCompletionTemplate.decode(input)
        if (candidate == null) invalid = true else review(candidate)
    }) { Text(tr("portable_completion_template.review_imported_template", "Review imported template")) }
}
