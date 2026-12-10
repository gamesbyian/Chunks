package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Reusable device notification settings without identifiers, labels or handoff destinations. */
internal data class PortableSetupRuleTemplate(
    val event: LocalCompletionWatches.Event,
    val match: LocalCompletionWatches.Rule.Match,
    val charging: Boolean,
    val unmetered: Boolean,
    val wifi: Boolean,
    val battery: Int?
) {
    fun disabledTemplate() = LocalCompletionWatches.Rule(
        name = when (event) {
            LocalCompletionWatches.Event.COMPLETION -> "Imported completion notification"
            LocalCompletionWatches.Event.NATIVE_FAILURE -> "Imported download error notification"
        },
        requireCharging = charging, requireUnmetered = unmetered, requireWifi = wifi,
        match = match, minimumBatteryPercent = battery, event = event
    )

    fun encode(): JSONObject = JSONObject().put("event", event.name).put("match", match.name)
        .put("charging", charging).put("unmetered", unmetered).put("wifi", wifi)
        .put("battery", battery ?: JSONObject.NULL)

    companion object {
        fun from(rule: LocalCompletionWatches.Rule) = PortableSetupRuleTemplate(rule.event, rule.match,
            rule.requireCharging, rule.requireUnmetered, rule.requireWifi, rule.minimumBatteryPercent)

        fun decode(values: JSONArray): List<PortableSetupRuleTemplate>? {
            if (values.length() !in 1..LocalCompletionHistoryStore.MAX_TEMPLATES) return null
            val templates = ArrayList<PortableSetupRuleTemplate>(values.length())
            for (i in 0 until values.length()) {
                val row = values.optJSONObject(i) ?: return null
                if (row.length() != 6 || !row.has("battery")) return null
                val event = LocalCompletionWatches.Event.entries.firstOrNull { it.name == row.opt("event") } ?: return null
                val match = LocalCompletionWatches.Rule.Match.entries.firstOrNull { it.name == row.opt("match") } ?: return null
                val charging = row.opt("charging") as? Boolean ?: return null
                val unmetered = row.opt("unmetered") as? Boolean ?: return null
                val wifi = row.opt("wifi") as? Boolean ?: return null
                val battery = if (row.isNull("battery")) null else {
                    exactWireInteger(row.opt("battery"))?.takeIf { it in 1..100 }?.toInt() ?: return null
                }
                templates += PortableSetupRuleTemplate(event, match, charging, unmetered, wifi, battery)
            }
            return templates.distinct().takeIf { it.size == templates.size }
        }
    }
}

@Composable
internal fun PortableRuleTemplateSummary(rules: List<PortableSetupRuleTemplate>) {
    Text("Download notification templates", style = MaterialTheme.typography.titleSmall)
    rules.forEach { rule ->
        Text("${rule.event.label} · ${rule.disabledTemplate().conditionSummary()}", style = MaterialTheme.typography.bodySmall)
    }
    Text("Each template needs a current download and separate approval before it can send a notification.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun PortableRuleTemplateImport(rules: List<PortableSetupRuleTemplate>, visible: Boolean, privacyRevision: Int) {
    if (!visible) {
        Text("The device transfer privacy setting hides these notification templates.")
        return
    }
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var roster by remember(privacyRevision) { mutableStateOf<List<LocalCompletionHistoryStore.Template>?>(null) }
    var refresh by remember(privacyRevision) { mutableStateOf(0) }
    var saving by remember(privacyRevision) { mutableStateOf(false) }
    var done by remember(privacyRevision) { mutableStateOf(false) }
    var status by remember(privacyRevision) { mutableStateOf<String?>(null) }
    LaunchedEffect(privacyRevision, refresh) {
        roster = withContext(Dispatchers.IO) { LocalCompletionNotices.readTemplates(context) }
        if (roster == null) status = "Current notification templates are unavailable."
    }
    PortableRuleTemplateSummary(rules)
    val before = roster
    if (before != null && !done) {
        val existing = before.mapNotNull { template ->
            template.rule.takeIf { it.handoffs().isEmpty() }?.let { PortableSetupRuleTemplate.from(it) }
        }.toSet()
        val additions = rules.filterNot { it in existing }
        val enoughRoom = before.size + additions.size <= LocalCompletionHistoryStore.MAX_TEMPLATES
        when {
            additions.isEmpty() -> Text("These notification templates are already available.")
            !enoughRoom -> Text("The template list is full. Remove templates in Automation and review again.")
            else -> {
                Text(if (additions.size == 1) "Save one new template for future reviews."
                    else "Save ${additions.size} new templates for future reviews.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    if (saving || roster !== before || TransferPrivacyPolicyStore.revision != privacyRevision) return@OutlinedButton
                    saving = true
                    scope.launch {
                        try {
                            val confirmed = withContext(Dispatchers.IO) {
                                val job = currentCoroutineContext()
                                LocalCompletionNotices.importTemplates(context, before, additions) {
                                    job.isActive && TransferPrivacyPolicyStore.revision == privacyRevision
                                }
                            }
                            done = confirmed
                            status = if (confirmed) "Notification templates saved for future reviews."
                                else "The save could not be confirmed. Review the current templates again."
                            if (!confirmed) roster = null
                        } finally { saving = false }
                    }
                }, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.connections.portable_setup.apply_rules")) {
                    Text("Save notification templates")
                }
            }
        }
    }
    status?.let { message ->
        Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (!done) OutlinedButton(onClick = { status = null; roster = null; refresh++ },
            enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review current templates again") }
    }
}
