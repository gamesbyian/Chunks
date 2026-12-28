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
                        message = if (review == null) "Could not read routing settings." else ""
                    }
                } finally { busy = false }
            }
        }, button, enabled = enabled && !busy) { Text("Remember this choice…") }
    } else {
        val policy = shown.policy
        Text("For future Adds classified as ${SmartRoutingAddSuggestion.kindLabel(kind)} at ${category.confidence}% confidence or higher, suggest ${target.label}.")
        Text("Last rule · ${policy.rules.size + 1}. Earlier matches take precedence. " + when {
            !policy.enabled -> "Smart Routing will remain off."
            policy.autoSelect -> "Add can pre-select this client. You still confirm each Add."
            else -> "Add will ask before selecting the client."
        } + " No jobs or files will move.")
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
                        message = if (result == SmartRoutingPolicyStore.Save.SAVED) "Rule saved in Smart Routing."
                            else "Rule not confirmed. Check Smart Routing before trying again."
                        review = null
                    } finally { busy = false }
                }
            }, place, enabled = enabled && !busy) { Text("Save as last routing rule") }
            OutlinedButton({ review = null }, place, enabled = !busy) { Text("Cancel routing rule") }
        }
    }
    if (message.isNotEmpty()) Text(message)
}
