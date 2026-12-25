package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CompletionWebhookDialog(
    receipt: LocalCompletionHistoryStore.Receipt,
    sending: Boolean,
    current: () -> Boolean,
    close: () -> Unit,
    action: (CompletionWebhook, CompletionWebhook.Review?, String) -> Unit
) {
    val webhook = remember(receipt) { CompletionWebhook() }
    val scope = rememberCoroutineScope()
    val clipboard = rememberInformationClipboard(receipt, sensitive = true) { !sending && current() }
    var endpoint by remember(receipt) { mutableStateOf("") }
    var name by remember(receipt) { mutableStateOf("") }
    var signingKey by remember(receipt) { mutableStateOf("") }
    var reviewed by remember(receipt) { mutableStateOf<CompletionWebhook.Review?>(null) }
    var checking by remember(receipt) { mutableStateOf(false) }
    var status by remember(receipt) { mutableStateOf<String?>(null) }
    var omitTime by remember(receipt) { mutableStateOf(false) }
    val enabled = !checking && !sending
    val review = reviewed
    ReviewableAlertDialog(
        onDismissRequest = { if (!sending) close() },
        title = { Text("Review completion webhook") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Send this event once to an HTTPS endpoint you are allowed to call. The receiver can act on it. " +
                    "Chunks sends the event type and a unique ID. You can leave out the UTC time. The name below stays on this device.")
                OutlinedTextField(name, { if (it.length <= 48) { name = it; reviewed = null; status = null } },
                    label = { Text("Destination name") }, singleLine = true, enabled = enabled,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(endpoint, { if (it.length <= 1_100) { endpoint = it; reviewed = null; status = null } },
                    label = { Text("Public HTTPS endpoint") }, singleLine = true, enabled = enabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth())
                HomeServiceAccess(endpoint, HomeServices.Use.WEBHOOK, enabled = enabled)
                SecurePasswordInput(signingKey, { if (it.length <= 128) { signingKey = it; reviewed = null; status = null } },
                    label = "Signing key (optional)", enabled = enabled,
                    modifier = Modifier.fillMaxWidth())
                Text("With a key, Chunks signs the exact JSON using HMAC-SHA256. The key stays in this review.")
                androidx.compose.material3.FilterChip(selected = !omitTime, enabled = enabled,
                    onClick = { omitTime = !omitTime; reviewed = null },
                    label = { Text("Include UTC event time") })
                Text(CompletionWebhook.preview(receipt, omitTime))
                TextButton(onClick = { clipboard.copy(CompletionWebhook.preview(receipt, omitTime)) }, enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy exact JSON without sending") }
                status?.let { Text(it) }
                if (checking) Text("Checking the destination’s address…")
                if (sending) Text("Sending once…")
                if (review != null && !sending) Text("Send one POST to ${review.label} at ${review.uri.toASCIIString()}?")
                TextButton(onClick = { if (current()) action(webhook, null, "") }, enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Revoke delivery offer") }
            }
        },
        dismissButton = {
            TextButton(onClick = close, enabled = !sending, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        },
        confirmButton = {
            TextButton(onClick = {
                if (!current()) return@TextButton
                if (review != null) {
                    if (review !== reviewed || review.omitTime != omitTime) return@TextButton
                    action(webhook, review, signingKey)
                    signingKey = ""
                } else {
                    checking = true
                    status = null
                    val proposedOmission = omitTime
                    val proposedName = name
                    val proposedUrl = endpoint
                    scope.launch {
                        try {
                            val checked = withContext(Dispatchers.IO) { webhook.review(proposedName, proposedUrl, proposedOmission) }
                            if (current() && proposedName == name && proposedUrl == endpoint && proposedOmission == omitTime) {
                                reviewed = checked
                                if (checked == null) status = "Use a named HTTPS endpoint without query parameters or sign-in in the URL. A private address must be allowed first."
                            }
                        } finally {
                            checking = false
                        }
                    }
                }
            }, enabled = enabled && name.isNotBlank() && endpoint.isNotBlank() && signingKey.all { it.code in 33..126 },
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (review == null) "Check destination" else "Send webhook once")
            }
        }
    )
}

/**
 * Reviews one destination for an active completion rule. Checking resolves addresses only.
 * The rule sends at most one POST after its notice. The key is never saved.
 */
@Composable
internal fun CompletionRuleWebhookFields(
    enabled: Boolean,
    privacyRevision: Int,
    onReviewed: (LocalCompletionWatches.WebhookAction?) -> Unit
) {
    val scope = rememberCoroutineScope()
    val webhook = remember { CompletionWebhook() }
    var endpoint by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var signingKey by remember { mutableStateOf("") }
    var omitTime by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var reviewed by remember { mutableStateOf<CompletionWebhook.Review?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    fun changed() {
        reviewed = null
        status = null
        onReviewed(null)
    }
    Text("After the notice, Chunks sends one POST without asking again. It contains the event type and a unique ID. " +
        "A lost reply is not retried. The rule and key end when Chunks restarts.")
    androidx.compose.material3.FilterChip(selected = !omitTime, enabled = enabled && !checking,
        onClick = { omitTime = !omitTime; changed() }, label = { Text("Include UTC event time") })
    if (omitTime) Text("The receiver can still observe arrival time. Local history keeps the event time.")
    OutlinedTextField(name, { if (it.length <= 48) { name = it; changed() } },
        label = { Text("Destination name") }, singleLine = true, enabled = enabled && !checking,
        modifier = Modifier.fillMaxWidth())
    OutlinedTextField(endpoint, { if (it.length <= 1_100) { endpoint = it; changed() } },
        label = { Text("Public HTTPS endpoint") }, singleLine = true, enabled = enabled && !checking,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth())
    HomeServiceAccess(endpoint, HomeServices.Use.WEBHOOK, enabled = enabled && !checking)
    SecurePasswordInput(signingKey, { if (it.length <= 128) { signingKey = it; changed() } },
        label = "Signing key (optional)", enabled = enabled && !checking,
        modifier = Modifier.fillMaxWidth())
    val review = reviewed
    if (review != null) Text("Reviewed: ${review.label} at ${review.uri.toASCIIString()}. " +
        "A changed address answer, redirect or private address blocks the send.")
    status?.let { Text(it) }
    if (checking) Text("Checking the destination’s address…")
    TextButton(enabled = enabled && !checking && review == null && name.isNotBlank() && endpoint.isNotBlank() &&
        signingKey.all { it.code in 33..126 }, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        checking = true
        val proposedName = name
        val proposedUrl = endpoint
        val proposedKey = signingKey
        val proposedOmission = omitTime
        scope.launch {
            try {
                val checked = withContext(Dispatchers.IO) { webhook.review(proposedName, proposedUrl, proposedOmission) }
                if (proposedName != name || proposedUrl != endpoint || proposedKey != signingKey || proposedOmission != omitTime) return@launch
                reviewed = checked
                if (checked == null) status = "Use a named HTTPS endpoint without query parameters or sign-in in the URL. A private address must be allowed first."
                onReviewed(checked?.let { LocalCompletionWatches.WebhookAction(it, proposedKey, privacyRevision, webhook) })
            } finally {
                checking = false
            }
        }
    }) { Text("Check destination") }
}
