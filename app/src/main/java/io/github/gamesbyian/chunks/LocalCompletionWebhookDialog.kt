package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import io.github.gamesbyian.chunks.l10n.tr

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
    val preview = remember(receipt, omitTime) { CompletionWebhook.preview(receipt, omitTime) }
    ReviewableAlertDialog(
        onDismissRequest = { if (!sending) close() },
        title = { Text(tr("local_completion_webhook_dialog.review_completion_webhook", "Review completion webhook")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("local_completion_webhook_dialog.send_this_event_once_to_an_https",
                    "Send this event once to an HTTPS endpoint you are allowed to call. The receiver can act on it. Chunks sends the " +
                    "event type and a unique ID. You can leave out the UTC time. The name below stays on this device."))
                OutlinedTextField(name, { if (it.length <= 48) { name = it; reviewed = null; status = null } },
                    label = { Text(tr("local_completion_webhook_dialog.destination_name", "Destination name")) }, singleLine = true, enabled = enabled,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(endpoint, { if (it.length <= 1_100) { endpoint = it; reviewed = null; status = null } },
                    label = { Text(tr("local_completion_webhook_dialog.public_https_endpoint", "Public HTTPS endpoint")) }, singleLine = true, enabled = enabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth())
                HomeServiceAccess(endpoint, HomeServices.Use.WEBHOOK, enabled = enabled)
                SecurePasswordInput(signingKey, { if (it.length <= 128) { signingKey = it; reviewed = null; status = null } },
                    label = tr("local_completion_webhook_dialog.signing_key_optional", "Signing key (optional)"), enabled = enabled,
                    modifier = Modifier.fillMaxWidth())
                Text(tr("local_completion_webhook_dialog.with_a_key_chunks_signs_the_exact",
                    "With a key, Chunks signs the exact JSON using HMAC-SHA256. The key stays in this review."))
                androidx.compose.material3.FilterChip(selected = !omitTime, enabled = enabled,
                    onClick = { omitTime = !omitTime; reviewed = null },
                    label = { Text(tr("local_completion_webhook_dialog.include_utc_event_time", "Include UTC event time")) })
                Text(preview)
                TextButton(onClick = { clipboard.copy(preview) }, enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_completion_webhook_dialog.copy_exact_json_without_sending",
                        "Copy exact JSON without sending")) }
                status?.let { Text(it) }
                if (checking) Text(tr("local_completion_webhook_dialog.checking_the_destinations_address",
                    "Checking the destination’s address…"))
                if (sending) Text(tr("local_completion_webhook_dialog.sending_once", "Sending once…"))
                if (review != null && !sending) Text(tr("local_completion_webhook_dialog.send_one_post_to_at",
                    "Send one POST to {reviewLabel} at {toASCIIString}?",
                    review.label, review.uri.toASCIIString()))
                TextButton(onClick = { if (current()) action(webhook, null, "") }, enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_completion_webhook_dialog.revoke_delivery_offer",
                        "Revoke delivery offer")) }
            }
        },
        dismissButton = {
            TextButton(onClick = close, enabled = !sending, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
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
                                if (checked == null) status = tr("local_completion_webhook_dialog.use_a_named_https_endpoint_without_query",
                                    "Use a named HTTPS endpoint without query parameters or sign-in in the URL. A private address " +
                                    "must be allowed first.")
                            }
                        } finally {
                            checking = false
                        }
                    }
                }
            }, enabled = enabled && name.isNotBlank() && endpoint.isNotBlank() && signingKey.all { it.code in 33..126 },
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (review == null) tr("common.check_destination", "Check destination") else tr("local_completion_webhook_dialog.send_webhook_once",
                    "Send webhook once"))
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
    Text(tr("local_completion_webhook_dialog.after_the_notice_chunks_sends_one_post",
        "After the notice, Chunks sends one POST without asking again. It contains the event type and a unique ID. A lost reply is " +
        "not retried. The rule and key end when Chunks restarts."))
    androidx.compose.material3.FilterChip(selected = !omitTime, enabled = enabled && !checking,
        onClick = { omitTime = !omitTime; changed() }, label = { Text(tr("local_completion_webhook_dialog.include_utc_event_time",
            "Include UTC event time")) })
    if (omitTime) Text(tr("local_completion_webhook_dialog.the_receiver_can_still_observe_arrival_time",
        "The receiver can still observe arrival time. Local history keeps the event time."))
    OutlinedTextField(name, { if (it.length <= 48) { name = it; changed() } },
        label = { Text(tr("local_completion_webhook_dialog.destination_name", "Destination name")) }, singleLine = true, enabled = enabled && !checking,
        modifier = Modifier.fillMaxWidth())
    OutlinedTextField(endpoint, { if (it.length <= 1_100) { endpoint = it; changed() } },
        label = { Text(tr("local_completion_webhook_dialog.public_https_endpoint", "Public HTTPS endpoint")) }, singleLine = true, enabled = enabled && !checking,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth())
    HomeServiceAccess(endpoint, HomeServices.Use.WEBHOOK, enabled = enabled && !checking)
    SecurePasswordInput(signingKey, { if (it.length <= 128) { signingKey = it; changed() } },
        label = tr("local_completion_webhook_dialog.signing_key_optional", "Signing key (optional)"), enabled = enabled && !checking,
        modifier = Modifier.fillMaxWidth())
    val review = reviewed
    if (review != null) Text(tr("local_completion_webhook_dialog.reviewed_at_a_changed_address_answer_redirect",
        "Reviewed: {reviewLabel} at {toASCIIString}. A changed address answer, redirect or private address blocks the send.",
        review.label, review.uri.toASCIIString()))
    status?.let { Text(it) }
    if (checking) Text(tr("local_completion_webhook_dialog.checking_the_destinations_address", "Checking the destination’s address…"))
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
                if (checked == null) status = tr("local_completion_webhook_dialog.use_a_named_https_endpoint_without_query",
                    "Use a named HTTPS endpoint without query parameters or sign-in in the URL. A private address must be allowed " +
                    "first.")
                onReviewed(checked?.let { LocalCompletionWatches.WebhookAction(it, proposedKey, privacyRevision, webhook) })
            } finally {
                checking = false
            }
        }
    }) { Text(tr("common.check_destination", "Check destination")) }
}
