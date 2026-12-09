package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CompletionWebhookOptions() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val pending by LocalCompletionNotices.pendingWebhooks.collectAsState()
    val privacyRevision = TransferPrivacyPolicyStore.revision
    var offer by remember(privacyRevision) { mutableStateOf<CompletionWebhook.Offer?>(null) }
    var input by remember(offer) { mutableStateOf("") }
    var reviewedEndpoint by remember(offer) { mutableStateOf<URI?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember(privacyRevision) { mutableStateOf<String?>(null) }
    val currentOffers = pending.filter { it.privacyRevision == privacyRevision }
    for (item in currentOffers) {
        OutlinedButton(onClick = { offer = item; status = null }, enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review webhook for rule ${item.ruleId}") }
    }
    status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    val item = offer ?: return
    fun allowed() = offer === item && item.privacyRevision == TransferPrivacyPolicyStore.revision &&
        LocalCompletionNotices.activityVisible(context)
    val parsed = CompletionWebhook.endpoint(input)
    val reviewed = reviewedEndpoint
    AlertDialog(onDismissRequest = { if (!busy) offer = null }, title = { Text("Review completion webhook") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (reviewed == null) {
                Text("Choose an authorized public HTTPS endpoint for one JSON POST. The event includes the completion time and a random request ID.")
                OutlinedTextField(input, { if (it.length <= 2048) input = it }, enabled = !busy,
                    label = { Text("Webhook HTTPS address") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            } else {
                Text(reviewed.toASCIIString())
                Text(item.payload())
            }
        }
    }, confirmButton = {
        if (reviewed == null) OutlinedButton(onClick = { if (allowed() && item in currentOffers) reviewedEndpoint = parsed },
            enabled = parsed != null && !busy && item in currentOffers, modifier = Modifier.heightIn(min = 48.dp)) { Text("Preview POST") }
        else OutlinedButton(onClick = {
            if (busy || !allowed() || item !in currentOffers) return@OutlinedButton
            busy = true
            scope.launch {
                try {
                    val claimed = withContext(Dispatchers.IO) { allowed() && LocalCompletionNotices.claimWebhook(context, item) }
                    if (!claimed) {
                        status = "The webhook request could not be confirmed ready to send."
                        return@launch
                    }
                    val result = CompletionWebhook.send(item, reviewed, ::allowed)
                    val saved = result == LocalCompletionWatches.Outcome.WEBHOOK_SUBMISSION_UNVERIFIED ||
                        withContext(NonCancellable + Dispatchers.IO) { LocalCompletionNotices.recordWebhook(context, item, result) }
                    if (allowed()) status = if (saved) result.description else "The webhook receipt could not be confirmed."
                } finally {
                    offer = null
                    busy = false
                }
            }
        }, enabled = !busy && item in currentOffers, modifier = Modifier.heightIn(min = 48.dp)) { Text("Send this webhook") }
    }, dismissButton = {
        TextButton(onClick = {
            if (reviewed == null) LocalCompletionNotices.dismissWebhook(item)
            offer = null
        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (reviewed == null) "Discard webhook" else "Cancel")
        }
    })
}
