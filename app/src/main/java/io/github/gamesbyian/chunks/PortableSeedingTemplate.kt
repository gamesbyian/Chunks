package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import io.github.gamesbyian.chunks.seeding.RateLimit
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import java.math.BigDecimal
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** A portable rule template has no rule identity, custom name, assigned client, saved order,
 *  future-client consent, manual assignments, tracker URLs or enforcement authority. */
internal object PortableSeedingTemplate {
    const val FORMAT = "chunks-seeding-template-v1"
    const val MAX_CHARS = 20_000
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val ratioText = Regex("[0-9]{1,80}(?:\\.[0-9]{1,20})?")

    data class Template(val domains: Set<String>, val privateOnly: Boolean?, val policy: SeedingPolicy) {
        fun draft(known: Set<String>) = SeedingRule(UUID.randomUUID().toString(),
            SeedingRule.suggestedName(domains, policy), false, domains, privateOnly, policy,
            environments = emptySet(), includeFutureEnvironments = false, knownEnvironments = known)
    }

    private fun validDomain(value: String) = value.length in 3..253 && '.' in value &&
        value.split('.').all(label::matches)
    private fun valid(template: Template): Boolean {
        val policy = template.policy
        return template.domains.size in 1..64 && template.domains.all(::validDomain) &&
            (policy.ratioGoal?.let { it.scale() in -20..20 && it.precision() + maxOf(0, -it.scale()) <= 60 && it.signum() > 0 } != false) &&
            (policy.minSeedSeconds?.let { it >= 0 && it % 3600L == 0L } != false) &&
            (policy.maxSeedSeconds?.let { it > 0 && it % 86400L == 0L } != false) &&
            (policy.uploadLimit?.let { it.bytesPerSecond > 0 } != false)
    }

    fun encode(rule: SeedingRule): String? {
        val template = Template(rule.trackerDomains, rule.privateOnly, rule.policy)
        if (!valid(template)) return null
        return JSONObject().put("format", FORMAT)
            .put("domains", JSONArray(template.domains.sorted()))
            .put("privateOnly", template.privateOnly ?: JSONObject.NULL)
            .put("policy", SeedingRuleStore.policy(template.policy)).toString(2)
            .takeIf { it.length <= MAX_CHARS }
    }

    fun decode(text: String): Template? {
        if (text.length !in 1..MAX_CHARS) return null
        return runCatching {
            val root = ExactRpcJson.objectBody(text.trim())
            require(root.keys().asSequence().toSet() == setOf("format", "domains", "privateOnly", "policy") &&
                root.opt("format") == FORMAT)
            val rawDomains = root.getJSONArray("domains")
            require(rawDomains.length() in 1..64)
            val domains = List(rawDomains.length()) { rawDomains.get(it) as String }
            require(domains.size == domains.toSet().size && domains.all(::validDomain))
            val kind = if (root.isNull("privateOnly")) null else root.get("privateOnly") as Boolean
            val p = root.getJSONObject("policy")
            require(p.keys().asSequence().toSet() == setOf("ratio", "minSeconds", "maxSeconds",
                "uploadBytes", "uploadUnit", "combine"))
            fun number(key: String) = if (p.isNull(key)) null else requireNotNull(exactWireInteger(p.get(key)))
            val ratio = if (p.isNull("ratio")) null else (p.get("ratio") as String)
                .also { require(ratioText.matches(it)) }.let(::BigDecimal)
            val bytes = number("uploadBytes")
            val rate = if (bytes == null) {
                require(p.isNull("uploadUnit"))
                null
            } else RateLimit(bytes, RateLimit.Unit.valueOf(p.get("uploadUnit") as String))
            val policy = SeedingPolicy(ratio, number("minSeconds"), number("maxSeconds"), rate,
                SeedingPolicy.Combine.valueOf(p.get("combine") as String))
            Template(domains.toSet(), kind, policy).also { require(valid(it)) }
        }.getOrNull()
    }
}

@Composable
internal fun ExportSeedingRuleTemplate(rule: SeedingRule) {
    val document = remember(rule) { PortableSeedingTemplate.encode(rule) }
    if (document == null) return
    val privacy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credential = RemoteCredentialLock.capture()
    var open by remember(rule, privacy, TransferPrivacyRuntime.visibilityRevision, credential) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
        GlyphLabel(R.drawable.chunks_glyph_save, if (open) tr("portable_seeding_template.hide_seeding_template_export",
            "Hide seeding template export") else tr("portable_seeding_template.review_seeding_template_export",
            "Review seeding template export"))
    }
    if (!open) return
    Text(tr("portable_seeding_template.includes_the_tracker_host_names_and_seeding",
        "Includes the tracker host names and seeding limits. Tracker hosts may be private. No client assignments, URLs, rule name, " +
        "credentials or enforcement state."))
    val clipboard = rememberInformationClipboard(listOf(rule.id, document, privacy, lifecycle, credential), sensitive = true) {
        open && privacy == TransferPrivacyPolicyStore.revision &&
            lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(credential)
    }
    SelectableInformation(clipboard) { Text(document) }
    OutlinedButton(onClick = { clipboard.copy(document) }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("portable_seeding_template.copy_seeding_template", "Copy seeding template"))
    }
}

@Composable
internal fun PasteSeedingRuleTemplate(enabled: Boolean, review: (PortableSeedingTemplate.Template) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    OutlinedButton(enabled = enabled, modifier = touch, onClick = {
        open = !open
        input = ""
        invalid = false
    }) { GlyphLabel(R.drawable.chunks_glyph_restore, if (open) tr("portable_seeding_template.cancel_seeding_template_import",
        "Cancel seeding template import") else tr("portable_seeding_template.import_seeding_template",
        "Import seeding template")) }
    if (!open) return
    Text(tr("portable_seeding_template.review_the_conditions_and_choose_clients_yourself",
        "Review the conditions and choose clients yourself. Import never assigns or activates a rule."))
    OutlinedTextField(input, { input = it.take(PortableSeedingTemplate.MAX_CHARS + 1); invalid = false },
        enabled = enabled, maxLines = 6, isError = invalid, label = { Text(tr("portable_seeding_template.seeding_template_text",
            "Seeding template text")) })
    if (invalid) Text(tr("portable_seeding_template.invalid_or_unsupported_seeding_template", "Invalid or unsupported seeding template."))
    OutlinedButton(enabled = enabled && input.isNotBlank(), modifier = touch, onClick = {
        val candidate = PortableSeedingTemplate.decode(input)
        if (candidate == null) invalid = true
        else {
            input = ""
            open = false
            review(candidate)
        }
    }) { Text(tr("portable_seeding_template.review_imported_seeding_template", "Review imported seeding template")) }
}
