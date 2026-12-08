package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore

@Composable
internal fun LocalCompletionAutomationOptions(openTransfers: (() -> Unit)?) {
    val context = LocalContext.current.applicationContext
    val visible = remember(context, TransferPrivacyPolicyStore.revision) {
        LocalCompletionNotices.activityVisible(context)
    }
    if (!visible) {
        Text("Completion rules and their activity are hidden by the device transfer privacy setting.")
        return
    }
    Text("Choose a running device download in Transfers to preview and enable a completion rule.")
    openTransfers?.let {
        OutlinedButton(onClick = it, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Choose a download for a new rule")
        }
    }
    Text("Rules and history last for the current app process. Each rule can post one notification.")
    val entries by LocalCompletionNotices.watches.centre.collectAsState()
    val active = entries.filter { it.outcome == LocalCompletionWatches.Outcome.WATCHING }
    val history = entries.filter { it.outcome != LocalCompletionWatches.Outcome.WATCHING }

    Text("My rules", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    if (active.isEmpty()) Text("No active completion rules.")
    active.forEach { rule ->
        Text("Completion rule ${rule.id}. ${rule.outcome.description}")
        OutlinedButton(
            onClick = {
                if (LocalCompletionNotices.activityVisible(context)) LocalCompletionNotices.watches.cancelRule(rule.id)
            },
            modifier = Modifier.heightIn(min = 48.dp)
        ) { Text("Turn off rule ${rule.id}") }
    }

    Text("History", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    if (history.isEmpty()) Text("No completed rules in this session.")
    history.forEach { rule -> Text("Completion rule ${rule.id}. ${rule.outcome.description}") }
    if (history.isNotEmpty()) OutlinedButton(
        onClick = {
            if (LocalCompletionNotices.activityVisible(context)) LocalCompletionNotices.watches.clearHistory()
        },
        modifier = Modifier.heightIn(min = 48.dp)
    ) { Text("Clear rule history") }
}
