package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import kotlinx.coroutines.*

@Composable
internal fun WebDavPlaceCopy(source: LocalWebDavDelivery.Source, from: WebDavDelivery.ReviewedPlace,
                             receipt: LocalWebDavReceiptJournal.Pending, enabled: Boolean,
                             current: () -> Boolean) {
    val revision = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val visibility = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision
    var relay by remember(source, from, receipt, revision, visibility, enabled) { mutableStateOf<LocalSftpDelivery.FromDav?>(null) }
    OutlinedButton({
        if (enabled && current()) relay = LocalSftpDelivery.FromDav(source, from, receipt) {
            current() && visibility == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision
        }
    }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy or resume ${receipt.name} to SFTP…") }
    relay?.let { grant ->
        if (enabled && current()) SftpDialog(source.transfer, { source.engine }, revision, grant) { relay = null }
    }
    CopyToDav(source, "${from.place.collection} · ${from.place.principal}", receipt,
        "Copy or resume ${receipt.name} to another WebDAV folder…", enabled, current, from.place) { context, checked, _, active ->
        LocalWebDavDelivery.relay(context, source, from, receipt, checked, current = active).copyMessage()
    }
}

@Composable
internal fun CopyToDav(source: LocalWebDavDelivery.Source, origin: String, receipt: LocalWebDavReceiptJournal.Pending,
                       label: String, enabled: Boolean, current: () -> Boolean, previous: WebDavPlace? = null,
                       canOpen: Boolean = true, takePassword: () -> String = { "" },
                       initialRequirements: FolderRequirements = FolderRequirements(),
                       batch: List<Pair<LocalWebDavDelivery.Source, LocalWebDavReceiptJournal.Pending>> = emptyList(),
                       relay: (android.content.Context, WebDavDelivery.ReviewedPlace, String, () -> Boolean) -> String) {
    val context = LocalContext.current.applicationContext
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val button = Modifier.heightIn(min = 48.dp)
    var open by remember(source, origin, receipt, foreground, visibility, batch) { mutableStateOf(false) }
    OutlinedButton({ if (current()) open = true }, button, enabled = enabled && canOpen) {
        Text(label)
    }
    if (!open) return
    val scope = rememberCoroutineScope()
    val route = remember { WebTraffic.DAV_RELAY.lease() }
    val fence = remember { LocalMutationFence.revision.snapshot() }
    val allowed by rememberUpdatedState(enabled)
    var busy by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    // A large copy takes long enough for the screen to time out, which would end it.
    KeepScreenOnWhile(busy)
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var secret by remember(address, username) { mutableStateOf("") }
    var destination by remember { mutableStateOf<WebDavDelivery.ReviewedPlace?>(null) }
    var message by remember { mutableStateOf("") }
    fun active() = open && allowed && route.current() && current() && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        visibility == TransferPrivacyRuntime.visibilityRevision && LocalMutationFence.revision.isCurrent(fence)
    var requirements by remember(initialRequirements) { mutableStateOf(initialRequirements) }
    val checked = destination
    fun submit() {
        if (busy || finished || !active() || checked !== destination) return
        val place = checked?.place ?: WebDavPlace.review(address, username, secret)
        if (place == null || !place.relayDestination() || (previous != null && place.sameFolder(previous))) {
            message = "Use a different HTTPS folder ending in / without a trailing host dot or unnecessary escapes. Check prior deliveries at their original address before copying."
            return
        }
        val guard = requirements.guard(context)
        busy = true
        message = if (checked == null) "Checking destination…" else "Checking, copying and reading back…"
        scope.launch {
            try {
                if (checked == null) {
                    val target = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        WebDavDelivery(WebTraffic.DAV_RELAY, route).inspect(place) { job.isActive && active() }
                    }
                    if (active()) {
                        destination = target
                        secret = ""
                        message = ""
                    }
                } else {
                    finished = true
                    val credential = takePassword()
                    val result = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        relay(context, checked, credential) {
                            job.isActive && active() && destination === checked && guard.permits() && active()
                        }
                    }
                    message = result + guard.explanation()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = if (checked == null) "Could not confirm this folder."
                    else "Copy unconfirmed. Check delivery history at the destination before continuing." + guard.explanation()
            } finally { busy = false }
        }
    }
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text("Copy to WebDAV") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (batch.isNotEmpty()) {
                    Text("From $origin")
                    for ((file, saved) in batch) Text("${file.memberPath} · ${saved.name} · ${saved.size} bytes\nSHA-256 ${saved.digest}")
                } else Text("From $origin\n${receipt.name} · ${receipt.size} bytes\nSHA-256 ${receipt.digest}")
                if (checked == null) {
                    Text("Checking sends this separate sign-in to the destination using the WebDAV remote copy destination route. No file is copied until you confirm.")
                    OutlinedTextField(address, { if (it.length <= 1400) { secret = ""; address = it } }, label = { Text("Destination HTTPS folder") },
                        singleLine = true, enabled = !busy)
                    HomeServiceAccess(address, HomeServices.Use.WEBDAV, enabled = true)
                    OutlinedTextField(username, { if (it.length <= 128) { secret = ""; username = it } }, label = { Text("Destination username") },
                        singleLine = true, enabled = !busy)
                    SecurePasswordInput(secret, { if (it.length <= 512) secret = it }, label = "Destination password", enabled = !busy)
                } else {
                    Text("To ${checked.place.collection} · ${checked.place.principal}")
                    if (batch.isNotEmpty()) {
                        FolderNetworkReview()
                        FolderConditions(requirements, busy || finished) { requirements = it }
                        Text(batch.joinToString("\n") { it.first.destinationPattern(false) })
                        Text("Check existing destination copies against saved digests and copy only missing files through this device. " +
                            "Up to ${3 * batch.sumOf { it.second.size }} bytes of file traffic. Stop at the first uncertain result. " +
                            "No replacement or removal. Anyone with access to the destination may read these copies.")
                    } else {
                        Text(source.destinationPattern(false))
                        Text("Download through this device, verify, upload a new copy and verify by reading it back. Up to ${3 * receipt.size} bytes of file traffic. No replacement or removal. Anyone with access to the destination may read it.")
                    }
                }
                if (message.isNotEmpty()) Text(message)
                if (busy) Text("An upload already submitted may finish after closing.")
            }
        },
        confirmButton = {
            if (!finished) OutlinedButton({ submit() }, button, enabled = !busy && allowed) {
                Text(if (checked == null) "Check destination" else "Copy once")
            }
        },
        dismissButton = { TextButton({ open = false }, button) { Text("Close") } })
}

internal fun LocalWebDavDelivery.Outcome.copyMessage(): String = when (val result = this) {
    is LocalWebDavDelivery.Outcome.Verified -> "Verified new copy · ${result.name}"
    is LocalWebDavDelivery.Outcome.Refused -> result.message
    is LocalWebDavDelivery.Outcome.Held -> "Check ${result.name} by reopening delivery for the destination. Do not resend."
    else -> "Check destination history before continuing."
}

@Composable
internal fun DavToSftpFolder(sources: List<LocalWebDavDelivery.Source>, from: WebDavDelivery.ReviewedPlace,
                             receipts: List<LocalWebDavReceiptJournal.Pending>, enabled: Boolean, current: () -> Boolean) {
    val revision = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    var grant by remember(sources, from, receipts, revision, visibility, enabled) {
        mutableStateOf<List<LocalSftpDelivery.FromDav>?>(null)
    }
    OutlinedButton({
        if (enabled && current() && grant == null) grant = sources.zip(receipts).map { (source, receipt) ->
            LocalSftpDelivery.FromDav(source, from, receipt) {
                current() && visibility == TransferPrivacyRuntime.visibilityRevision
            }
        }
    }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Copy ${sources.size} saved WebDAV files to SFTP…")
    }
    grant?.let { rows ->
        if (enabled && current()) SftpDialog(sources.first().transfer, { sources.first().engine }, revision,
            dav = rows) { grant = null }
    }
}
