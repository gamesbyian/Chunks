package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.seeding.SeedingRule
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * O098: every seeding rule's conditions and limits in one document, each in the single-rule template
 * form. No client, assignment or default travels with them, so an imported rule applies to no client
 * until the person edits it and chooses one.
 */
internal object PortableSeedingRules {
    private const val FORMAT = "chunks-seeding-rules-v1"
    const val MAX_CHARS = 200_000
    private const val MAX_RULES = 200

    data class Entry(val name: String?, val template: PortableSeedingTemplate.Template) {
        fun rule(known: Set<String>): SeedingRule = template.draft(known).let {
            it.copy(id = UUID.randomUUID().toString(), name = name ?: it.name, nameIsCustom = name != null)
        }

        /** Same conditions and limits as a saved rule, whatever its name or clients. */
        fun matches(rule: SeedingRule) = rule.trackerDomains == template.domains &&
            rule.privateOnly == template.privateOnly && rule.policy == template.policy
    }

    data class Export(val text: String, val included: Int, val left: Int)

    /** Rules in priority order; a rule with no tracker or an unportable limit is counted, not guessed. */
    fun encode(rules: List<SeedingRule>): Export? {
        val rows = JSONArray()
        rules.forEach { rule ->
            if (rows.length() >= MAX_RULES) return@forEach
            val template = PortableSeedingTemplate.encode(rule) ?: return@forEach
            rows.put(JSONObject().put("name", if (rule.nameIsCustom) rule.name else JSONObject.NULL)
                .put("template", JSONObject(template)))
        }
        if (rows.length() == 0) return null
        val text = JSONObject().put("format", FORMAT).put("rules", rows).toString(2)
        return text.takeIf { it.length <= MAX_CHARS }?.let { Export(it, rows.length(), rules.size - rows.length()) }
    }

    /** All or nothing: one unreadable entry refuses the whole document. */
    fun decode(text: String): List<Entry>? {
        if (text.length !in 1..MAX_CHARS) return null
        return runCatching {
            val root = ExactRpcJson.objectBody(text.trim())
            require(root.keys().asSequence().toSet() == setOf("format", "rules") && root.opt("format") == FORMAT)
            val rows = root.getJSONArray("rules")
            require(rows.length() in 1..MAX_RULES)
            List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                require(row.keys().asSequence().toSet() == setOf("name", "template"))
                val name = if (row.isNull("name")) null else (row.get("name") as String)
                    .also { require(it.isNotBlank() && it.length <= 120) }
                Entry(name, requireNotNull(PortableSeedingTemplate.decode(row.getJSONObject("template").toString())))
            }
        }.getOrNull()
    }
}

@Composable
internal fun ExportSeedingRules(rules: List<SeedingRule>) {
    val export = remember(rules) { PortableSeedingRules.encode(rules) } ?: return
    val privacy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credential = RemoteCredentialLock.capture()
    var open by remember(export, privacy, TransferPrivacyRuntime.visibilityRevision, credential) { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { open = !open }, modifier = touch) {
        GlyphLabel(R.drawable.chunks_glyph_save, if (open) "Hide all rules export" else "Review all rules export")
    }
    if (!open) return
    Text("${export.included} rules with their names, tracker host names and limits. Tracker hosts and names may be " +
        "private. No clients, assignments, defaults, URLs or credentials." +
        if (export.left > 0) " ${export.left} rules without a portable condition are left out." else "")
    val clipboard = rememberInformationClipboard(listOf(export.text, privacy, lifecycle, credential), sensitive = true) {
        open && privacy == TransferPrivacyPolicyStore.revision &&
            lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(credential)
    }
    SelectableInformation(clipboard) { Text(export.text) }
    OutlinedButton(onClick = { clipboard.copy(export.text) }, modifier = touch) { Text("Copy all rules") }
}

/** [add] receives only the rules not already saved, after the person has seen them. */
@Composable
internal fun ImportSeedingRules(enabled: Boolean, saved: List<SeedingRule>,
    add: (List<PortableSeedingRules.Entry>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    var reviewed by remember { mutableStateOf<List<PortableSeedingRules.Entry>?>(null) }
    val touch = Modifier.heightIn(min = 48.dp)
    OutlinedButton(enabled = enabled, modifier = touch, onClick = {
        open = !open
        input = ""
        invalid = false
        reviewed = null
    }) { GlyphLabel(R.drawable.chunks_glyph_restore, if (open) "Cancel rules import" else "Import a set of rules") }
    if (!open) return
    val entries = reviewed
    if (entries == null) {
        Text("Imported rules apply to no client until you edit each one and choose clients.")
        OutlinedTextField(input, { input = it.take(PortableSeedingRules.MAX_CHARS + 1); invalid = false },
            enabled = enabled, maxLines = 6, isError = invalid, label = { Text("Seeding rules text") })
        if (invalid) Text("Invalid or unsupported seeding rules.")
        OutlinedButton(enabled = enabled && input.isNotBlank(), modifier = touch, onClick = {
            reviewed = PortableSeedingRules.decode(input)
            invalid = reviewed == null
            if (reviewed != null) input = ""
        }) { Text("Review imported rules") }
        return
    }
    val fresh = entries.filterNot { entry -> saved.any(entry::matches) }.distinctBy { it.template }
    entries.forEach { entry ->
        val rule = remember(entry) { entry.rule(emptySet()) }
        Text("${rule.name}\n${rule.trackerDomains.sorted().joinToString(", ")} · ${rule.policy.describe()}" +
            if (saved.any(entry::matches)) "\nAlready saved" else "")
    }
    OutlinedButton(enabled = enabled && fresh.isNotEmpty(), modifier = touch, onClick = {
        open = false
        reviewed = null
        add(fresh)
    }) { Text("Add ${fresh.size} rules, applying to no client") }
}
