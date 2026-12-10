package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CompletionAndroidAppOptions() {
    val activity = LocalContext.current
    val context = activity.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val pending by LocalCompletionNotices.pendingHandoffs.collectAsState()
    val revision = TransferPrivacyPolicyStore.revision
    var offer by remember(revision) { mutableStateOf<CompletionHandoffOffer?>(null) }
    var status by remember(revision) { mutableStateOf<String?>(null) }
    var dispatching by remember { mutableStateOf(false) }
    val current = pending.filter { it.kind == CompletionHandoffKind.ANDROID_APP && it.privacyRevision == revision }
    for (item in current) {
        OutlinedButton(onClick = { offer = item; status = null }, enabled = !dispatching,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review Android app handoff for rule ${item.ruleId}") }
    }
    status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    val item = offer ?: return
    fun allowed() = offer === item && LocalCompletionNotices.handoffAllowed(context, item)
    LaunchedEffect(item, current, dispatching) {
        if (!dispatching && item !in current) offer = null
    }
    CompletionAndroidRecipientDialog(item, dispatching, { !dispatching && item in current && allowed() },
        onClose = { offer = null }, onDiscard = {
            LocalCompletionNotices.dismissHandoff(item)
            offer = null
        }, onConfirm = { recipient ->
            if (dispatching || item !in current || !allowed()) return@CompletionAndroidRecipientDialog
            dispatching = true
            scope.launch {
                try {
                    val stillInstalled = withContext(Dispatchers.IO) { CompletionAndroidApp.stillInstalled(context, recipient) }
                    if (!allowed() || !stillInstalled) {
                        if (allowed()) status = "The selected app changed. Open the handoff again to choose a current recipient."
                        return@launch
                    }
                    val claimed = withContext(Dispatchers.IO) {
                        allowed() && LocalCompletionNotices.claimHandoff(context, item)
                    }
                    if (!claimed) {
                        if (allowed()) status = "The handoff could not be confirmed ready to send."
                        return@launch
                    }
                    val currentRecipient = withContext(Dispatchers.IO) { CompletionAndroidApp.stillInstalled(context, recipient) }
                    val result = CompletionAndroidApp.submit(activity, item, recipient) {
                        currentRecipient && allowed() && lifecycle.currentState == Lifecycle.State.RESUMED
                    }
                    val saved = result == item.kind.unverified || withContext(NonCancellable + Dispatchers.IO) {
                        LocalCompletionNotices.recordHandoff(context, item, result)
                    }
                    if (allowed()) status = if (saved) result.description else "The handoff receipt could not be confirmed."
                } finally {
                    offer = null
                    dispatching = false
                }
            }
        })
}

@Composable
private fun CompletionAndroidRecipientDialog(
    offer: CompletionHandoffOffer,
    busy: Boolean,
    isCurrent: () -> Boolean,
    onClose: () -> Unit,
    onDiscard: () -> Unit,
    onConfirm: (CompletionAndroidApp.Recipient) -> Unit
) {
    val context = LocalContext.current.applicationContext
    var recipients by remember(offer) { mutableStateOf<List<CompletionAndroidApp.Recipient>?>(null) }
    var reviewed by remember(offer) { mutableStateOf<CompletionAndroidApp.Recipient?>(null) }
    val recipient = reviewed
    LaunchedEffect(offer) {
        if (isCurrent()) recipients = withContext(Dispatchers.IO) { CompletionAndroidApp.recipients(context) }
    }
    val clipboard = rememberInformationClipboard(offer, sensitive = true, authorized = isCurrent)
    AlertDialog(onDismissRequest = { if (!busy) onClose() }, title = { Text("Review completion app handoff") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (recipient != null) {
                Text(recipient.label)
                Text(recipient.component.flattenToShortString())
                Text(offer.payload())
            } else {
                val available = recipients
                when {
                    available == null -> Text("Checking compatible installed apps…")
                    available.isEmpty() -> Text("No installed app can receive the completion summary.")
                    else -> available.forEach { app ->
                        OutlinedButton(onClick = { if (isCurrent()) reviewed = app }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("${app.label} · ${app.component.packageName}") }
                    }
                }
                TextButton(onClick = { clipboard.copy(offer.payload()) }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy summary") }
            }
        }
    }, confirmButton = {
        if (recipient != null) OutlinedButton(onClick = { onConfirm(recipient) }, enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Send summary to this app") }
        else TextButton(onClick = onDiscard, enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Discard handoff") }
    }, dismissButton = {
        TextButton(onClick = { if (recipient == null) onClose() else reviewed = null }, enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(if (recipient == null) "Close" else "Choose another app") }
    })
}
