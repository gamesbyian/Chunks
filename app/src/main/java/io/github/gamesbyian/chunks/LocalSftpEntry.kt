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
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.SftpDelivery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Keep inaccessible until the Android credential path and private directory assumptions pass review.
internal const val sftpQualified = false

@Composable
internal fun LocalSftpEntry(transfer: LocalTransferStatus, engine: () -> LocalTorrentEngine?,
                            enabled: Boolean, revision: Int) {
    var open by remember(transfer.infoHash, transfer.nativeReviewToken, revision) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Deliver to SFTP…")
    }
    if (open && enabled) SftpDialog(transfer, engine, revision) { open = false }
}

@Composable
private fun SftpDialog(transfer: LocalTransferStatus, engine: () -> LocalTorrentEngine?,
                       revision: Int, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val foreground = remember { TransferPrivacyRuntime.lifecycleRevision }
    val fence = remember { LocalMutationFence.revision.snapshot() }
    var address by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var choices by remember { mutableStateOf<List<LocalSftpDelivery.Review>?>(null) }
    var selected by remember { mutableStateOf<LocalSftpDelivery.Review?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf(false) }

    fun current() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        TransferPrivacyPolicyStore.revision == revision && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        LocalMutationFence.revision.isCurrent(fence)

    AlertDialog(onDismissRequest = close, title = { Text("SFTP delivery") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val review = selected
            val members = choices
            if (!finished && members == null) {
                Text("Use a private OpenSSH folder (0700) reserved for Chunks. No other writer may change it. Obtain the host fingerprint from the administrator.")
                OutlinedTextField(address, { address = it }, enabled = !busy, singleLine = true,
                    label = { Text("sftp://host:22/absolute/folder") })
                OutlinedTextField(user, { user = it }, enabled = !busy, singleLine = true, label = { Text("SFTP account") })
                OutlinedTextField(pin, { pin = it }, enabled = !busy, singleLine = true, label = { Text("SHA256 host fingerprint") })
                OutlinedButton(enabled = !busy, onClick = {
                    val place = runCatching { SftpDelivery(address, user, pin) }.getOrNull()
                    if (place == null) status = "Check the address, account and SHA256 fingerprint."
                    else {
                        busy = true
                        status = "Checking completed files and local receipts…"
                        scope.launch {
                            try {
                                val reviews = withContext(Dispatchers.IO) {
                                    val owner = engine()
                                    if (owner == null || !current()) emptyList()
                                    else LocalWebDavDelivery.reviewSources(owner, transfer).map {
                                        LocalSftpDelivery.review(context, it, place)
                                    }
                                }
                                if (current() && reviews.isNotEmpty()) {
                                    choices = reviews
                                    status = ""
                                } else status = "No eligible files. Reopen after completion."
                            } catch (_: Exception) {
                                status = "Could not inspect saved receipts."
                            } finally { busy = false }
                        }
                    }
                }) { Text("Choose completed file") }
            } else if (!finished && review == null) {
                Text("Choose one completed file up to 8 MiB. The local copy stays in place.")
                members.orEmpty().forEach { item ->
                    OutlinedButton(onClick = { selected = item }) { Text(item.source.memberPath) }
                }
            } else if (!finished && review?.blocked == true) {
                Text("${review.source.memberPath} · ${review.name}")
                Text("Chunks cannot confirm it created the partial file for this selection. No password is needed. Check the destination separately or choose another folder. Chunks will leave these files untouched.")
            } else if (!finished && review != null) {
                Text("${review.source.memberPath} · ${review.source.size} bytes\n$user · $address\n$pin\n${review.name}")
                Text("Send only to a folder reserved for Chunks. The local file stays in place. Existing files are never replaced.")
                if (review.prior != null) Text("Check the final copy or reuse the verified prefix in a new file. Requires OpenSSH copy-data and room for a full copy. Earlier partial files stay in the folder.")
                OutlinedTextField(password, { password = it }, enabled = !busy, singleLine = true,
                    label = { Text("SFTP password for this delivery") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                OutlinedButton(enabled = !busy && password.length in 1..512, onClick = {
                    if (!busy && !finished) {
                        busy = true
                        val credential = password
                        password = ""
                        status = "Checking the source and destination…"
                        scope.launch {
                            try {
                                val ok = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    LocalSftpDelivery.send(context, review, credential) {
                                        job.isActive && current() && engine() === review.source.engine
                                    }
                                }
                                status = if (ok && current()) "Verified destination bytes · ${review.name}"
                                    else "Delivery unverified. Reopen to check the saved copy."
                            } catch (_: Exception) {
                                status = "Delivery unverified. Check access and storage, then reopen to review any pending copy."
                            } finally { finished = true; busy = false }
                        }
                    }
                }) { Text(if (review.prior == null) "Send new copy" else "Check and resume") }
            }
            Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }, confirmButton = { OutlinedButton(onClick = close) { Text(if (busy) "Stop and close" else "Close") } })
}
