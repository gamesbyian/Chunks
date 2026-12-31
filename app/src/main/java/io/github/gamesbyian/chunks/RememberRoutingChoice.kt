package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Only a verified destination can offer a rule. Save no file names or source account. */
@Composable
internal fun RememberRoutingChoice(target: ProtocolMoveTarget, hash: String, paths: List<String>,
                                   enabled: Boolean, current: () -> Boolean) {
    val category = remember(paths) {
        if (paths.size !in 1..2000 || paths.any { it.length > 4096 || it.any(Char::isISOControl) }) null
        else SmartRoutingPreview.classify(SmartRoutingPreview.Evidence("", paths))
    } ?: return
    val kind = category.kind ?: return
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var review by remember(target.connectionWitness, hash, category) {
        mutableStateOf<SmartRoutingPolicyStore.Read.Ready?>(null)
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember(target.connectionWitness, hash) { mutableStateOf("") }
    val button = Modifier.heightIn(min = 48.dp)
    val shown = review
    if (shown == null) {
        OutlinedButton({
            if (busy || !current()) return@OutlinedButton
            busy = true
            scope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) { SmartRoutingPolicyStore(context).read() }
                    if (current()) {
                        review = saved as? SmartRoutingPolicyStore.Read.Ready
                        message = if (review == null) tr("remember_routing_choice.could_not_read_routing_settings",
                            "Could not read routing settings.") else ""
                    }
                } finally { busy = false }
            }
        }, button, enabled = enabled && !busy) { Text(tr("remember_routing_choice.remember_this_choice", "Remember this choice…")) }
    } else {
        val policy = shown.policy
        Text(tr("remember_routing_choice.for_future_adds_classified_as_at_confidence",
            "For future Adds classified as {kind} at {confidence}% confidence or higher, suggest {targetLabel}.",
            SmartRoutingAddSuggestion.kindLabel(kind), category.confidence, target.label))
        Text(tr("remember_routing_choice.last_rule_earlier_matches_take_precedence_no",
            "Last rule · {rulesCount}. Earlier matches take precedence. {detail} No jobs or files will move.",
            policy.rules.size + 1, when {
            !policy.enabled -> tr("remember_routing_choice.smart_routing_will_remain_off", "Smart Routing will remain off.")
            policy.autoSelect -> tr("remember_routing_choice.add_can_pre_select_this_client_you",
                "Add can pre-select this client. You still confirm each Add.")
            else -> tr("remember_routing_choice.add_will_ask_before_selecting_the_client", "Add will ask before selecting the client.")
        }))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({
                if (busy || review !== shown || !current()) return@OutlinedButton
                busy = true
                scope.launch {
                    try {
                        val rule = SmartRoutingPreview.Rule(UUID.randomUUID().toString(),
                            policy.rules.minOfOrNull { it.priority } ?: 1, kind, category.confidence, target.id)
                        val result = withContext(Dispatchers.IO) {
                            if (current()) SmartRoutingPolicyStore(context).save(shown.revision,
                                policy.copy(rules = policy.rules + rule)) else null
                        }
                        message = if (result == SmartRoutingPolicyStore.Save.SAVED) tr("remember_routing_choice.rule_saved_in_smart_routing",
                            "Rule saved in Smart Routing.")
                            else tr("remember_routing_choice.rule_not_confirmed_check_smart_routing_before",
                                "Rule not confirmed. Check Smart Routing before trying again.")
                        review = null
                    } finally { busy = false }
                }
            }, place, enabled = enabled && !busy) { Text(tr("remember_routing_choice.save_as_last_routing_rule",
                "Save as last routing rule")) }
            OutlinedButton({ review = null }, place, enabled = !busy) { Text(tr("remember_routing_choice.cancel_routing_rule",
                "Cancel routing rule")) }
        }
    }
    if (message.isNotEmpty()) Text(message)
}
