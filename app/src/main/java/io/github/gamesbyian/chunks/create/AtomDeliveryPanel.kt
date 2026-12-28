package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.SecurePasswordInput
import io.github.gamesbyian.chunks.WebTraffic
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import kotlinx.coroutines.*

@Composable
internal fun AtomDeliveryPanel(store: PublicShareCollectionStore, snapshot: PublicShareCollectionStore.Snapshot,
                              selected: Set<String>, enabled: Boolean, current: () -> Boolean) {
    val revision = TransferPrivacyPolicyStore.revision
    var open by remember(snapshot, selected, revision) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("Deliver Atom snapshot to WebDAV")
    }
    if (!open) return
    val route = remember { WebTraffic.DAV_ATOM.lease() }
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val authorized by rememberUpdatedState(current)
    var address by remember { mutableStateOf("") }
    var account by remember { mutableStateOf("") }
    var password by remember(address, account) { mutableStateOf("") }
    var review by remember { mutableStateOf<AtomDelivery?>(null) }
    var verifiedName by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    fun perform(upload: Boolean) {
        val plan = review
        if (busy || !authorized() || upload && (plan == null || attempted)) return
        val place = if (plan == null) WebDavPlace.review(address, account, password) else null
        if (plan == null && place == null) {
            message = "Check the HTTPS folder address, username and password."
            return
        }
        password = ""
        busy = true
        if (upload) attempted = true
        message = if (upload) "Sending the reviewed snapshot…" else "Checking WebDAV…"
        scope.launch {
            try {
                val job = currentCoroutineContext()
                fun active() = job.isActive && route.current() && open && authorized() && store.current(snapshot) &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    TransferPrivacyPolicyStore.revision == revision
                if (plan == null) {
                    review = withContext(Dispatchers.IO) {
                        val inspected = WebDavDelivery(WebTraffic.DAV_ATOM).inspect(requireNotNull(place), ::active)
                        AtomDelivery.review(store, snapshot, selected, inspected)
                    }
                    message = if (review == null) "Reload and review the saved entries again." else null
                } else {
                    val result = withContext(Dispatchers.IO) { plan.run(app.filesDir.toPath(), upload, ::active) }
                    message = when (result) {
                        AtomDelivery.Result.MATCH -> {
                            attempted = true
                            verifiedName = plan.name
                            review = null
                            address = ""
                            account = ""
                            null
                        }
                        AtomDelivery.Result.STALE -> "Review expired. Reload and select the entries again."
                        AtomDelivery.Result.UNCONFIRMED -> "Exact file unconfirmed. A copy may exist. Check again without uploading."
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = if (plan == null) "Could not confirm the collection. Re-enter credentials to review."
                    else "Delivery unconfirmed. Check the same snapshot and folder without resending."
            } finally { busy = false }
        }
    }

    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text("Deliver an Atom snapshot") },
        confirmButton = { TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val plan = review
                val filename = verifiedName
                if (filename != null) {
                    Text("Exact file verified with your account. Public access is still unverified.")
                    Text(filename)
                    val clipboard = rememberInformationClipboard(filename, sensitive = true) {
                        open && authorized() && store.current(snapshot) && TransferPrivacyPolicyStore.revision == revision
                    }
                    OutlinedButton(onClick = { clipboard.copy(filename) }, modifier = button) {
                        Text("Copy snapshot filename")
                    }
                    HostedAtomPanel(enabled && !busy, {
                        store.reviewedBytes(snapshot, selected, PublicShareExportFormat.ATOM)?.takeIf {
                            "chunks-${io.github.gamesbyian.chunks.storage.sha256(it)}.atom" == filename
                        }
                    }, filename) {
                        open && verifiedName == filename && authorized() && store.current(snapshot) &&
                            TransferPrivacyPolicyStore.revision == revision
                    }
                } else if (plan == null) {
                    Text("Choose a folder you control. Checking sends your sign-in to this HTTPS address using the WebDAV Atom route. Credentials stay in this dialog.")
                    OutlinedTextField(address, { password = ""; address = it }, enabled = !busy, singleLine = true,
                        label = { Text("HTTPS folder ending in /") })
                    OutlinedTextField(account, { password = ""; account = it }, enabled = !busy, singleLine = true,
                        label = { Text("Username") })
                    SecurePasswordInput(password, { password = it }, enabled = !busy,
                        label = "Password")
                    OutlinedButton(onClick = { perform(false) }, enabled = !busy, modifier = button) { Text("Review destination") }
                } else {
                    Text(plan.destination.place.principal)
                    Text(plan.url)
                    val clipboard = rememberInformationClipboard(plan, sensitive = true) {
                        open && authorized() && store.current(snapshot) && TransferPrivacyPolicyStore.revision == revision
                    }
                    OutlinedButton(onClick = { clipboard.copy(plan.name) }, modifier = button) {
                        Text("Copy snapshot filename")
                    }
                    Text("Send ${plan.count} public entries with titles, descriptions, dates and magnets. Anyone with folder access may keep copies. Revisions create new files. Removing saved entries never withdraws remote copies.")
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        if (!attempted) OutlinedButton(onClick = { perform(true) }, enabled = !busy, modifier = place) {
                            Text("Create this snapshot once")
                        }
                        OutlinedButton(onClick = { perform(false) }, enabled = !busy, modifier = place) {
                            Text("Check existing file only")
                        }
                    }
                }
                if (filename == null && plan != null) AtomWithdrawalPanel(plan.destination, enabled && !busy) {
                    route.current() && open && authorized() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        TransferPrivacyPolicyStore.revision == revision
                }
                message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
        })
}
