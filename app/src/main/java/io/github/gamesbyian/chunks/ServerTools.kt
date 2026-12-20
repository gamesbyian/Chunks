package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.key
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException

@Composable
internal fun ServerToolsEntry(profileId: String, label: String) {
    val policy = TransferPrivacyPolicyStore.revision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    var open by remember(profileId, label, policy, visibility, lifecycle) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("Server tools")
    }
    if (open) key(profileId, label, policy, visibility, lifecycle) {
        ServerToolsDialog(label, protocolAccountReference(profileId), {
            policy == TransferPrivacyPolicyStore.revision && visibility == TransferPrivacyRuntime.visibilityRevision &&
                lifecycle == TransferPrivacyRuntime.lifecycleRevision
        }) { open = false }
    }
}

@Composable
private fun ServerToolsDialog(label: String, account: String?, current: () -> Boolean, close: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    fun active() = current() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Server tools") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label + (account?.let { " · Account $it" } ?: ""))
                Text("Torrent access does not grant server access. Host health, traffic and torrent service status are unknown. No service controls are authorized.")
                Text("Check a WebDAV folder with a separate read-only login. Confirm the provider address before sending these credentials. They are not saved. The folder may have a different quota from your plan.")
                OutlinedTextField(address, { address = it.take(2048); report = null }, enabled = !busy,
                    singleLine = true, label = { Text("HTTPS folder ending in /") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(username, { username = it.take(128); report = null }, enabled = !busy,
                    singleLine = true, label = { Text("WebDAV username") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(password, { password = it.take(512); report = null }, enabled = !busy,
                    singleLine = true, label = { Text("WebDAV password") }, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                OutlinedButton(onClick = {
                    val place = WebDavPlace.review(address, username, password)
                    password = ""
                    if (place == null) {
                        report = "Check the HTTPS folder and login. Leave credentials and query parameters out of the address."
                    } else if (!busy && active()) {
                        busy = true
                        report = "Checking WebDAV…"
                        scope.launch {
                            try {
                                val quota = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    WebDavDelivery().quota(place) { job.isActive && active() }
                                }
                                if (active()) report = "WebDAV responded at ${DateFormat.getDateTimeInstance().format(Date())}. " +
                                    "Provider report for ${place.collection}\nUsed: ${quota.used?.let { "$it bytes" } ?: "unknown"}" +
                                    "\nAvailable: ${quota.available?.let { "$it bytes" } ?: "unknown"}"
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                report = "Could not confirm access to this folder. Check the address, connection and read permission. Quota unknown."
                            } finally {
                                busy = false
                            }
                        }
                    }
                }, enabled = !busy && address.isNotBlank() && username.isNotBlank() && password.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Check WebDAV quota") }
                report?.let {
                    SelectionContainer { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (busy) "Cancel" else "Back") }
        }
    )
}
