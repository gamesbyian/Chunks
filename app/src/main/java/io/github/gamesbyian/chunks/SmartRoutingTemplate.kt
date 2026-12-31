package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SmartRoutingConditionInput
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Condition-only portability: never include client, identity, order, fallback or activation. */
internal object SmartRoutingTemplate {
    const val MAX_CHARS = 20_000
    private const val FORMAT = "chunks-routing-template-v1"
    data class Template(val kind: SmartRoutingPreview.Kind?, val minimumConfidence: Int,
        val conditions: List<RoutingCondition>)

    fun encode(rule: SmartRoutingPreview.Rule): String? {
        if (rule.minimumConfidence !in 0..100 || rule.conditions.size > 16 ||
            (rule.kind == null && rule.conditions.isEmpty())) return null
        val encoded = JSONArray()
        for (condition in rule.conditions) {
            val (type, value) = SmartRoutingConditionInput.from(condition) ?: return null
            if (type.parse(value) != condition) return null
            encoded.put(JSONObject().put("type", type.name).put("value", value))
        }
        return JSONObject().put("format", FORMAT).put("kind", rule.kind?.name ?: JSONObject.NULL)
            .put("minimumConfidence", rule.minimumConfidence).put("conditions", encoded)
            .toString(2).takeIf { it.length <= MAX_CHARS }
    }

    fun decode(text: String): Template? {
        if (text.length !in 1..MAX_CHARS) return null
        return runCatching {
            val root = ExactRpcJson.objectBody(text.trim())
            require(root.keys().asSequence().toSet() == setOf("format", "kind", "minimumConfidence", "conditions"))
            require(root.opt("format") == FORMAT)
            val kind = if (root.isNull("kind")) null else SmartRoutingPreview.Kind.valueOf(root.get("kind") as String)
            val confidence = requireNotNull(exactWireInteger(root.get("minimumConfidence")))
            require(confidence in 0..100)
            val rows = root.getJSONArray("conditions")
            require(rows.length() <= 16)
            val conditions = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                require(row.keys().asSequence().toSet() == setOf("type", "value"))
                val type = SmartRoutingConditionInput.valueOf(row.get("type") as String)
                requireNotNull(type.parse(row.get("value") as String))
            }
            require(conditions.distinct().size == conditions.size && (kind != null || conditions.isNotEmpty()))
            Template(kind, confidence.toInt(), conditions)
        }.getOrNull()
    }
}

@Composable
internal fun ExportSmartRoutingTemplate(rule: SmartRoutingPreview.Rule) {
    val document = remember(rule) { SmartRoutingTemplate.encode(rule) } ?: return
    val privacy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credential = RemoteCredentialLock.capture()
    var open by remember(rule, privacy, TransferPrivacyRuntime.visibilityRevision, credential) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (open) tr("smart_routing_template.hide_routing_template", "Hide routing template") else tr("smart_routing_template.review_routing_template", "Review routing template"))
    }
    if (!open) return
    Text(tr("smart_routing_template.includes_your_condition_text_and_confidence_threshold",
        "Includes your condition text and confidence threshold. Condition text can be private. No target client, saved rule identity " +
        "or activation preferences."))
    val clipboard = rememberInformationClipboard(listOf(rule.id, document, privacy, lifecycle, credential), sensitive = true) {
        open && privacy == TransferPrivacyPolicyStore.revision &&
            lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(credential)
    }
    SelectableInformation(clipboard) { Text(document) }
    OutlinedButton(onClick = { clipboard.copy(document) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("smart_routing_template.copy_routing_template",
        "Copy routing template")) }
}

@Composable
internal fun PasteSmartRoutingTemplate(enabled: Boolean, review: (SmartRoutingTemplate.Template) -> Unit) {
    var open by remember(enabled) { mutableStateOf(false) }
    var input by remember(enabled) { mutableStateOf("") }
    var invalid by remember(enabled) { mutableStateOf(false) }
    OutlinedButton(enabled = enabled, onClick = { open = !open; input = ""; invalid = false },
        modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (open) tr("smart_routing_template.cancel_routing_template_import", "Cancel routing template import") else tr("smart_routing_template.import_routing_template", "Import routing template"))
    }
    if (!open) return
    Text(tr("smart_routing_template.choose_the_destination_client_yourself_and_review",
        "Choose the destination client yourself and review before adding this rule."))
    OutlinedTextField(input, { input = it.take(SmartRoutingTemplate.MAX_CHARS + 1); invalid = false },
        enabled = enabled, maxLines = 6, isError = invalid, label = { Text(tr("smart_routing_template.routing_template_text",
            "Routing template text")) })
    if (invalid) Text(tr("smart_routing_template.invalid_or_unsupported_routing_template", "Invalid or unsupported routing template."))
    OutlinedButton(enabled = enabled && input.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp),
        onClick = {
            val template = SmartRoutingTemplate.decode(input)
            if (template == null) invalid = true else { input = ""; open = false; review(template) }
        }) { Text(tr("smart_routing_template.review_imported_routing_template", "Review imported routing template")) }
}
