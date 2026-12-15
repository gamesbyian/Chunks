package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
    val enabled = !checking && !sending
    val review = reviewed
    AlertDialog(
        onDismissRequest = { if (!sending) close() },
        title = { Text("Review completion webhook") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Send this event once to an HTTPS endpoint you are allowed to call. The receiver can act on it. " +
                    "Chunks sends the event type, UTC time and a unique ID. The name below stays on this device.")
                OutlinedTextField(name, { if (it.length <= 48) { name = it; reviewed = null; status = null } },
                    label = { Text("Destination name") }, singleLine = true, enabled = enabled,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(endpoint, { if (it.length <= 1_100) { endpoint = it; reviewed = null; status = null } },
                    label = { Text("Public HTTPS endpoint") }, singleLine = true, enabled = enabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(signingKey, { if (it.length <= 128) { signingKey = it; reviewed = null; status = null } },
                    label = { Text("Signing key (optional)") }, singleLine = true, enabled = enabled,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth())
                Text("With a key, Chunks signs the exact JSON using HMAC-SHA256. The key stays in this review.")
                Text(CompletionWebhook.preview(receipt))
                TextButton(onClick = { clipboard.copy(CompletionWebhook.preview(receipt)) }, enabled = enabled,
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
                    action(webhook, review, signingKey)
                    signingKey = ""
                } else {
                    checking = true
                    status = null
                    val proposedName = name
                    val proposedUrl = endpoint
                    scope.launch {
                        try {
                            val checked = withContext(Dispatchers.IO) { webhook.review(proposedName, proposedUrl) }
                            if (current()) {
                                reviewed = checked
                                if (checked == null) status = "Use a named public HTTPS endpoint without query parameters or sign-in in the URL."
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
